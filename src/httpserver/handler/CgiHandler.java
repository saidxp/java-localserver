package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.server.PendingJob;
import httpserver.server.PendingJobs;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Runs one CGI script (.py with python3, .pl with perl). {@link CgiJob}
 * starts the process and reads its output on the event loop; this class maps
 * an HTTP request to a script call and maps the result back to an HTTP
 * response.
 */
public final class CgiHandler {

    private static final long TIMEOUT_MS = 5_000;

    private final ErrorPageHandler errors;
    private final PendingJobs jobs;

    public CgiHandler(ErrorPageHandler errors, PendingJobs jobs) {
        this.errors = errors;
        this.jobs = jobs;
    }

    /**
     * Answer now (error), or return a job that the event loop polls. The
     * callback gets the response exactly once, now or later.
     */
    public PendingJob handle(HttpRequest request, VirtualServerConfig server, RouteConfig route,
                             Consumer<HttpResponse> onResponse) {
        Path target = Handler.resolveTarget(request, server, route);
        if (target == null) {
            onResponse.accept(errors.build(HttpStatus.FORBIDDEN, "Forbidden path"));
            return null;
        }
        if (!Files.isRegularFile(target)) {
            onResponse.accept(errors.build(HttpStatus.NOT_FOUND, "CGI script not found"));
            return null;
        }
        String interpreter = interpreterFor(target);
        if (interpreter == null) {
            onResponse.accept(errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "Unsupported CGI script type"));
            return null;
        }

        CgiJob job;
        try {
            job = CgiJob.start(
                    List.of(interpreter, target.toString()),
                    target.getParent() == null ? null : target.getParent().toFile(),
                    buildEnv(request, request.path(), target),
                    request.body(),
                    TIMEOUT_MS,
                    result -> onResponse.accept(buildResponse(result, request)));
        } catch (Exception e) {
            onResponse.accept(errors.build(HttpStatus.INTERNAL_SERVER_ERROR,
                    "CGI execution failed: " + e.getMessage()));
            return null;
        }
        jobs.schedule(job);
        return job;
    }

    private HttpResponse buildResponse(CgiJob.Result result, HttpRequest req) {
        switch (result.failure) {
            case TIMED_OUT:
                return errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "CGI timed out");
            case READ_FAILED:
                return errors.build(HttpStatus.INTERNAL_SERVER_ERROR,
                        "CGI output read failed: " + result.detail);
            case OVERFLOW:
                return errors.build(HttpStatus.INTERNAL_SERVER_ERROR, "CGI output too large");
            default:
                break;
        }
        if (result.exitCode != 0 && result.stdout.length == 0) {
            return errors.build(HttpStatus.INTERNAL_SERVER_ERROR,
                    "CGI exited " + result.exitCode + ": "
                            + new String(result.stderr, StandardCharsets.UTF_8).trim());
        }
        return Handler.applyHead(req.method(), CgiOutputParser.parse(result.stdout));
    }

    private static String interpreterFor(Path scriptPath) {
        String name = scriptPath.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".py")) return "python3";
        if (name.endsWith(".pl")) return "perl";
        return null;
    }

    /** Build the CGI/1.1 environment variables for this request. */
    private static Map<String, String> buildEnv(HttpRequest req, String pathInfo, Path scriptPath) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("GATEWAY_INTERFACE", "CGI/1.1");
        env.put("SERVER_PROTOCOL", req.version() == null ? "HTTP/1.1" : req.version());
        env.put("REQUEST_METHOD", req.methodName());
        env.put("PATH_INFO", pathInfo == null ? req.path() : pathInfo);
        env.put("QUERY_STRING", req.queryString() == null ? "" : req.queryString());
        env.put("SCRIPT_FILENAME", scriptPath.toAbsolutePath().toString());
        String ct = req.header("content-type");
        if (ct != null) env.put("CONTENT_TYPE", ct);
        env.put("CONTENT_LENGTH", Integer.toString(req.bodyLength()));
        return env;
    }

}
