package io.radon.http.parser;

import io.radon.http.domain.HttpResponse;
import io.radon.http.domain.HttpStatus;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Writes a response head (status line and headers) into a buffer. Allocates nothing. */
public final class ResponseEncoder {

    private static final byte[] CONTENT_TYPE = "Content-Type: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONTENT_LENGTH = "Content-Length: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONNECTION_CLOSE = "Connection: close\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONNECTION_KEEP_ALIVE = "Connection: keep-alive\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SEPARATOR = {':', ' '};
    private static final byte[] CRLF = {'\r', '\n'};

    /** 204 and 304 never carry a body, and 204 must not carry Content-Length either. */
    static boolean hasBody(int status) {
        return status != 204 && status != 304;
    }

    /**
     * Encodes the head. Content-Length is always computed from the body so it cannot disagree with
     * what is sent; for HEAD requests the caller simply omits the body bytes.
     */
    public static void encodeHead(ByteBuffer out, HttpResponse response, boolean keepAlive, boolean http10) {
        out.put(HttpStatus.statusLine(response.status()));
        out.put(HttpDate.headerLine());
        if (response.contentType() != null) {
            out.put(CONTENT_TYPE);
            putAscii(out, response.contentType());
            out.put(CRLF);
        }
        for (int i = 0; i < response.headerCount(); i++) {
            putAscii(out, response.headerName(i));
            out.put(SEPARATOR);
            putAscii(out, response.headerValue(i));
            out.put(CRLF);
        }
        if (hasBody(response.status())) {
            out.put(CONTENT_LENGTH);
            putDecimal(out, response.bodyBytes().length);
            out.put(CRLF);
        }
        if (!keepAlive) {
            out.put(CONNECTION_CLOSE);
        } else if (http10) {
            out.put(CONNECTION_KEEP_ALIVE); // HTTP/1.0 clients need it spelled out
        }
        out.put(CRLF);
    }

    private static void putAscii(ByteBuffer out, String text) {
        for (int i = 0; i < text.length(); i++) {
            out.put((byte) text.charAt(i)); // validated as printable ASCII when the header was set
        }
    }

    private static void putDecimal(ByteBuffer out, long value) {
        if (value == 0) {
            out.put((byte) '0');
            return;
        }
        long divisor = 1;
        while (value / divisor >= 10) {
            divisor *= 10;
        }
        while (divisor > 0) {
            out.put((byte) ('0' + (value / divisor) % 10));
            divisor /= 10;
        }
    }

    private ResponseEncoder() {}
}
