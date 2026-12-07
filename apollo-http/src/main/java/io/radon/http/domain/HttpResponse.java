package io.radon.http.domain;

import com.sun.net.httpserver.HttpHandler;
import io.radon.http.parser.HttpChars;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * The response a handler fills in. One instance is reused for every request on a connection, so do
 * not keep a reference after {@link HttpHandler#handle} returns.
 *
 * <p>Apollo manages the framing headers ({@code Content-Length}, {@code Connection}, {@code Date},
 * {@code Transfer-Encoding}, {@code Keep-Alive}, {@code Upgrade}); handlers cannot set them, which rules
 * out an inconsistent or smuggled response. Header names and values are validated on output: a value
 * containing CR, LF, NUL or any non-ASCII character is rejected, which prevents response splitting.
 */
public final class HttpResponse {

    private static final int MAX_HEADER_BYTES = 8 * 1024;
    private static final byte[] EMPTY = new byte[0];

    private int status = 200;
    private String contentType;
    private String[] headers = new String[16]; // name, value, name, value, ...
    private int headerSlots;
    private int headerBytes;
    private byte[] body = EMPTY;

    public HttpResponse() {} // created by Apollo, one per connection

    /** Sets the status code. Final responses only: 200 to 599. */
    public HttpResponse status(int code) {
        if (code < 200 || code > 599) {
            throw new IllegalArgumentException("status must be 200..599: " + code);
        }
        this.status = code;
        return this;
    }

    public int status() {
        return status;
    }

    /** Sets (or replaces) the Content-Type header. */
    public HttpResponse contentType(String value) {
        requireSafeValue("Content-Type", value);
        this.contentType = value;
        return this;
    }

    /** Appends a header. Call it twice with the same name to send the header twice. */
    public HttpResponse header(String name, String value) {
        Objects.requireNonNull(name, "name");
        if (!HttpChars.isToken(name)) {
            throw new IllegalArgumentException("invalid header name");
        }
        if (isManaged(name)) {
            throw new IllegalArgumentException("header is managed by Apollo: " + name);
        }
        requireSafeValue(name, value);
        int added = name.length() + value.length() + 4; // ": " and CRLF
        if (headerBytes + added > MAX_HEADER_BYTES) {
            throw new IllegalStateException("response headers exceed " + MAX_HEADER_BYTES + " bytes");
        }
        if (headerSlots + 2 > headers.length) {
            headers = Arrays.copyOf(headers, headers.length * 2);
        }
        headers[headerSlots++] = name;
        headers[headerSlots++] = value;
        headerBytes += added;
        return this;
    }

    public HttpResponse body(byte[] bytes) {
        this.body = Objects.requireNonNull(bytes, "bytes");
        return this;
    }

    /** Sets a UTF-8 plain text body and its Content-Type. */
    public HttpResponse text(String text) {
        contentType("text/plain; charset=utf-8");
        this.body = text.getBytes(StandardCharsets.UTF_8);
        return this;
    }

    /** Back to 200, no headers, no body. Called by Apollo before each request. */
    public void reset() {
        status = 200;
        contentType = null;
        Arrays.fill(headers, 0, headerSlots, null); // drop references so they can be collected
        headerSlots = 0;
        headerBytes = 0;
        body = EMPTY;
    }

    public String contentType() {
        return contentType;
    }

    public int headerCount() {
        return headerSlots / 2;
    }

    public String headerName(int index) {
        return headers[index * 2];
    }

    public String headerValue(int index) {
        return headers[index * 2 + 1];
    }

    public byte[] bodyBytes() {
        return body;
    }

    private static void requireSafeValue(String name, String value) {
        Objects.requireNonNull(value, "value");
        if (!HttpChars.isSafeHeaderValue(value)) {
            throw new IllegalArgumentException("header value for " + name + " contains forbidden characters");
        }
    }

    private static boolean isManaged(String name) {
        return switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case "content-length", "transfer-encoding", "connection", "date", "keep-alive", "upgrade" -> true;
            case "content-type" -> throw new IllegalArgumentException("use contentType() for Content-Type");
            default -> false;
        };
    }
}
