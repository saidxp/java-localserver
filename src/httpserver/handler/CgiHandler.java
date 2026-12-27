package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.util.PathResolver;
import httpserver.util.ProcessRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs one CGI script (Python .py). The process work is in
 * {@link ProcessRunner} and the output parsing is in
 * {@link CgiOutputParser}. This class only maps an HTTP request to a script
 * call and maps the result back to an HTTP response.
 */
public final class CgiHandler implements Handler {

    private static final long TIMEOUT_MS = 5_000;
    private static final String INTERPRETER = "python3";

    private final ErrorPageHandler errors;

    public CgiHandler(ErrorPageHandler errors) {
        this.errors = errors;
    }

    @Override
    public HttpResponse handle(HttpRequest request, VirtualServerConfig server, RouteConfig route) {
        String base = route.root() != null ? route.root() : server.root();
        Path baseRoot = Paths.get(base).toAbsolutePath().normalize();
        Path target = PathResolver.resolveUnder(baseRoot, PathResolver.stripPrefix(request.path(), route.path()));
        if (target == null) return errors.build(HttpStatus.FORBIDDEN, "Forbidden path");
        if (!Files.isRegularFile(target)) {
            return errors.build(HttpStatus.NOT_FOUND, "CGI script not found");
        }
        HttpResponse resp = run(target, request.path(), request);
        return Handler.applyHead(request.method(), resp);
    }

    private HttpResponse run(Path scriptPath, String pathInfo, HttpRequest req) {
        ProcessRunner.Result result = ProcessRunner.run(
                List.of(INTERPRETER, scriptPath.toString()),
                scriptPath.getParent() == null ? null : scriptPath.getParent().toFile(),
                buildEnv(req, pathInfo, scriptPath),
                req.body(),
                TIMEOUT_MS);

        switch (result.failure) {
            case TIMED_OUT:
                return error500("CGI timed out");
            case READ_FAILED:
                return error500("CGI output read failed: " + result.detail);
            case EXEC_FAILED:
                return error500("CGI execution failed: " + result.detail);
            case INTERRUPTED:
                return error500("CGI interrupted");
            default:
                break;
        }

        if (result.exitCode != 0 && result.stdout.length == 0) {
            return error500("CGI exited " + result.exitCode + ": "
                    + new String(result.stderr, StandardCharsets.UTF_8).trim());
        }

        return CgiOutputParser.parse(result.stdout);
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

    private static HttpResponse error500(String msg) {
        return HttpResponse.builder(HttpStatus.INTERNAL_SERVER_ERROR)
                .header("Content-Type", "text/plain; charset=utf-8")
                .body("500 Internal Server Error: " + msg)
                .build();
    }
}
