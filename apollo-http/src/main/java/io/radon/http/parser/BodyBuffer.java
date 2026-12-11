package io.radon.http.parser;

import java.nio.ByteBuffer;

/**
 * Accumulates a request body that arrives in pieces. It grows only as bytes actually arrive, never
 * to the size the client merely declared: a client announcing a 1 MB body and then sending nothing
 * must not cost the server 1 MB.
 */
public final class BodyBuffer {

    private static final byte[] EMPTY = new byte[0];
    private static final int MIN_GROWTH = 1024;
    private static final int RETAIN_MAX = 8 * 1024; // bigger arrays are dropped after the request
    private static final int MAX_ARRAY = Integer.MAX_VALUE - 8;

    private final int limit;
    private byte[] data = EMPTY;
    private int length;

    public BodyBuffer(long limit) {
        this.limit = (int) Math.min(limit, MAX_ARRAY);
    }

    /**
     * Copies the next {@code count} bytes of {@code source}. Returns false, copying nothing, if that would exceed the limit.
     */
    public boolean append(ByteBuffer source, int count) {
        if (count > limit - length) {
            return false;
        }
        ensureCapacity(length + count);
        source.get(data, length, count);
        length += count;
        return true;
    }

    /**
     * A read-only view of everything accumulated so far.
     */
    public ByteBuffer view() {
        return ByteBuffer.wrap(data, 0, length).asReadOnlyBuffer();
    }

    public int length() {
        return length;
    }

    public int capacity() {
        return data.length;
    }

    /**
     * Empties the buffer for the next request; a large array is released instead of being kept per connection.
     */
    public void clear() {
        length = 0;
        if (data.length > RETAIN_MAX) {
            data = EMPTY;
        }
    }

    private void ensureCapacity(int needed) {
        if (data.length >= needed) {
            return;
        }
        long doubled = Math.max(MIN_GROWTH, (long) data.length * 2);
        int capacity = (int) Math.min(limit, Math.max(needed, doubled));
        byte[] grown = new byte[capacity];
        System.arraycopy(data, 0, grown, 0, length);
        data = grown;
    }
}
