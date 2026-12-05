package io.radon.core;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * Per-loop pool of fixed-size direct buffers ("slabs").
 *
 * <p>Not thread-safe by design: only the owning event loop may call it, which is what makes it
 * lock-free. Ownership rule: whoever acquires a slab releases it exactly once, on the same loop.
 */
public final class BufferPool {

    private final int slabSize;
    private final int maxPooled;
    private final ArrayDeque<ByteBuffer> free = new ArrayDeque<>();
    private int outstanding;
    private long allocated;

    public BufferPool(int slabSize, int maxPooled) {
        if (slabSize < 1 || maxPooled < 0) {
            throw new IllegalArgumentException("invalid pool size");
        }
        this.slabSize = slabSize;
        this.maxPooled = maxPooled;
    }

    /** Returns a cleared slab, reusing a pooled one when available. */
    public ByteBuffer acquire() {
        ByteBuffer slab = free.pollFirst(); // LIFO: the most recently used slab is the warmest in cache
        if (slab == null) {
            slab = ByteBuffer.allocateDirect(slabSize);
            allocated++;
        }
        outstanding++;
        return slab;
    }

    /** Gives a slab back. Slabs beyond {@code maxPooled} are dropped for the GC to reclaim. */
    public void release(ByteBuffer slab) {
        if (outstanding == 0) {
            throw new IllegalStateException("release without matching acquire");
        }
        if (!slab.isDirect() || slab.capacity() != slabSize) {
            throw new IllegalArgumentException("not a slab from this pool");
        }
        outstanding--;
        if (free.size() < maxPooled) {
            slab.clear();
            free.addFirst(slab);
        }
    }

    /** Slabs acquired and not yet released. Must return to zero when the loop is idle. */
    public int outstanding() {
        return outstanding;
    }

    public int pooled() {
        return free.size();
    }

    /** Total slabs ever allocated from the JVM: the pool "misses". Flat in steady state. */
    public long allocated() {
        return allocated;
    }
}