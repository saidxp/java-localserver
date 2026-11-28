package httpserver.handler;

import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Builds error responses. Serves a configured custom page when present,
 * otherwise a built-in default HTML page.
 */
public final class ErrorPageHandler {

    private final Map<Integer, String> errorPages;

    public ErrorPageHandler(Map<Integer, String> errorPages) {
        this.errorPages = errorPages;
    }

    public HttpResponse build(HttpStatus status, String message) {
        return build(status.code(), message);
    }

    public HttpResponse build(int code, String message) {
        byte[] page = null;
        String configured = errorPages == null ? null : errorPages.get(code);
        if (configured != null) {
            try {
                Path p = Path.of(configured);
                if (Files.isRegularFile(p)) page = Files.readAllBytes(p);
            } catch (IOException ignored) {
                page = null; // fall back to default
            }
        }

        if (page == null) {
            page = defaultPage(code, message).getBytes(StandardCharsets.UTF_8);
        } else {
            // Custom page may contain placeholders for message and code.
            String text = new String(page, StandardCharsets.UTF_8);
            text = text.replace("{{message}}", escape(message == null ? "" : message));
            text = text.replace("{{code}}", Integer.toString(code));
            page = text.getBytes(StandardCharsets.UTF_8);
        }

        return HttpResponse.builder(code)
                .header("Content-Type", "text/html; charset=utf-8")
                .body(page)
                .build();
    }

    private static String defaultPage(int code, String message) {
        String reason = HttpStatus.reasonOf(code);
        return "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<title>" + code + " " + reason + "</title></head>"
                + "<body style=\"font-family:sans-serif;text-align:center;padding:3rem\">"
                + "<h1>" + code + " " + reason + "</h1>"
                + "<p>" + escape(message == null ? reason : message) + "</p>"
                + "<hr><small>LocalServer</small></body></html>";
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
