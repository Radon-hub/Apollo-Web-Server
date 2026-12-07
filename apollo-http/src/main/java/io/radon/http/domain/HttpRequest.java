package io.radon.http.domain;

import io.radon.http.parser.BodyKind;
import io.radon.http.parser.HttpHandler;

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
}
