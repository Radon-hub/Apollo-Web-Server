package io.radon.http;

public final class HttpLimits {

    public static final HttpLimits DEFAULT = new HttpLimits(
            16 * 1024,       // Maximum request head: 16 KB
            8 * 1024,        // Maximum request line: 8 KB
            100,             // Maximum header fields
            1024 * 1024      // Maximum body: 1 MB
    );

    private final int maxHeadBytes;
    private final int maxRequestLineBytes;
    private final int maxHeaderCount;
    private final long maxBodyBytes;

    public HttpLimits(
            int maxHeadBytes,
            int maxRequestLineBytes,
            int maxHeaderCount,
            long maxBodyBytes
    ) {
        if (maxHeadBytes <= 0 ||
                maxRequestLineBytes <= 0 ||
                maxHeaderCount <= 0 ||
                maxBodyBytes < 0) {
            throw new IllegalArgumentException("Invalid HTTP limits");
        }

        this.maxHeadBytes = maxHeadBytes;
        this.maxRequestLineBytes = maxRequestLineBytes;
        this.maxHeaderCount = maxHeaderCount;
        this.maxBodyBytes = maxBodyBytes;
    }

    public int maxHeadBytes() {
        return maxHeadBytes;
    }

    public int maxRequestLineBytes() {
        return maxRequestLineBytes;
    }

    public int maxHeaderCount() {
        return maxHeaderCount;
    }

    public long maxBodyBytes() {
        return maxBodyBytes;
    }
}
