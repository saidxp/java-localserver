package httpserver.util;

import java.util.LinkedHashMap;
import java.util.Map;

/** Extension to Content-Type mapping. */
public final class MimeTypes {

    private static final Map<String, String> MIME = new LinkedHashMap<>();

    static {
        MIME.put("html", "text/html; charset=utf-8");
        MIME.put("htm", "text/html; charset=utf-8");
        MIME.put("css", "text/css; charset=utf-8");
        MIME.put("js", "application/javascript; charset=utf-8");
        MIME.put("json", "application/json");
        MIME.put("txt", "text/plain; charset=utf-8");
        MIME.put("png", "image/png");
        MIME.put("jpg", "image/jpeg");
        MIME.put("jpeg", "image/jpeg");
        MIME.put("gif", "image/gif");
        MIME.put("svg", "image/svg+xml");
        MIME.put("ico", "image/x-icon");
    }

    private MimeTypes() { }

    public static String forFileName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        return MIME.getOrDefault(fileName.substring(dot + 1).toLowerCase(), "application/octet-stream");
    }
}
