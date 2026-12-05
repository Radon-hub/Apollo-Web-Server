package io.radon.http;

public enum BodyKind {

    /**
     * No request body.
     */
    NONE,

    /**
     * Body length is determined by Content-Length.
     */
    CONTENT_LENGTH,

    /**
     * Body length is determined by HTTP chunked transfer encoding.
     */
    CHUNKED
}
