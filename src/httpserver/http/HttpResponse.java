package httpserver.http;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An immutable HTTP response. Use {@link #builder(HttpStatus)} to build one.
 * Serialization lives in {@link ResponseWriter}.
 */
public final class HttpResponse {

    private final int statusCode;
    private final String reason;
    private final Map<String, List<String>> headers;
    private final byte[] body;
    private final int forcedContentLength; // HEAD: advertise GET's size, send no body

    private HttpResponse(Builder b) {
        this.statusCode = b.statusCode;
        this.reason = b.reason;
        Map<String, List<String>> hm = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : b.headers.entrySet()) {
            hm.put(e.getKey(), List.copyOf(e.getValue()));
        }
        this.headers = Collections.unmodifiableMap(hm);
        this.body = b.body == null ? new byte[0] : b.body;
        this.forcedContentLength = b.forcedContentLength;
    }

    public int statusCode() { return statusCode; }
    public String reason() { return reason; }
    public Map<String, List<String>> headers() { return headers; }
    public byte[] bodyBytes() { return body; }
    public int forcedContentLength() { return forcedContentLength; }

    /** First value for a header name (case-insensitive), or null. */
    public String header(String name) {
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) {
                return e.getValue().get(0);
            }
        }
        return null;
    }

    /** Copy of this response in a mutable builder (used for HEAD and similar tweaks). */
    public Builder toBuilder() {
        Builder b = new Builder(statusCode, reason);
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            b.headers.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        b.body = this.body;
        b.forcedContentLength = this.forcedContentLength;
        return b;
    }

    public static Builder builder(HttpStatus status) {
        return new Builder(status.code(), status.reason());
    }

    public static Builder builder(int code) {
        return new Builder(code, HttpStatus.reasonOf(code));
    }

    public static final class Builder {
        private final int statusCode;
        private final String reason;
        private final Map<String, List<String>> headers = new LinkedHashMap<>();
        private byte[] body = new byte[0];
        private int forcedContentLength = -1;

        private Builder(int code, String reason) {
            this.statusCode = code;
            this.reason = reason;
        }

        public Builder header(String name, String value) {
            headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            return this;
        }

        public Builder body(byte[] b) {
            this.body = b == null ? new byte[0] : b;
            return this;
        }

        public Builder body(String s) {
            return body(s.getBytes(StandardCharsets.UTF_8));
        }

        public Builder forcedContentLength(int n) {
            this.forcedContentLength = n;
            return this;
        }

        public HttpResponse build() {
            return new HttpResponse(this);
        }
    }
}
