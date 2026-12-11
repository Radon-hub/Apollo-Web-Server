import io.radon.http.domain.HttpVersion;
import io.radon.http.parser.BodyKind;
import io.radon.http.parser.HttpLimits;
import io.radon.http.parser.HttpRequestParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class HttpRequestParserTest {

    // ------------------------------------------------------------- test helpers

    /** Joins lines with CRLF and ends the head with a blank line. */
    private static String head(String... lines) {
        return String.join("\r\n", lines) + "\r\n\r\n";
    }

    private static ByteBuffer bytes(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static HttpRequestParser parseWhole(String text) {
        HttpRequestParser parser = new HttpRequestParser();
        parser.parse(bytes(text));
        return parser;
    }

    private static HttpRequestParser.Result resultOf(HttpRequestParser parser, String text) {
        return parser.parse(bytes(text));
    }

    // ------------------------------------------------------------ valid requests

    @Test
    void parsesASimpleGet() {
        HttpRequestParser parser = new HttpRequestParser();
        ByteBuffer data = bytes(head("GET /index.html?x=1 HTTP/1.1", "Host: example.com", "Accept: */*"));

        assertEquals(HttpRequestParser.Result.COMPLETE, parser.parse(data));

        assertEquals("GET", parser.method());
        assertEquals("/index.html?x=1", parser.target());
        assertEquals(HttpVersion.HTTP_1_1, parser.version());
        assertEquals(2, parser.headerCount());
        assertEquals("Host", parser.headerName(0));
        assertEquals("example.com", parser.headerValue(0));
        assertEquals(BodyKind.NONE, parser.bodyKind());
        assertEquals(0, parser.contentLength());
        assertEquals(0, data.remaining(), "the whole head must be consumed");
    }

    @Test
    void headerLookupIsCaseInsensitiveAndTrimsWhitespace() {
        HttpRequestParser parser = parseWhole(head(
                "GET / HTTP/1.1", "HOST:   example.com  ", "x-Custom-Header:\t value with spaces \t", "Empty:"));

        assertEquals("example.com", parser.header("host"));
        assertEquals("value with spaces", parser.header("X-CUSTOM-HEADER"));
        assertEquals("", parser.header("empty"));
        assertEquals(null, parser.header("missing"));
        assertEquals(-1, parser.indexOfHeader("missing"));
        assertEquals(1, parser.indexOfHeader("X-Custom-Header"));
    }

    @Test
    void duplicateHeadersAreKeptInOrder() {
        HttpRequestParser parser = parseWhole(head("GET / HTTP/1.1", "Host: a", "Accept: x", "Accept: y"));
        assertEquals(3, parser.headerCount());
        assertEquals("x", parser.headerValue(1));
        assertEquals("y", parser.headerValue(2));
        assertEquals("x", parser.header("Accept"), "first occurrence wins for lookups");
    }

    @Test
    void contentLengthBodyIsFramedAndLeftInTheBuffer() {
        HttpRequestParser parser = new HttpRequestParser();
        ByteBuffer data = bytes(head("POST /submit HTTP/1.1", "Host: a", "Content-Length: 5") + "hello");

        assertEquals(HttpRequestParser.Result.COMPLETE, parser.parse(data));

        assertEquals(BodyKind.CONTENT_LENGTH, parser.bodyKind());
        assertEquals(5, parser.contentLength());
        assertEquals(5, data.remaining(), "body bytes must not be consumed by the head parser");
        assertEquals('h', data.get());
    }

    @Test
    void zeroContentLengthMeansNoBody() {
        HttpRequestParser parser = parseWhole(head("POST / HTTP/1.1", "Host: a", "Content-Length: 0"));
        assertEquals(BodyKind.NONE, parser.bodyKind());
    }

    @Test
    void identicalDuplicateContentLengthIsAccepted() {
        HttpRequestParser parser = parseWhole(head(
                "POST / HTTP/1.1", "Host: a", "Content-Length: 7", "Content-Length: 7"));
        assertEquals(BodyKind.CONTENT_LENGTH, parser.bodyKind());
        assertEquals(7, parser.contentLength());
    }

    @Test
    void chunkedTransferEncodingIsRecognisedCaseInsensitively() {
        HttpRequestParser parser = parseWhole(head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: Chunked"));
        assertEquals(BodyKind.CHUNKED, parser.bodyKind());
        assertEquals(-1, parser.contentLength());
    }

    @Test
    void http10DoesNotNeedAHostHeader() {
        HttpRequestParser parser = parseWhole(head("GET /legacy HTTP/1.0"));
        assertEquals(HttpVersion.HTTP_1_0, parser.version());
        assertEquals(0, parser.headerCount());
    }

    @Test
    void acceptsTheOtherRequestTargetForms() {
        assertEquals("http://example.com/a?b=c",
                parseWhole(head("GET http://example.com/a?b=c HTTP/1.1", "Host: example.com")).target());
        assertEquals("example.com:443",
                parseWhole(head("CONNECT example.com:443 HTTP/1.1", "Host: example.com:443")).target());
        assertEquals("*", parseWhole(head("OPTIONS * HTTP/1.1", "Host: a")).target());
        assertEquals("/a%20b%2Fc", parseWhole(head("GET /a%20b%2Fc HTTP/1.1", "Host: a")).target());
    }

    @Test
    void acceptsIpv6AndPortInHost() {
        assertEquals("[::1]:8080", parseWhole(head("GET / HTTP/1.1", "Host: [::1]:8080")).header("host"));
        assertEquals("localhost:8080", parseWhole(head("GET / HTTP/1.1", "Host: localhost:8080")).header("host"));
    }

    @Test
    void unknownMethodsThatAreValidTokensAreAccepted() {
        assertEquals("PURGE", parseWhole(head("PURGE /cache HTTP/1.1", "Host: a")).method());
    }

    @Test
    void obsTextInHeaderValuesIsAllowed() {
        HttpRequestParser parser = parseWhole(head("GET / HTTP/1.1", "Host: a", "X-Name: caf\u00e9"));
        assertEquals("caf\u00e9", parser.header("x-name"));
    }

    // ----------------------------------------------------- incremental behaviour

    private static final List<String> SAMPLE_REQUESTS = List.of(
            head("GET /index.html HTTP/1.1", "Host: example.com", "Accept: */*", "User-Agent: test"),
            head("POST /submit HTTP/1.1", "Host: a", "Content-Length: 5") + "hello",
            head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: chunked") + "5\r\nhello\r\n0\r\n\r\n",
            head("GET http://example.com/x HTTP/1.1", "Host: example.com"));

    @Test
    void feedingByteByByteGivesTheSameResultAsFeedingAtOnce() {
        for (String request : SAMPLE_REQUESTS) {
            HttpRequestParser whole = new HttpRequestParser();
            ByteBuffer all = bytes(request);
            assertEquals(HttpRequestParser.Result.COMPLETE, whole.parse(all));
            int headLength = request.length() - all.remaining();

            HttpRequestParser pieces = new HttpRequestParser();
            ByteBuffer input = bytes(request);
            HttpRequestParser.Result result = HttpRequestParser.Result.NEED_MORE;
            int offered = 0;
            while (result == HttpRequestParser.Result.NEED_MORE && offered < request.length()) {
                ByteBuffer one = ByteBuffer.wrap(input.array(), offered, 1);
                offered++;
                result = pieces.parse(one);
                assertEquals(0, one.remaining(), "a single byte must always be consumed while the head is incomplete");
            }

            assertEquals(HttpRequestParser.Result.COMPLETE, result);
            assertEquals(headLength, offered, "must stop exactly at the end of the head");
            assertEquals(whole.method(), pieces.method());
            assertEquals(whole.target(), pieces.target());
            assertEquals(whole.headerCount(), pieces.headerCount());
            assertEquals(whole.bodyKind(), pieces.bodyKind());
        }
    }

    @Test
    void splittingAtEveryPositionGivesTheSameResult() {
        String request = SAMPLE_REQUESTS.get(1);
        HttpRequestParser expected = parseWhole(request);
        for (int split = 1; split < request.length(); split++) {
            HttpRequestParser parser = new HttpRequestParser();
            ByteBuffer first = bytes(request.substring(0, split));
            ByteBuffer second = bytes(request.substring(split));
            HttpRequestParser.Result r = parser.parse(first);
            if (r == HttpRequestParser.Result.NEED_MORE) {
                r = parser.parse(second);
            }
            assertEquals(HttpRequestParser.Result.COMPLETE, r, "split at " + split);
            assertEquals(expected.target(), parser.target(), "split at " + split);
            assertEquals(expected.contentLength(), parser.contentLength(), "split at " + split);
        }
    }

    @Test
    void aCrAtTheEndOfAChunkWaitsForItsLf() {
        HttpRequestParser parser = new HttpRequestParser();
        assertEquals(HttpRequestParser.Result.NEED_MORE, resultOf(parser, "GET / HTTP/1.1\r"));
        assertEquals(HttpRequestParser.Result.NEED_MORE, resultOf(parser, "\nHost: a\r\n\r"));
        assertEquals(HttpRequestParser.Result.COMPLETE, resultOf(parser, "\n"));
    }

    @Test
    void pipelinedRequestsAreParsedOneAfterAnother() {
        HttpRequestParser parser = new HttpRequestParser();
        ByteBuffer data = bytes(head("GET /one HTTP/1.1", "Host: a") + head("GET /two HTTP/1.1", "Host: a"));

        assertEquals(HttpRequestParser.Result.COMPLETE, parser.parse(data));
        assertEquals("/one", parser.target());
        parser.reset();
        assertEquals(HttpRequestParser.Result.COMPLETE, parser.parse(data));
        assertEquals("/two", parser.target());
        assertEquals(0, data.remaining());
    }

    @Test
    void resetAfterAnErrorAllowsParsingAgain() {
        HttpRequestParser parser = new HttpRequestParser();
        assertEquals(HttpRequestParser.Result.ERROR, resultOf(parser, "GET / HTTP/9.9\r\n\r\n"));
        parser.reset();
        assertEquals(HttpRequestParser.Result.COMPLETE, resultOf(parser, head("GET / HTTP/1.1", "Host: a")));
    }

    @Test
    void anOversizedRequestDoesNotBloatTheParserForLaterRequests() {
        HttpRequestParser parser = new HttpRequestParser();
        String big = head("GET / HTTP/1.1", "Host: a", "X-Big: " + "a".repeat(12_000));
        assertEquals(HttpRequestParser.Result.COMPLETE, resultOf(parser, big));
        parser.reset();
        assertEquals(HttpRequestParser.Result.COMPLETE, resultOf(parser, head("GET /small HTTP/1.1", "Host: a")));
        assertEquals("/small", parser.target());
    }

    // ------------------------------------------------------------ rejections

    /** One malicious or malformed input and the status the server must answer with. */
    private record Case(String name, String input, int status) {}

    private static List<Case> rejections() {
        String bigHeaders = "X: y\r\n".repeat(101);
        return List.of(
                // line endings
                new Case("bare LF in request line", "GET / HTTP/1.1\nHost: a\r\n\r\n", 400),
                new Case("bare LF in header", "GET / HTTP/1.1\r\nHost: a\nX: y\r\n\r\n", 400),
                new Case("bare CR in header", "GET / HTTP/1.1\r\nHost: a\rX: y\r\n\r\n", 400),
                new Case("bare CR hides a header", "GET / HTTP/1.1\r\nHost: a\rXX: y\r\n\r\n", 400),
                new Case("bare CR in request line", "GET / HTTP/1.1\rX\r\nHost: a\r\n\r\n", 400),
                new Case("LF-only blank line", "GET / HTTP/1.1\r\nHost: a\r\n\n", 400),
                new Case("leading blank line", "\r\nGET / HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                // request line
                new Case("empty method", " / HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("invalid method character", "G@T / HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("double space", "GET  / HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("tab as separator", "GET\t/ HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("missing version", "GET /\r\nHost: a\r\n\r\n", 400),
                new Case("trailing space after version", "GET / HTTP/1.1 \r\nHost: a\r\n\r\n", 400),
                new Case("method too long", "A".repeat(33) + " / HTTP/1.1\r\nHost: a\r\n\r\n", 501),
                // versions
                new Case("HTTP/2.0", "GET / HTTP/2.0\r\nHost: a\r\n\r\n", 505),
                new Case("HTTP/1.2", "GET / HTTP/1.2\r\nHost: a\r\n\r\n", 505),
                new Case("HTTP/0.9", "GET / HTTP/0.9\r\nHost: a\r\n\r\n", 505),
                new Case("lowercase http", "GET / http/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("version with suffix", "GET / HTTP/1.1x\r\nHost: a\r\n\r\n", 400),
                new Case("garbage version", "GET / JUNK\r\nHost: a\r\n\r\n", 400),
                // request target
                new Case("fragment in target", "GET /a#b HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("non-ASCII in target", "GET /caf\u00e9 HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("control char in target", "GET /a\u0001b HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("bad percent hex", "GET /%G1 HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("truncated percent", "GET /a%4 HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("percent at end", "GET /a% HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("encoded NUL", "GET /a%00b HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("CONNECT with origin-form", "CONNECT /x HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("CONNECT without port", "CONNECT example.com HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("authority-form on GET", "GET example.com:80 HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("asterisk on GET", "GET * HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("asterisk with extra", "OPTIONS *x HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("unsupported scheme", "GET ftp://x/ HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("absolute-form without host", "GET http:// HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("absolute-form with userinfo", "GET http://user@host/ HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                new Case("absolute-form bad port", "GET http://host:99999/ HTTP/1.1\r\nHost: a\r\n\r\n", 400),
                // header syntax
                new Case("space before colon", "GET / HTTP/1.1\r\nHost : a\r\n\r\n", 400),
                new Case("obsolete line folding (space)", "GET / HTTP/1.1\r\nHost: a\r\nX: y\r\n z\r\n\r\n", 400),
                new Case("obsolete line folding (tab)", "GET / HTTP/1.1\r\nHost: a\r\nX: y\r\n\tz\r\n\r\n", 400),
                new Case("header without colon", "GET / HTTP/1.1\r\nHost: a\r\nBroken\r\n\r\n", 400),
                new Case("empty header name", "GET / HTTP/1.1\r\nHost: a\r\n: v\r\n\r\n", 400),
                new Case("space in header name", "GET / HTTP/1.1\r\nHost: a\r\nX Y: v\r\n\r\n", 400),
                new Case("separator in header name", "GET / HTTP/1.1\r\nHost: a\r\nX(: v\r\n\r\n", 400),
                new Case("NUL in header value", "GET / HTTP/1.1\r\nHost: a\r\nX: a\u0000b\r\n\r\n", 400),
                new Case("control char in header value", "GET / HTTP/1.1\r\nHost: a\r\nX: a\u0001b\r\n\r\n", 400),
                new Case("DEL in header value", "GET / HTTP/1.1\r\nHost: a\r\nX: a\u007fb\r\n\r\n", 400),
                // Host
                new Case("missing Host on 1.1", "GET / HTTP/1.1\r\nAccept: x\r\n\r\n", 400),
                new Case("two Host headers", "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n", 400),
                new Case("two Host headers on HTTP/1.0", "GET / HTTP/1.0\r\nHost: a\r\nHost: b\r\n\r\n", 400),
                new Case("empty Host", "GET / HTTP/1.1\r\nHost:\r\n\r\n", 400),
                new Case("Host with space", "GET / HTTP/1.1\r\nHost: exa mple\r\n\r\n", 400),
                new Case("Host with userinfo", "GET / HTTP/1.1\r\nHost: user@host\r\n\r\n", 400),
                new Case("Host with slash", "GET / HTTP/1.1\r\nHost: a/b\r\n\r\n", 400),
                new Case("Host with bad port", "GET / HTTP/1.1\r\nHost: a:80x\r\n\r\n", 400),
                new Case("Host with huge port", "GET / HTTP/1.1\r\nHost: a:65536\r\n\r\n", 400),
                new Case("Host with empty port", "GET / HTTP/1.1\r\nHost: a:\r\n\r\n", 400),
                new Case("unterminated IPv6 Host", "GET / HTTP/1.1\r\nHost: [::1\r\n\r\n", 400),
                // body length ambiguity (request smuggling)
                new Case("Content-Length and Transfer-Encoding", head("POST / HTTP/1.1", "Host: a", "Content-Length: 5", "Transfer-Encoding: chunked"), 400),
                new Case("Transfer-Encoding then Content-Length", head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: chunked", "Content-Length: 5"), 400),
                new Case("differing Content-Lengths", head("POST / HTTP/1.1", "Host: a", "Content-Length: 5", "Content-Length: 6"), 400),
                new Case("Content-Length plus sign", head("POST / HTTP/1.1", "Host: a", "Content-Length: +5"), 400),
                new Case("Content-Length minus sign", head("POST / HTTP/1.1", "Host: a", "Content-Length: -1"), 400),
                new Case("Content-Length inner space", head("POST / HTTP/1.1", "Host: a", "Content-Length: 5 5"), 400),
                new Case("Content-Length hex", head("POST / HTTP/1.1", "Host: a", "Content-Length: 0x10"), 400),
                new Case("Content-Length list", head("POST / HTTP/1.1", "Host: a", "Content-Length: 5, 5"), 400),
                new Case("Content-Length empty", head("POST / HTTP/1.1", "Host: a", "Content-Length:"), 400),
                new Case("Content-Length letters", head("POST / HTTP/1.1", "Host: a", "Content-Length: five"), 400),
                new Case("Content-Length overflow", head("POST / HTTP/1.1", "Host: a", "Content-Length: 99999999999999999999"), 413),
                new Case("Content-Length over limit", head("POST / HTTP/1.1", "Host: a", "Content-Length: 1048577"), 413),
                new Case("Transfer-Encoding gzip only", head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: gzip"), 400),
                new Case("Transfer-Encoding gzip, chunked", head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: gzip, chunked"), 501),
                new Case("Transfer-Encoding chunked, gzip", head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: chunked, gzip"), 400),
                new Case("Transfer-Encoding chunked twice", head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: chunked, chunked"), 400),
                new Case("Transfer-Encoding empty", head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding:"), 400),
                new Case("Transfer-Encoding empty token", head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: ,chunked"), 400),
                new Case("two Transfer-Encoding headers", head("POST / HTTP/1.1", "Host: a", "Transfer-Encoding: chunked", "Transfer-Encoding: chunked"), 400),
                new Case("Transfer-Encoding on HTTP/1.0", head("POST / HTTP/1.0", "Transfer-Encoding: chunked"), 400),
                // limits
                new Case("request line too long", "GET /" + "a".repeat(9_000) + " HTTP/1.1\r\nHost: a\r\n\r\n", 414),
                new Case("head too large", head("GET / HTTP/1.1", "Host: a", "X: " + "a".repeat(20_000)), 431),
                new Case("too many headers", "GET / HTTP/1.1\r\nHost: a\r\n" + bigHeaders + "\r\n", 431));
    }

    @Test
    void rejectsEveryMalformedOrMaliciousInputWithTheRightStatus() {
        List<String> problems = new ArrayList<>();
        for (Case c : rejections()) {
            HttpRequestParser parser = new HttpRequestParser();
            HttpRequestParser.Result result = parser.parse(bytes(c.input()));
            if (result != HttpRequestParser.Result.ERROR) {
                problems.add(c.name() + ": expected ERROR " + c.status() + " but got " + result);
            } else if (parser.errorStatus() != c.status()) {
                problems.add(c.name() + ": expected " + c.status() + " but got " + parser.errorStatus()
                        + " (" + parser.errorReason() + ")");
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void rejectsTheSameInputsWhenTheyArriveOneByteAtATime() {
        List<String> problems = new ArrayList<>();
        for (Case c : rejections()) {
            HttpRequestParser parser = new HttpRequestParser();
            byte[] all = c.input().getBytes(StandardCharsets.ISO_8859_1);
            HttpRequestParser.Result result = HttpRequestParser.Result.NEED_MORE;
            for (int i = 0; i < all.length && result == HttpRequestParser.Result.NEED_MORE; i++) {
                result = parser.parse(ByteBuffer.wrap(all, i, 1));
            }
            if (result != HttpRequestParser.Result.ERROR || parser.errorStatus() != c.status()) {
                problems.add(c.name() + ": got " + result + " " + parser.errorStatus());
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void stopsConsumingAtTheHeadLimitWhenTheClientNeverEndsTheHead() {
        HttpRequestParser parser = new HttpRequestParser();
        String start = "GET / HTTP/1.1\r\nHost: a\r\nX: ";
        ByteBuffer data = bytes(start + "a".repeat(1_000_000));
        int total = data.remaining();

        assertEquals(HttpRequestParser.Result.ERROR, parser.parse(data));

        assertEquals(431, parser.errorStatus());
        assertTrue(total - data.remaining() <= HttpLimits.DEFAULT.maxHeadBytes(), "consumed more than the head limit");
    }

    @Test
    void anErrorIsStickyUntilReset() {
        HttpRequestParser parser = new HttpRequestParser();
        assertEquals(HttpRequestParser.Result.ERROR, resultOf(parser, "G@T / HTTP/1.1\r\n\r\n"));
        assertEquals(HttpRequestParser.Result.ERROR, resultOf(parser, head("GET / HTTP/1.1", "Host: a")));
    }

    @Test
    void customLimitsAreHonoured() {
        HttpRequestParser parser = new HttpRequestParser(new HttpLimits(64, 128, 2, 10));
        assertEquals(HttpRequestParser.Result.ERROR,
                resultOf(parser, head("GET / HTTP/1.1", "Host: a", "A: 1", "B: 2")));
        assertEquals(431, parser.errorStatus());

        parser = new HttpRequestParser(new HttpLimits(64, 128, 5, 10));
        assertEquals(HttpRequestParser.Result.ERROR,
                resultOf(parser, head("POST / HTTP/1.1", "Host: a", "Content-Length: 11")));
        assertEquals(413, parser.errorStatus());
    }

    // ------------------------------------------------------------------ fuzzing

    /**
     * Mutates valid requests and feeds random bytes in random chunk sizes. The parser must never
     * throw, never consume past its limit, and always end in a valid state. A real fuzzing
     * harness (Jazzer) comes later; this keeps regressions out in the meantime.
     */
    @Test
    void survivesMutatedAndRandomInput() {
        Random random = new Random(20260101);
        int limit = HttpLimits.DEFAULT.maxHeadBytes();
        int completes = 0;
        int errors = 0;
        for (int iteration = 0; iteration < 60_000; iteration++) {
            byte[] input;
            if (iteration % 4 == 0) {
                input = new byte[random.nextInt(300)];
                random.nextBytes(input);
            } else {
                input = SAMPLE_REQUESTS.get(random.nextInt(SAMPLE_REQUESTS.size())).getBytes(StandardCharsets.ISO_8859_1);
                int mutations = 1 + random.nextInt(4);
                for (int m = 0; m < mutations; m++) {
                    input[random.nextInt(input.length)] = (byte) random.nextInt(256);
                }
            }

            HttpRequestParser parser = new HttpRequestParser();
            int offset = 0;
            HttpRequestParser.Result result = HttpRequestParser.Result.NEED_MORE;
            while (result == HttpRequestParser.Result.NEED_MORE && offset < input.length) {
                int chunk = Math.min(input.length - offset, 1 + random.nextInt(40));
                ByteBuffer buffer = ByteBuffer.wrap(input, offset, chunk);
                result = parser.parse(buffer); // must not throw
                offset += chunk - buffer.remaining();
                assertTrue(offset <= limit, "consumed past the head limit");
            }
            if (result == HttpRequestParser.Result.COMPLETE) {
                completes++;
                parser.method();
                parser.target();
                for (int i = 0; i < parser.headerCount(); i++) {
                    parser.headerName(i);
                    parser.headerValue(i);
                }
            } else if (result == HttpRequestParser.Result.ERROR) {
                errors++;
                int status = parser.errorStatus();
                assertTrue(status == 400 || status == 413 || status == 414 || status == 431 || status == 501 || status == 505,
                        "unexpected status " + status);
            }
        }
        assertTrue(completes > 1_000, "fuzzer never produced valid requests: " + completes);
        assertTrue(errors > 1_000, "fuzzer never produced invalid requests: " + errors);
    }
}