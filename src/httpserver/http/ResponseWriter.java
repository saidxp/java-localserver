package httpserver.http;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serializes an {@link HttpResponse} to bytes: status line, headers,
 * Content-Length, Connection, then body.
 */
public final class ResponseWriter {

    private ResponseWriter() { }

    public static ByteBuffer write(HttpResponse resp, boolean keepAlive) {
        // Working copy of the header map (we add auto headers).
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : resp.headers().entrySet()) {
            headers.put(e.getKey(), new ArrayList<>(e.getValue()));
        }

        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(resp.statusCode()).append(' ')
          .append(resp.reason()).append("\r\n");

        // Auto headers unless already set.
        if (!hasHeader(headers, "Content-Type")) {
            addHeader(headers, "Content-Type", "text/html; charset=utf-8");
        }
        int cl = resp.forcedContentLength() >= 0
                ? resp.forcedContentLength()
                : resp.bodyBytes().length;
        // Replace any existing Content-Length (the writer knows the real length).
        headers.keySet().removeIf(k -> k.equalsIgnoreCase("Content-Length"));
        addHeader(headers, "Content-Length", Integer.toString(cl));
        if (!hasHeader(headers, "Connection")) {
            addHeader(headers, "Connection", keepAlive ? "keep-alive" : "close");
        }
        if (!hasHeader(headers, "Date")) {
            addHeader(headers, "Date", OffsetDateTime.now(ZoneOffset.UTC)
                    .format(DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US)));
        }

        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            for (String v : e.getValue()) {
                sb.append(e.getKey()).append(": ").append(v).append("\r\n");
            }
        }
        sb.append("\r\n");

        byte[] head = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] body = resp.bodyBytes();
        ByteBuffer buf = ByteBuffer.allocate(head.length + body.length);
        buf.put(head);
        buf.put(body);
        buf.flip();
        return buf;
    }

    private static boolean hasHeader(Map<String, List<String>> headers, String name) {
        for (String k : headers.keySet()) {
            if (k.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private static void addHeader(Map<String, List<String>> headers, String name, String value) {
        headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
    }
}
