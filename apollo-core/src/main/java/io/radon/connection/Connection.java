package io.radon.connection;

import io.radon.BufferPool;
import io.radon.ChannelHandler;
import io.radon.eventloop.EventLoop;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;

/**
 * One accepted socket. A connection belongs to exactly one {@link EventLoop} for its whole life,
 * and only that loop's thread may touch it. Other threads must go through {@link EventLoop#execute}.
 *
 * <p>Backpressure: when unsent bytes exceed {@link #HIGH_WATERMARK} the connection becomes
 * unwritable and reading from the peer is paused; both resume once the backlog drops to
 * {@link #LOW_WATERMARK} or below.
 */
public final class Connection {

    static final int HIGH_WATERMARK = 64 * 1024;
    static final int LOW_WATERMARK = 32 * 1024;

    private static final System.Logger LOG = System.getLogger(Connection.class.getName());

    private final SocketChannel channel;
    private final EventLoop loop;
    private final ChannelHandler handler;
    private final BufferPool pool;
    private final ArrayDeque<ByteBuffer> pendingWrites = new ArrayDeque<>();
    private int pendingBytes;
    private boolean writable = true;
    private SelectionKey key;
    private boolean closed;

    public Connection(SocketChannel channel, EventLoop loop, ChannelHandler handler) {
        this.channel = channel;
        this.loop = loop;
        this.handler = handler;
        this.pool = loop.pool();
    }

    public void attach(SelectionKey key) {
        this.key = key;
    }

    public EventLoop loop() {
        return loop;
    }

    public SocketAddress remoteAddress() {
        try {
            return channel.getRemoteAddress();
        } catch (IOException e) {
            return null;
        }
    }

    /** False while unsent data is above the high watermark. Loop thread only. */
    public boolean isWritable() {
        return writable;
    }

    /** Bytes queued but not yet accepted by the socket. Loop thread only. */
    public int pendingWriteBytes() {
        return pendingBytes;
    }

    /**
     * Queues bytes for sending and tries to flush immediately. Must be called on the owning loop.
     *
     * <p>The bytes are copied into pooled direct slabs, so the caller may reuse {@code src} right
     * away. Slabs go back to the pool once fully sent or when the connection closes.
     *
     * <p>Writing while {@link #isWritable()} is false is allowed but defeats backpressure: the
     * bytes are queued without limit.
     */
    public void write(ByteBuffer src) {
        loop.assertInLoop();
        if (closed) {
            return;
        }
        while (src.hasRemaining()) {
            ByteBuffer slab = pool.acquire();
            int chunk = Math.min(slab.remaining(), src.remaining());
            int originalLimit = src.limit();
            src.limit(src.position() + chunk);
            slab.put(src);
            src.limit(originalLimit);
            slab.flip();
            pendingBytes += chunk;
            pendingWrites.add(slab);
        }
        try {
            flush();
        } catch (IOException e) {
            close();
            return;
        }
        if (!closed && writable && pendingBytes > HIGH_WATERMARK) {
            writable = false;
            updateInterest();
            handler.onWritabilityChanged(this);
        }
    }

    /** Closes immediately and drops unsent data. Idempotent. Must be called on the owning loop. */
    public void close() {
        loop.assertInLoop();
        if (closed) {
            return;
        }
        closed = true;
        if (key != null) {
            key.cancel();
        }
        try {
            channel.close();
        } catch (IOException ignored) {
            // nothing useful to do
        }
        for (ByteBuffer slab : pendingWrites) {
            pool.release(slab);
        }
        pendingWrites.clear();
        pendingBytes = 0;
        try {
            handler.onClose(this);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "onClose handler failed", e);
        }
    }

    /** Called by the loop when the selector reports this connection ready. */
    public void handleReady() {
        try {
            if (key.isReadable()) {
                read();
            }
            if (!closed && key.isWritable()) {
                flush();
            }
        } catch (IOException e) {
            close(); // resets and broken pipes are normal on the internet
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "handler failed, closing connection", e);
            close();
        }
    }

    private void read() throws IOException {
        ByteBuffer buf = loop.sharedReadBuffer();
        buf.clear();
        int n = channel.read(buf);
        if (n < 0) {
            close();
            return;
        }
        if (n == 0) {
            return;
        }
        buf.flip();
        handler.onRead(this, buf);
    }

    private void flush() throws IOException {
        ByteBuffer head;
        while ((head = pendingWrites.peek()) != null) {
            int before = head.remaining();
            channel.write(head);
            pendingBytes -= before - head.remaining();
            if (head.hasRemaining()) {
                break; // socket buffer full: wait for the selector to say writable
            }
            pool.release(pendingWrites.poll());
        }
        boolean resumed = !writable && pendingBytes <= LOW_WATERMARK;
        if (resumed) {
            writable = true;
        }
        updateInterest();
        if (resumed) {
            handler.onWritabilityChanged(this);
        }
    }

    /** Read interest while writable; write interest while output is pending. */
    private void updateInterest() {
        int ops = (writable ? SelectionKey.OP_READ : 0) | (pendingWrites.isEmpty() ? 0 : SelectionKey.OP_WRITE);
        if (key.interestOps() != ops) {
            key.interestOps(ops);
        }
    }
}