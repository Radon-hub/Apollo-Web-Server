package io.radon.http.parser;

/**
 * Hard limits enforced while parsing. They are the first line of defense against resource
 * exhaustion, so the defaults are deliberately modest (see docs/05-security.md).
 *
 * @param maxRequestLineBytes longest accepted request line, without the CRLF (else 414)
 * @param maxHeadBytes        longest accepted head: request line plus all headers (else 431)
 * @param maxHeaderCount      most header fields accepted (else 431)
 * @param maxBodyBytes        largest declared body accepted (else 413)
 */
public record HttpLimits(int maxRequestLineBytes, int maxHeadBytes, int maxHeaderCount, long maxBodyBytes) {

    public static final HttpLimits DEFAULT = new HttpLimits(8 * 1024, 16 * 1024, 100, 1024 * 1024);

    public HttpLimits {
        if (maxRequestLineBytes < 1 || maxHeadBytes < 1 || maxHeaderCount < 1 || maxBodyBytes < 0) {
            throw new IllegalArgumentException("limits must be positive");
        }
        if (maxRequestLineBytes > maxHeadBytes) {
            throw new IllegalArgumentException("request line limit must not exceed the head limit");
        }
    }
}
