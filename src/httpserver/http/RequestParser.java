package httpserver.http;

import httpserver.util.ByteSearch;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Incremental HTTP request parser. Feed it the accumulated bytes after every
 * read; it reports COMPLETE, INCOMPLETE, or ERROR.
 *
 * Handles:
 *   - request line + headers (terminated by CRLFCRLF)
 *   - Content-Length bodies
 *   - Transfer-Encoding: chunked bodies (decoded, including trailers)
 *   - enforcing the client max body size (413)
 *
 * Framing is strict to block HTTP request smuggling:
 *   - Transfer-Encoding together with Content-Length is rejected (400)
 *   - duplicate or comma-listed Content-Length values must all be equal
 *   - Content-Length must be plain decimal digits
 *   - Transfer-Encoding must list chunked exactly once, as the last coding
 *   - header names/values must be valid (no space before ':', no line folding)
 *   - chunk sizes must be plain hex digits, trailers must be valid headers
 */
public final class RequestParser {

    public enum Status { INCOMPLETE, COMPLETE, ERROR }

    public static final class Result {
        public final Status status;
        public final HttpRequest request;   // set when COMPLETE
        public final HttpStatus errorStatus; // set when ERROR
        public final String errorMessage;
        public final long consumedBytes;    // bytes of buffer used by this request

        Result(Status s, HttpRequest r, HttpStatus code, String msg, long consumed) {
            this.status = s;
            this.request = r;
            this.errorStatus = code;
            this.errorMessage = msg;
            this.consumedBytes = consumed;
        }

        static Result incomplete() {
            return new Result(Status.INCOMPLETE, null, null, null, 0);
        }

        static Result complete(HttpRequest r, long consumed) {
            return new Result(Status.COMPLETE, r, null, null, consumed);
        }

        static Result error(HttpStatus code, String msg) {
            return new Result(Status.ERROR, null, code, msg, 0);
        }
    }

    private static final String TCHAR =
            "!#$%&'*+-.^_`|~0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final int MAX_HEADER_BYTES = 64 * 1024;

    private RequestParser() { }

    /**
     * @param data    all bytes received so far for the current request
     * @param maxBody max allowed body size (bytes)
     */
    public static Result parse(byte[] data, long maxBody) {
        // 1) Locate end of headers.
        int headerEnd = indexOfCRLFCRLF(data);
        if (headerEnd < 0) {
            // Guard against an unbounded header phase.
            if (data.length > MAX_HEADER_BYTES) {
                return Result.error(HttpStatus.BAD_REQUEST, "Request header too large");
            }
            return Result.incomplete();
        }
        int bodyStart = headerEnd + 4; // past the CRLFCRLF

        // 2) Parse request line + headers.
        String headerBlock = new String(data, 0, headerEnd, StandardCharsets.ISO_8859_1);
        String[] lines = headerBlock.split("\r\n", -1);
        if (lines.length == 0 || lines[0].isEmpty()) {
            return Result.error(HttpStatus.BAD_REQUEST, "Empty request");
        }

        String[] requestLine = lines[0].split(" ");
        if (requestLine.length < 2) {
            return Result.error(HttpStatus.BAD_REQUEST, "Malformed request line");
        }
        String version = requestLine.length >= 3 ? requestLine[2] : "HTTP/1.0";
        if (!version.startsWith("HTTP/")) {
            return Result.error(HttpStatus.BAD_REQUEST, "Bad HTTP version");
        }

        HttpRequest.Builder builder = new HttpRequest.Builder();
        builder.method(requestLine[0]);
        builder.target(requestLine[1]);
        builder.version(version);

        Map<String, List<String>> headerMap = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            // No line folding: a line that starts with space/tab is obsolete.
            if (line.startsWith(" ") || line.startsWith("\t")) {
                return Result.error(HttpStatus.BAD_REQUEST, "Obsolete header line folding");
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                return Result.error(HttpStatus.BAD_REQUEST, "Malformed header line");
            }
            String name = line.substring(0, colon);
            // No whitespace is allowed before the colon or inside the name.
            if (!isToken(name)) {
                return Result.error(HttpStatus.BAD_REQUEST, "Invalid header name");
            }
            String value = line.substring(colon + 1).trim();
            if (!isValidHeaderValue(value)) {
                return Result.error(HttpStatus.BAD_REQUEST, "Invalid header value");
            }
            headerMap.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(value);
        }
        for (Map.Entry<String, List<String>> e : headerMap.entrySet()) {
            for (String v : e.getValue()) builder.addHeader(e.getKey(), v);
        }

        // HTTP/1.1 requires a Host header.
        if (version.equalsIgnoreCase("HTTP/1.1")) {
            List<String> hosts = headerMap.get("host");
            if (hosts == null || hosts.isEmpty() || hosts.get(0).trim().isEmpty()) {
                return Result.error(HttpStatus.BAD_REQUEST, "Missing Host header");
            }
        }

        // 3) Body framing.
        String te = firstHeader(headerMap, "transfer-encoding");
        String cl = firstHeader(headerMap, "content-length");
        boolean chunked = false;

        if (te != null) {
            // Transfer-Encoding and Content-Length together is ambiguous: reject it.
            if (cl != null) {
                return Result.error(HttpStatus.BAD_REQUEST,
                        "Both Transfer-Encoding and Content-Length");
            }
            List<String> codings = new ArrayList<>();
            for (String raw : headerMap.get("transfer-encoding")) {
                for (String part : raw.split(",", -1)) {
                    String text = part.trim().toLowerCase(Locale.ROOT);
                    if (text.isEmpty() || !isToken(text)) {
                        return Result.error(HttpStatus.BAD_REQUEST, "Invalid Transfer-Encoding");
                    }
                    codings.add(text);
                }
            }
            if (codings.isEmpty() || !"chunked".equals(codings.get(codings.size() - 1))) {
                return Result.error(HttpStatus.BAD_REQUEST,
                        "Transfer-Encoding must end with chunked");
            }
            int chunkedCount = 0;
            for (String coding : codings) {
                if ("chunked".equals(coding)) chunkedCount++;
            }
            if (chunkedCount != 1) {
                return Result.error(HttpStatus.BAD_REQUEST, "Invalid Transfer-Encoding");
            }
            chunked = true;
        }
        builder.chunked(chunked);

        if (chunked) {
            ChunkDecode cd = decodeChunks(data, bodyStart, maxBody);
            if (cd == null) {
                return Result.error(HttpStatus.BAD_REQUEST, "Malformed chunked body");
            }
            if (cd.tooLarge) {
                return Result.error(HttpStatus.PAYLOAD_TOO_LARGE, "Body exceeds limit");
            }
            if (!cd.complete) return Result.incomplete();
            builder.body(cd.body);
            return Result.complete(builder.build(), cd.consumed);
        }

        Long parsedLength = parseContentLength(headerMap);
        if (parsedLength == null) {
            return Result.error(HttpStatus.BAD_REQUEST, "Invalid Content-Length");
        }
        long contentLength = parsedLength;

        if (contentLength > maxBody) {
            return Result.error(HttpStatus.PAYLOAD_TOO_LARGE, "Body exceeds limit");
        }
        long neededLong = (long) bodyStart + contentLength;
        if (neededLong > Integer.MAX_VALUE) {
            return Result.error(HttpStatus.PAYLOAD_TOO_LARGE, "Body exceeds limit");
        }
        int needed = (int) neededLong;
        if (data.length < needed) return Result.incomplete();

        builder.body(Arrays.copyOfRange(data, bodyStart, needed));
        return Result.complete(builder.build(), needed);
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        List<String> v = headers.get(name);
        return (v == null || v.isEmpty()) ? null : v.get(0);
    }

    /**
     * Parse every Content-Length header. All comma-separated values must be
     * plain decimal digits and must agree. Returns null on any invalid value.
     */
    private static Long parseContentLength(Map<String, List<String>> headers) {
        List<String> values = headers.get("content-length");
        if (values == null || values.isEmpty()) return 0L;
        Long result = null;
        for (String raw : values) {
            for (String part : raw.split(",", -1)) {
                String text = part.trim();
                if (text.isEmpty() || !isDecimalDigits(text)) return null;
                long value;
                try {
                    value = Long.parseLong(text);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (result == null) {
                    result = value;
                } else if (result != value) {
                    return null; // conflicting lengths
                }
            }
        }
        return result == null ? 0L : result;
    }

    /** Container for chunked decode output. */
    private static final class ChunkDecode {
        byte[] body;
        boolean complete;
        boolean tooLarge;
        long consumed;
    }

    /**
     * Decode an HTTP chunked body starting at {@code pos}, then consume the
     * trailer section after the last chunk. Returns null if the framing is
     * invalid.
     */
    private static ChunkDecode decodeChunks(byte[] data, int pos, long maxBody) {
        ChunkDecode out = new ChunkDecode();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int i = pos;
        while (true) {
            int lineEnd = indexOfCRLF(data, i);
            if (lineEnd < 0) return outIncompleteIfValid(out, i); // size line not fully here yet
            String sizeLine = new String(data, i, lineEnd - i, StandardCharsets.ISO_8859_1);
            // Strip the chunk extension after ';'. Only the size part is kept.
            int semi = sizeLine.indexOf(';');
            String sizePart = semi >= 0 ? sizeLine.substring(0, semi) : sizeLine;
            if (!isHexDigits(sizePart)) {
                return null; // invalid chunk size (signs, spaces, bad chars)
            }
            long size;
            try {
                size = Long.parseLong(sizePart, 16);
            } catch (NumberFormatException e) {
                return null; // invalid or overflowing chunk size
            }
            i = lineEnd + 2; // past CRLF

            if (size == 0) {
                // Trailer section: header lines until an empty line.
                int trailerBytes = 0;
                while (true) {
                    int end = indexOfCRLF(data, i);
                    if (end < 0) {
                        if (data.length - i > MAX_HEADER_BYTES) return null;
                        return outIncompleteIfValid(out, i);
                    }
                    trailerBytes += (end - i) + 2;
                    if (trailerBytes > MAX_HEADER_BYTES) return null;
                    if (end == i) {
                        // Empty line: the chunked body is fully consumed.
                        i = end + 2;
                        out.body = bos.toByteArray();
                        out.complete = true;
                        out.consumed = i;
                        return out;
                    }
                    String trailer = new String(data, i, end - i, StandardCharsets.ISO_8859_1);
                    int colon = trailer.indexOf(':');
                    if (colon <= 0 || !isToken(trailer.substring(0, colon))
                            || !isValidHeaderValue(trailer.substring(colon + 1).trim())) {
                        return null; // malformed trailer field
                    }
                    i = end + 2;
                }
            }

            if (size > maxBody || (long) bos.size() + size > maxBody) {
                out.body = null;
                out.complete = false;
                out.tooLarge = true;
                out.consumed = i;
                return out;
            }
            if (size > Integer.MAX_VALUE) return null;
            if ((long) i + size + 2 > data.length) {
                return outIncompleteIfValid(out, i); // chunk data not fully received yet
            }
            bos.write(data, i, (int) size);
            i += (int) size;
            // expect CRLF after chunk data
            if (data[i] != '\r' || data[i + 1] != '\n') return null;
            i += 2;
        }
    }

    private static ChunkDecode outIncompleteIfValid(ChunkDecode out, int pos) {
        out.complete = false;
        out.consumed = pos;
        return out;
    }

    private static boolean isToken(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (TCHAR.indexOf(s.charAt(i)) < 0) return false;
        }
        return true;
    }

    private static boolean isDecimalDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isHexDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isValidHeaderValue(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\t' || c >= ' ' && c != '\u007f') continue;
            return false;
        }
        return true;
    }

    private static int indexOfCRLFCRLF(byte[] data) {
        return ByteSearch.indexOf(data, new byte[]{'\r', '\n', '\r', '\n'}, 0);
    }

    private static int indexOfCRLF(byte[] data, int from) {
        return ByteSearch.indexOf(data, new byte[]{'\r', '\n'}, from);
    }
}
