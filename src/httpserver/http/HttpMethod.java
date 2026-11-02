package httpserver.http;

import java.util.Locale;

/** HTTP request methods. Replaces magic strings such as "GET". */
public enum HttpMethod {
    GET, HEAD, POST, PUT, DELETE, CONNECT, OPTIONS, TRACE, PATCH;

    /** Parse a raw method token; returns null when the token is not known. */
    public static HttpMethod fromString(String raw) {
        if (raw == null) return null;
        try {
            return HttpMethod.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
