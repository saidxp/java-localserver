package httpserver.http;

import httpserver.util.UrlUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An immutable, fully parsed HTTP request. Header names are stored lower-cased
 * for case-insensitive lookup.
 */
public final class HttpRequest {

    private final HttpMethod method;
    private final String methodName;
    private final String path;
    private final String queryString;
    private final String version;
    private final Map<String, List<String>> headers;
    private final byte[] body;
    private final boolean chunked;

    private HttpRequest(Builder b) {
        this.method = b.method;
        this.methodName = b.methodName;
        this.path = b.path;
        this.queryString = b.queryString;
        this.version = b.version;
        Map<String, List<String>> hm = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : b.headers.entrySet()) {
            hm.put(e.getKey(), List.copyOf(e.getValue()));
        }
        this.headers = Collections.unmodifiableMap(hm);
        this.body = b.body == null ? new byte[0] : b.body;
        this.chunked = b.chunked;
    }

    /** Parsed method; null when the token is not a known HTTP method. */
    public HttpMethod method() { return method; }

    /** Raw method token as received, e.g. "GET". Used in messages. */
    public String methodName() { return methodName; }

    public String path() { return path; }
    public String queryString() { return queryString; }
    public String version() { return version; }

    /** First value for a header, or null if absent. */
    public String header(String name) {
        List<String> v = headers.get(name.toLowerCase(Locale.ROOT));
        return (v == null || v.isEmpty()) ? null : v.get(0);
    }

    public byte[] body() { return body; }
    public int bodyLength() { return body.length; }

    public boolean isChunked() { return chunked; }

    /** Whether the connection should be kept alive (HTTP/1.1 default unless closed). */
    public boolean keepAlive() {
        String conn = header("connection");
        if (conn != null && conn.toLowerCase(Locale.ROOT).contains("close")) return false;
        if (version != null && version.equalsIgnoreCase("HTTP/1.0")) {
            return conn != null && conn.toLowerCase(Locale.ROOT).contains("keep-alive");
        }
        return true; // HTTP/1.1 default
    }

    public static final class Builder {
        private HttpMethod method;
        private String methodName = "";
        private String path = "/";
        private String queryString = "";
        private String version = "HTTP/1.1";
        private final Map<String, List<String>> headers = new LinkedHashMap<>();
        private byte[] body = new byte[0];
        private boolean chunked;

        public Builder method(String raw) {
            this.methodName = raw == null ? "" : raw;
            this.method = HttpMethod.fromString(raw);
            return this;
        }

        public Builder method(HttpMethod m) {
            this.method = m;
            this.methodName = m == null ? "" : m.name();
            return this;
        }

        public Builder target(String t) {
            String value = t == null ? "" : t;
            int q = value.indexOf('?');
            if (q >= 0) {
                this.path = UrlUtils.urlDecode(value.substring(0, q));
                this.queryString = value.substring(q + 1);
            } else {
                this.path = UrlUtils.urlDecode(value);
                this.queryString = "";
            }
            return this;
        }

        public Builder version(String v) {
            this.version = v;
            return this;
        }

        public Builder addHeader(String name, String value) {
            headers.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(value);
            return this;
        }

        public Builder body(byte[] b) {
            this.body = b == null ? new byte[0] : b;
            return this;
        }

        public Builder chunked(boolean c) {
            this.chunked = c;
            return this;
        }

        public HttpRequest build() {
            return new HttpRequest(this);
        }
    }
}
