package httpserver.util;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** URL decoding and query-string helpers. */
public final class UrlUtils {
    private UrlUtils() { }

    /** Decode %XX sequences; leave '+' as-is (path context). */
    public static String urlDecode(String s) {
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < in.length; i++) {
            if (in[i] == '%' && i + 2 < in.length) {
                int hi = Character.digit(in[i + 1], 16);
                int lo = Character.digit(in[i + 2], 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            out.write(in[i]);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** First value for query key {@code key}, or null. */
    public static String queryParam(String qs, String key) {
        if (qs == null || qs.isEmpty()) return null;
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0 && pair.substring(0, eq).equals(key)) {
                return urlDecode(pair.substring(eq + 1));
            }
        }
        return null;
    }
}
