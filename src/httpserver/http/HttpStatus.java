package httpserver.http;

/** HTTP status codes with their reason phrases. */
public enum HttpStatus {
    OK(200, "OK"),
    CREATED(201, "Created"),
    NO_CONTENT(204, "No Content"),
    MOVED_PERMANENTLY(301, "Moved Permanently"),
    FOUND(302, "Found"),
    BAD_REQUEST(400, "Bad Request"),
    FORBIDDEN(403, "Forbidden"),
    NOT_FOUND(404, "Not Found"),
    METHOD_NOT_ALLOWED(405, "Method Not Allowed"),
    REQUEST_TIMEOUT(408, "Request Timeout"),
    PAYLOAD_TOO_LARGE(413, "Payload Too Large"),
    INTERNAL_SERVER_ERROR(500, "Internal Server Error"),
    NOT_IMPLEMENTED(501, "Not Implemented");

    private final int code;
    private final String reason;

    HttpStatus(int code, String reason) {
        this.code = code;
        this.reason = reason;
    }

    public int code() { return code; }
    public String reason() { return reason; }

    /** Look up a status by numeric code; null when the code is not in the enum. */
    public static HttpStatus fromCode(int code) {
        for (HttpStatus s : values()) {
            if (s.code == code) return s;
        }
        return null;
    }

    /** Reason phrase for any code; "Unknown" when the code is not known. */
    public static String reasonOf(int code) {
        HttpStatus s = fromCode(code);
        return s == null ? "Unknown" : s.reason;
    }

    /** The status codes this project serves as dedicated error pages. */
    public static boolean isErrorPage(HttpStatus status) {
        return status == BAD_REQUEST || status == FORBIDDEN || status == NOT_FOUND
                || status == METHOD_NOT_ALLOWED || status == PAYLOAD_TOO_LARGE
                || status == INTERNAL_SERVER_ERROR;
    }
}
