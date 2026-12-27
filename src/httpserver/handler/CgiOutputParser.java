package httpserver.handler;

import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns raw CGI script output (header block, blank line, body) into an
 * {@link HttpResponse}. A {@code Status:} header sets the status code;
 * without it the status is 200.
 */
public final class CgiOutputParser {

    private CgiOutputParser() { }

    public static HttpResponse parse(byte[] out) {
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

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
