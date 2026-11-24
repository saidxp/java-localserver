package httpserver.session;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cookie helpers: parse a request "Cookie:" header into name/value pairs and
 * build a "Set-Cookie:" response value.
 */
public final class Cookie {

    public final String name;
    public final String value;

    public Cookie(String name, String value) {
        this.name = name;
        this.value = value;
    }

    /** Parse a raw Cookie header value ("a=1; b=2") into a map. */
    public static Map<String, String> parseRequest(String headerValue) {
        Map<String, String> map = new LinkedHashMap<>();
        if (headerValue == null || headerValue.isEmpty()) return map;
        for (String pair : headerValue.split(";")) {
            String p = pair.trim();
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            if (eq < 0) {
                map.put(p, "");
            } else {
                map.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
            }
        }
        return map;
    }

    /** Build a Set-Cookie header value. */
    public static String serialize(String name, String value, String path,
                                   long maxAgeSeconds, boolean httpOnly) {
        StringBuilder sb = new StringBuilder();
        sb.append(name).append('=').append(value);
        if (path != null) sb.append("; Path=").append(path);
        if (maxAgeSeconds >= 0) sb.append("; Max-Age=").append(maxAgeSeconds);
        if (httpOnly) sb.append("; HttpOnly");
        sb.append("; SameSite=Lax");
        return sb.toString();
    }
}
