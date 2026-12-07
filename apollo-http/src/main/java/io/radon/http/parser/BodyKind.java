package io.radon.http.parser;

/** How the bytes after the request head are framed. */
public enum BodyKind {
    /** No body follows the head. */
    NONE,
    /** Exactly {@link HttpRequestParser#contentLength()} bytes follow. */
    CONTENT_LENGTH,
    /** A chunked body follows. */
    CHUNKED
}
