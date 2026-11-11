package httpserver.http;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Unit tests for RequestParser against HTTP request smuggling.
 *
 * Request smuggling happens when two servers disagree about where one request
 * ends and the next one starts (for example, one uses Content-Length and the
 * other uses Transfer-Encoding). The parser must reject every ambiguous or
 * malformed framing instead of guessing.
 */
public class RequestSmugglingTest {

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

    private static void expectError(String name, String raw, long maxBody, HttpStatus want) {
        RequestParser.Result r = RequestParser.parse(bytes(raw), maxBody);
        check(name,
                r.status == RequestParser.Status.ERROR && r.errorStatus == want,
                r.status + " / " + r.errorStatus + " / " + r.errorMessage);
    }

    private static void expectBadRequest(String name, String raw) {
        expectError(name, raw, 1_048_576L, HttpStatus.BAD_REQUEST);
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    public static void main(String[] args) {
        long max = 1_048_576L;

        // ------------------------------------------------------------------
        // 1) Ambiguous framing: Content-Length together with Transfer-Encoding.
        // ------------------------------------------------------------------
        expectBadRequest("CL then TE -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n");
        expectBadRequest("TE then CL -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n"
                        + "Content-Length: 0\r\n\r\n0\r\n\r\n");
        expectBadRequest("TE then CL with body bytes -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n"
                        + "Content-Length: 4\r\n\r\n5\r\nhello\r\n0\r\n\r\n");

        // ------------------------------------------------------------------
        // 2) Content-Length conflicts and malformed values.
        // ------------------------------------------------------------------
        String dupSame = "POST /u HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n"
                + "Content-Length: 5\r\n\r\nhello";
        RequestParser.Result dupSameRes = RequestParser.parse(bytes(dupSame), max);
        check("duplicate CL with equal value -> COMPLETE",
                dupSameRes.status == RequestParser.Status.COMPLETE
                        && "hello".equals(text(dupSameRes.request.body()))
                        && dupSameRes.consumedBytes == dupSame.length(),
                dupSameRes.status + " / " + dupSameRes.consumedBytes);

        expectBadRequest("duplicate CL with different values -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n"
                        + "Content-Length: 10\r\n\r\nhello12345");

        String commaSame = "POST /u HTTP/1.1\r\nHost: x\r\nContent-Length: 5, 5\r\n\r\nhello";
        RequestParser.Result commaSameRes = RequestParser.parse(bytes(commaSame), max);
        check("comma CL with equal values -> COMPLETE",
                commaSameRes.status == RequestParser.Status.COMPLETE
                        && "hello".equals(text(commaSameRes.request.body())),
                commaSameRes.status + " / " + commaSameRes.errorMessage);

        expectBadRequest("comma CL with different values -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 5, 6\r\n\r\nhello!");

        expectBadRequest("CL non-numeric -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: abc\r\n\r\nhello");
        expectBadRequest("CL negative -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: -1\r\n\r\nhello");
        expectBadRequest("CL plus sign -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: +5\r\n\r\nhello");
        expectBadRequest("CL empty -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length:\r\n\r\nhello");
        expectBadRequest("CL overflow -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 99999999999999999999\r\n\r\n");

        // ------------------------------------------------------------------
        // 3) Transfer-Encoding must be exactly one final "chunked".
        // ------------------------------------------------------------------
        expectBadRequest("TE gzip only -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\n\r\nabc");
        expectBadRequest("TE chunked not final -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked, gzip\r\n\r\n0\r\n\r\n");
        expectBadRequest("TE xchunked is not chunked -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: xchunked\r\n\r\n0\r\n\r\n");
        expectBadRequest("TE chunked twice -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked, chunked\r\n\r\n0\r\n\r\n");
        expectBadRequest("TE empty -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: \r\n\r\n0\r\n\r\n");

        String teMulti = "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n";
        RequestParser.Result teMultiRes = RequestParser.parse(bytes(teMulti), max);
        check("TE gzip + chunked headers -> COMPLETE",
                teMultiRes.status == RequestParser.Status.COMPLETE
                        && "hello".equals(text(teMultiRes.request.body())),
                teMultiRes.status + " / " + teMultiRes.errorMessage);

        // ------------------------------------------------------------------
        // 4) Header obfuscation that proxies parse differently.
        // ------------------------------------------------------------------
        expectBadRequest("space before colon -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding : chunked\r\n\r\n0\r\n\r\n");
        expectBadRequest("tab before colon -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nContent-Length\t: 5\r\n\r\nhello");
        expectBadRequest("obsolete line folding -> 400",
                "POST / HTTP/1.1\r\nHost: x\r\nX: a\r\n Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n");
        expectBadRequest("header line without colon -> 400",
                "GET / HTTP/1.1\r\nHost: x\r\nBrokenHeader\r\n\r\n");
        expectBadRequest("NUL byte in header value -> 400",
                "GET / HTTP/1.1\r\nHost: x\r\nX: a\u0000b\r\n\r\n");

        // ------------------------------------------------------------------
        // 5) Chunk size parsing must be strict hex digits.
        // ------------------------------------------------------------------
        String chunkHead = "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n";
        expectBadRequest("chunk size plus sign -> 400",
                chunkHead + "+5\r\nhello\r\n0\r\n\r\n");
        expectBadRequest("chunk size leading space -> 400",
                chunkHead + " 5\r\nhello\r\n0\r\n\r\n");
        expectBadRequest("chunk size trailing space -> 400",
                chunkHead + "5 \r\nhello\r\n0\r\n\r\n");
        expectBadRequest("chunk size not hex -> 400",
                chunkHead + "zz\r\nhello\r\n0\r\n\r\n");
        expectBadRequest("chunk size overflow -> 400",
                chunkHead + "FFFFFFFFFFFFFFFF\r\nhello\r\n0\r\n\r\n");
        expectBadRequest("chunk data without CRLF -> 400",
                chunkHead + "5\r\nhelloXY0\r\n\r\n");

        String chunkLeadZero = chunkHead + "005\r\nhello\r\n0\r\n\r\n";
        RequestParser.Result leadZeroRes = RequestParser.parse(bytes(chunkLeadZero), max);
        check("chunk size with leading zeros -> COMPLETE",
                leadZeroRes.status == RequestParser.Status.COMPLETE
                        && "hello".equals(text(leadZeroRes.request.body())),
                leadZeroRes.status + " / " + leadZeroRes.errorMessage);

        String chunkUpperHex = chunkHead + "A\r\n0123456789\r\n0\r\n\r\n";
        RequestParser.Result upperRes = RequestParser.parse(bytes(chunkUpperHex), max);
        check("chunk size with uppercase hex -> COMPLETE",
                upperRes.status == RequestParser.Status.COMPLETE
                        && "0123456789".equals(text(upperRes.request.body())),
                upperRes.status + " / " + upperRes.errorMessage);

        String chunkExt = chunkHead + "5;foo=bar\r\nhello\r\n0\r\n\r\n";
        RequestParser.Result extRes = RequestParser.parse(bytes(chunkExt), max);
        check("chunk extension allowed -> COMPLETE",
                extRes.status == RequestParser.Status.COMPLETE
                        && "hello".equals(text(extRes.request.body())),
                extRes.status + " / " + extRes.errorMessage);

        expectError("chunked body over limit -> 413",
                chunkHead + "6\r\nhello!\r\n0\r\n\r\n", 5L, HttpStatus.PAYLOAD_TOO_LARGE);

        // ------------------------------------------------------------------
        // 6) End of a chunked body: trailing CRLF and trailers.
        // ------------------------------------------------------------------
        String chunkedReq = chunkHead + "5\r\nhello\r\n0\r\n\r\n";
        RequestParser.Result chunkedRes = RequestParser.parse(bytes(chunkedReq), max);
        check("chunked consumed includes final CRLF",
                chunkedRes.status == RequestParser.Status.COMPLETE
                        && chunkedRes.consumedBytes == chunkedReq.length(),
                chunkedRes.status + " / consumed=" + chunkedRes.consumedBytes
                        + " len=" + chunkedReq.length());

        // A pipelined request right after a chunked request must parse cleanly.
        String nextReq = "GET /next HTTP/1.1\r\nHost: x\r\n\r\n";
        byte[] pipelined = bytes(chunkedReq + nextReq);
        RequestParser.Result first = RequestParser.parse(pipelined, max);
        RequestParser.Result second = first.status == RequestParser.Status.COMPLETE
                ? RequestParser.parse(Arrays.copyOfRange(pipelined, (int) first.consumedBytes, pipelined.length), max)
                : null;
        check("GET after chunked request parses cleanly",
                second != null && second.status == RequestParser.Status.COMPLETE
                        && "/next".equals(second.request.path()),
                second == null ? "first=" + first.status
                        : second.status + " / " + second.errorMessage);

        String withTrailer = chunkHead + "5\r\nhello\r\n0\r\nX-Trailer: 1\r\n\r\n";
        RequestParser.Result trailerRes = RequestParser.parse(bytes(withTrailer), max);
        check("chunked trailer accepted and consumed",
                trailerRes.status == RequestParser.Status.COMPLETE
                        && "hello".equals(text(trailerRes.request.body()))
                        && trailerRes.consumedBytes == withTrailer.length(),
                trailerRes.status + " / consumed=" + trailerRes.consumedBytes
                        + " / " + trailerRes.errorMessage);

        expectBadRequest("malformed trailer line -> 400",
                chunkHead + "5\r\nhello\r\n0\r\nBadTrailer\r\n\r\n");
        expectBadRequest("folded trailer line -> 400",
                chunkHead + "5\r\nhello\r\n0\r\n bad: 1\r\n\r\n");

        System.out.println("RequestSmugglingTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
