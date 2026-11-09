package httpserver.http;

import java.nio.charset.StandardCharsets;

/** Unit tests for RequestParser: partial input, complete input, chunked decode. */
public class RequestParserTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("  PASS  " + name);
        } else {
            failed++;
            System.out.println("  FAIL  " + name + "  " + detail);
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    public static void main(String[] args) {
        long max = 1_048_576L;

        // 1) Partial headers -> INCOMPLETE.
        RequestParser.Result r1 = RequestParser.parse(bytes("GET / HTTP/1.1\r\nHost: x\r\n"), max);
        check("partial headers -> INCOMPLETE", r1.status == RequestParser.Status.INCOMPLETE, "" + r1.status);

        // 2) Complete GET with query string.
        String get = "GET /a?x=1 HTTP/1.1\r\nHost: x\r\n\r\n";
        RequestParser.Result r2 = RequestParser.parse(bytes(get), max);
        check("complete GET -> COMPLETE", r2.status == RequestParser.Status.COMPLETE, "" + r2.status);
        check("method parsed", r2.request.method() == HttpMethod.GET, "" + r2.request.method());
        check("path parsed", "/a".equals(r2.request.path()), r2.request.path());
        check("query parsed", "x=1".equals(r2.request.queryString()), r2.request.queryString());
        check("consumed = full request", r2.consumedBytes == get.length(), "" + r2.consumedBytes);

        // 3) Partial body -> INCOMPLETE, then complete when the rest arrives.
        String head = "POST /u HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\n";
        RequestParser.Result r3 = RequestParser.parse(bytes(head + "he"), max);
        check("partial body -> INCOMPLETE", r3.status == RequestParser.Status.INCOMPLETE, "" + r3.status);
        RequestParser.Result r4 = RequestParser.parse(bytes(head + "hello"), max);
        check("full body -> COMPLETE", r4.status == RequestParser.Status.COMPLETE, "" + r4.status);
        check("body decoded", "hello".equals(new String(r4.request.body(), StandardCharsets.ISO_8859_1)),
                new String(r4.request.body(), StandardCharsets.ISO_8859_1));

        // 4) Chunked partial -> INCOMPLETE.
        String chunkHead = "POST /c HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n";
        RequestParser.Result r5 = RequestParser.parse(bytes(chunkHead + "5\r\nhel"), max);
        check("partial chunked -> INCOMPLETE", r5.status == RequestParser.Status.INCOMPLETE, "" + r5.status);

        // 5) Chunked complete -> body decoded.
        String chunked = chunkHead + "5\r\nhello\r\n6\r\n-world\r\n0\r\n\r\n";
        RequestParser.Result r6 = RequestParser.parse(bytes(chunked), max);
        check("complete chunked -> COMPLETE", r6.status == RequestParser.Status.COMPLETE, "" + r6.status);
        check("chunked body decoded",
                "hello-world".equals(new String(r6.request.body(), StandardCharsets.ISO_8859_1)),
                new String(r6.request.body(), StandardCharsets.ISO_8859_1));
        check("chunked flag set", r6.request.isChunked(), "" + r6.request.isChunked());

        // 6) Malformed request line -> 400.
        RequestParser.Result r7 = RequestParser.parse(bytes("NOT-HTTP-GARBAGE\r\n\r\n"), max);
        check("malformed request -> ERROR BAD_REQUEST",
                r7.status == RequestParser.Status.ERROR && r7.errorStatus == HttpStatus.BAD_REQUEST,
                r7.status + " / " + r7.errorStatus);

        // 7) Body over the limit -> 413.
        String tooBigHead = "POST /u HTTP/1.1\r\nHost: x\r\nContent-Length: 10\r\n\r\n0123456789";
        RequestParser.Result r8 = RequestParser.parse(bytes(tooBigHead), 5L);
        check("body over limit -> ERROR PAYLOAD_TOO_LARGE",
                r8.status == RequestParser.Status.ERROR && r8.errorStatus == HttpStatus.PAYLOAD_TOO_LARGE,
                r8.status + " / " + r8.errorStatus);

        System.out.println("RequestParserTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
