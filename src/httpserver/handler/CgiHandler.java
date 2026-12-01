package httpserver.handler;

import httpserver.config.RouteConfig;
import httpserver.config.VirtualServerConfig;
import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.util.PathResolver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs one CGI script (Python .py) with ProcessBuilder:
 *   - script path is the interpreter's first argument
 *   - PATH_INFO carries the full requested path
 *   - working directory is the script's own directory
 * Runs no shell, and kills a hanging script after a hard timeout.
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
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(INTERPRETER, scriptPath.toString());
            // relative-path handling: run from the script's own directory
            Path cwd = scriptPath.getParent();
            if (cwd != null) pb.directory(cwd.toFile());

            Map<String, String> env = pb.environment();
            env.put("GATEWAY_INTERFACE", "CGI/1.1");
            env.put("SERVER_PROTOCOL", req.version() == null ? "HTTP/1.1" : req.version());
            env.put("REQUEST_METHOD", req.methodName());
            env.put("PATH_INFO", pathInfo == null ? req.path() : pathInfo);
            env.put("QUERY_STRING", req.queryString() == null ? "" : req.queryString());
            env.put("SCRIPT_FILENAME", scriptPath.toAbsolutePath().toString());
            String ct = req.header("content-type");
            if (ct != null) env.put("CONTENT_TYPE", ct);
            env.put("CONTENT_LENGTH", Integer.toString(req.bodyLength()));

            process = pb.start();

            // Feed any request body to the CGI's stdin (for POST/PUT).
            try (OutputStream stdin = process.getOutputStream()) {
                if (req.bodyLength() > 0) {
                    stdin.write(req.body());
                }
                stdin.flush();
            } catch (IOException ignored) {
                // Broken pipe if the script exits early; its output still counts.
            }

            byte[] stdout = readAll(process.getInputStream());
            byte[] stderr = readAll(process.getErrorStream());

            boolean finished = process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                return error500("CGI timed out");
            }
            int exit = process.exitValue();
            if (exit != 0 && stdout.length == 0) {
                return error500("CGI exited " + exit + ": "
                        + new String(stderr, StandardCharsets.UTF_8).trim());
            }

            return parseCgiOutput(stdout);

        } catch (IOException e) {
            return error500("CGI execution failed: " + e.getMessage());
        } catch (InterruptedException e) {
            if (process != null) process.destroyForcibly();
            Thread.currentThread().interrupt();
            return error500("CGI interrupted");
        }
    }

    /** Parse CGI output: optional headers block, then body. */
    private static HttpResponse parseCgiOutput(byte[] out) {
        String text = new String(out, StandardCharsets.UTF_8);
        int split = headerSplit(text);
        String headPart = split < 0 ? text : text.substring(0, split);
        String bodyPart = split < 0 ? "" : text.substring(afterBlankLine(text, split));

        int statusCode = HttpStatus.OK.code();
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (String line : headPart.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (name.equalsIgnoreCase("Status")) {
                int sp = value.indexOf(' ');
                int code = sp < 0 ? parseIntSafe(value) : parseIntSafe(value.substring(0, sp));
                if (code >= 100 && code <= 599) statusCode = code;
            } else {
                headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            }
        }
        HttpResponse.Builder b = HttpResponse.builder(statusCode);
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            for (String v : e.getValue()) b.header(e.getKey(), v);
        }
        b.body(bodyPart.getBytes(StandardCharsets.UTF_8));
        return b.build();
    }

    private static int headerSplit(String s) {
        int a = s.indexOf("\r\n\r\n");
        int b = s.indexOf("\n\n");
        if (a >= 0 && (b < 0 || a <= b)) return a;
        if (b >= 0) return b;
        return -1;
    }

    private static int afterBlankLine(String s, int split) {
        return s.startsWith("\r\n\r\n", split) ? split + 4 : split + 2;
    }

    private static HttpResponse error500(String msg) {
        return HttpResponse.builder(HttpStatus.INTERNAL_SERVER_ERROR)
                .header("Content-Type", "text/plain; charset=utf-8")
                .body("500 Internal Server Error: " + msg)
                .build();
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
