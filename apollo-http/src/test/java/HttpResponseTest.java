import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.radon.http.parser.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import io.radon.http.domain.HttpResponse;
import org.junit.jupiter.api.Test;

class HttpResponseTest {

    private static String encode(HttpResponse response, boolean keepAlive, boolean http10) {
        ByteBuffer out = ByteBuffer.allocate(16 * 1024);
        ResponseEncoder.encodeHead(out, response, keepAlive, http10);
        out.flip();
        return StandardCharsets.ISO_8859_1.decode(out).toString();
    }

    private static HttpResponse response() {
        return new HttpResponse();
    }

    // ---------------------------------------------------------------- encoding

    @Test
    void encodesStatusLineHeadersAndLengthInOrder() {
        HttpResponse r = response().status(201).text("hi").header("X-One", "1").header("X-Two", "2");

        String head = encode(r, true, false);

        assertTrue(head.startsWith("HTTP/1.1 201 Created\r\nDate: "), head);
        int type = head.indexOf("Content-Type: text/plain; charset=utf-8\r\n");
        int one = head.indexOf("X-One: 1\r\n");
        int two = head.indexOf("X-Two: 2\r\n");
        int length = head.indexOf("Content-Length: 2\r\n");
        assertTrue(type > 0 && type < one && one < two && two < length, "unexpected header order:\n" + head);
        assertTrue(head.endsWith("\r\n\r\n"));
        assertFalse(head.contains("Connection:"), "keep-alive HTTP/1.1 needs no Connection header");
        assertFalse(head.contains("Server:"), "no server banner by default");
    }

    @Test
    void connectionHeaderReflectsKeepAliveDecision() {
        assertTrue(encode(response(), false, false).contains("Connection: close\r\n"));
        assertTrue(encode(response(), false, true).contains("Connection: close\r\n"));
        assertTrue(encode(response(), true, true).contains("Connection: keep-alive\r\n"));
    }

    @Test
    void noContentAndNotModifiedHaveNoContentLength() {
        assertFalse(encode(response().status(204), true, false).contains("Content-Length"));
        assertFalse(encode(response().status(304), true, false).contains("Content-Length"));
        assertTrue(encode(response().status(200), true, false).contains("Content-Length: 0\r\n"));
    }

    @Test
    void contentLengthIsComputedFromTheBodyIncludingLargeAndZeroValues() {
        assertTrue(encode(response().body(new byte[123_456]), true, false).contains("Content-Length: 123456\r\n"));
        assertTrue(encode(response().body(new byte[10]), true, false).contains("Content-Length: 10\r\n"));
        assertTrue(encode(response(), true, false).contains("Content-Length: 0\r\n"));
    }

    @Test
    void textBodyIsUtf8EncodedAndLengthCountsBytesNotCharacters() {
        HttpResponse r = response().text("caf\u00e9");
        assertEquals(5, r.bodyBytes().length);
        assertTrue(encode(r, true, false).contains("Content-Length: 5\r\n"));
    }

    @Test
    void unknownStatusCodesStillProduceAValidStatusLine() {
        assertTrue(encode(response().status(299), true, false).startsWith("HTTP/1.1 299 Unknown\r\n"));
    }

    @Test
    void resetClearsEverythingForTheNextRequest() {
        HttpResponse r = response().status(404).text("x").header("X-A", "1");
        r.reset();
        String head = encode(r, true, false);
        assertTrue(head.startsWith("HTTP/1.1 200 OK\r\n"));
        assertFalse(head.contains("X-A"));
        assertFalse(head.contains("Content-Type"));
        assertEquals(0, r.bodyBytes().length);
    }

    // ----------------------------------------------------------------- security

    @Test
    void rejectsResponseSplittingInHeaderValues() {
        HttpResponse r = response();
        assertThrows(IllegalArgumentException.class, () -> r.header("X-Redirect", "/a\r\nSet-Cookie: session=evil"));
        assertThrows(IllegalArgumentException.class, () -> r.header("X-Redirect", "/a\nSet-Cookie: x"));
        assertThrows(IllegalArgumentException.class, () -> r.header("X-Redirect", "/a\rx"));
        assertThrows(IllegalArgumentException.class, () -> r.contentType("text/plain\r\nX: y"));
    }

    @Test
    void rejectsControlAndNonAsciiCharactersInHeaderValues() {
        HttpResponse r = response();
        assertThrows(IllegalArgumentException.class, () -> r.header("X", "a\u0000b"));
        assertThrows(IllegalArgumentException.class, () -> r.header("X", "a\u007fb"));
        assertThrows(IllegalArgumentException.class, () -> r.header("X", "caf\u00e9"));
        assertThrows(IllegalArgumentException.class, () -> r.header("X", "\u4e2d"));
        r.header("X", "tabs\tare fine"); // must not throw
    }

    @Test
    void rejectsInvalidHeaderNames() {
        HttpResponse r = response();
        assertThrows(IllegalArgumentException.class, () -> r.header("", "v"));
        assertThrows(IllegalArgumentException.class, () -> r.header("X Y", "v"));
        assertThrows(IllegalArgumentException.class, () -> r.header("X:Y", "v"));
        assertThrows(IllegalArgumentException.class, () -> r.header("X\r\nY", "v"));
        assertThrows(IllegalArgumentException.class, () -> r.header("caf\u00e9", "v"));
    }

    @Test
    void handlersCannotSetTheHeadersApolloManages() {
        HttpResponse r = response();
        for (String name : new String[] {"Content-Length", "content-length", "TRANSFER-ENCODING", "Connection",
                "Date", "Keep-Alive", "Upgrade"}) {
            assertThrows(IllegalArgumentException.class, () -> r.header(name, "x"), name);
        }
        assertThrows(IllegalArgumentException.class, () -> r.header("Content-Type", "text/plain"));
    }

    @Test
    void rejectsStatusCodesOutsideTheFinalResponseRange() {
        HttpResponse r = response();
        for (int code : new int[] {0, 100, 101, 199, 600, -1}) {
            assertThrows(IllegalArgumentException.class, () -> r.status(code), "status " + code);
        }
        r.status(200);
        r.status(599);
    }

    @Test
    void limitsTheTotalSizeOfResponseHeaders() {
        HttpResponse r = response();
        r.header("X-Big", "a".repeat(8_000));
        assertThrows(IllegalStateException.class, () -> r.header("X-More", "a".repeat(500)));
    }

    // --------------------------------------------------------------------- date

    @Test
    void dateIsFormattedAsImfFixdate() {
        assertEquals("Thu, 01 Jan 1970 00:00:00 GMT", HttpDate.format(0));
        assertEquals("Sun, 06 Nov 1994 08:49:37 GMT", HttpDate.format(784_111_777L));
        String line = new String(HttpDate.headerLine(), StandardCharsets.US_ASCII);
        assertTrue(line.matches("Date: [A-Z][a-z]{2}, \\d{2} [A-Z][a-z]{2} \\d{4} \\d{2}:\\d{2}:\\d{2} GMT\r\n"), line);
    }
}