package io.radon.http.domain;

import io.radon.http.parser.BodyKind;
import io.radon.http.parser.HttpHandler;

import java.nio.ByteBuffer;

/**
 * Read-only view of a parsed request head. It is a view over the connection's parse buffer, so it
 * is valid only until {@link HttpHandler#handle} returns: copy whatever you need to keep.
 */
public interface HttpRequest {

    String method();

    /** The raw request target exactly as sent: not decoded and not normalized. */
    String target();

    HttpVersion version();

    int headerCount();

    String headerName(int index);

    String headerValue(int index);

    /** Index of the first header with this name (case-insensitive), or -1. */
    int indexOfHeader(String name);

    /** Value of the first header with this name (case-insensitive), or null. */
    String header(String name);

    BodyKind bodyKind();

    /** The declared body length for {@link BodyKind#CONTENT_LENGTH}; 0 for no body; -1 for chunked. */
    long contentLength();

    /**
     * The complete, already decoded request body (chunking removed), or an empty buffer if there is none.
     * Each call returns a fresh read-only view positioned at the start. Like the rest of the request it
     * is valid only until the handler returns.
     */
    ByteBuffer body();

    /**
     * A copy of the body as a byte array.
     */
    default byte[] bodyBytes() {
        ByteBuffer body = body();
        byte[] bytes = new byte[body.remaining()];
        body.get(bytes);
        return bytes;
    }
}
