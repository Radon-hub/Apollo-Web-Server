package io.radon.core.connection;

import io.radon.core.BufferPool;
import io.radon.core.ChannelHandler;
import io.radon.core.eventloop.EventLoop;
import io.radon.core.timer.Timeouts;
import io.radon.core.timer.TimerHandle;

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
 *
 * <p>Timeouts ({@link Timeouts}): an idle timer and a write-stall timer. Each uses one wheel timer
 * that re-checks on expiry, so ordinary traffic only updates a timestamp and never touches the wheel.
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
    private final long idleNanos;
    private final long stallNanos;
    private final Runnable idleCheck = this::checkIdle;
    private final Runnable stallCheck = this::checkStall;
    private int pendingBytes;
    private boolean writable = true;
    private SelectionKey key;
    private boolean closed;
    private CloseReason closeReason;
    private boolean closeWhenFlushed;
    private Object userData;
    private long lastActivity; // last time bytes were read or written
    private long lastWriteProgress; // last time the socket accepted any of our pending bytes
    private TimerHandle idleTimer;
    private TimerHandle stallTimer;

    public Connection(SocketChannel channel, EventLoop loop, ChannelHandler handler, Timeouts timeouts) {
        this.channel = channel;
        this.loop = loop;
        this.handler = handler;
        this.pool = loop.pool();
        this.idleNanos = timeouts.idleNanos();
        this.stallNanos = timeouts.writeStallNanos();
        this.lastActivity = loop.now();
    }

    public void attach(SelectionKey key) {
        this.key = key;
    }

    /** Arms the idle timer. Called once, right after registration. */
    public void start() {
        if (idleNanos > 0) {
            idleTimer = loop.scheduleNanos(idleCheck, idleNanos);
        }
    }

    /** Why this connection was closed, or null while it is open. Loop thread only. */
    public CloseReason closeReason() {
        return closeReason;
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

    /** Per-connection state owned by the handler (for example a protocol session). Loop thread only. */
    public Object userData() {
        return userData;
    }

    public void userData(Object userData) {
        this.userData = userData;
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
            close(CloseReason.IO_ERROR);
            return;
        }
        if (!closed && writable && pendingBytes > HIGH_WATERMARK) {
            writable = false;
            updateInterest();
            handler.onWritabilityChanged(this);
        }
    }

    /**
     * Closes the connection once everything already written has been sent. Reading stops at once.
     * Use this for a final response such as an error: {@link #close()} would drop it. The idle and
     * write-stall timeouts still apply, so a peer that never reads cannot keep the connection open.
     */
    public void closeAfterWrite() {
        loop.assertInLoop();
        if (closed) {
            return;
        }
        closeWhenFlushed = true;
        if (pendingWrites.isEmpty()) {
            close(CloseReason.APPLICATION);
        } else {
            updateInterest();
        }
    }

    /** Closes immediately and drops unsent data. Idempotent. Must be called on the owning loop. */
    public void close() {
        close(CloseReason.APPLICATION);
    }

    public void close(CloseReason reason) {
        loop.assertInLoop();
        if (closed) {
            return;
        }
        closed = true;
        closeReason = reason;
        cancelTimers();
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
            close(CloseReason.IO_ERROR); // resets and broken pipes are normal on the internet
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "handler failed, closing connection", e);
            close(CloseReason.HANDLER_ERROR);
        }
    }

    private void read() throws IOException {
        if (closeWhenFlushed) {
            return;
        }
        ByteBuffer buf = loop.sharedReadBuffer();
        buf.clear();
        int n = channel.read(buf);
        if (n < 0) {
            close(CloseReason.PEER_CLOSED);
            return;
        }
        if (n == 0) {
            return;
        }
        lastActivity = loop.now();
        buf.flip();
        handler.onRead(this, buf);
    }

    private void flush() throws IOException {
        ByteBuffer head;
        int written = 0;
        while ((head = pendingWrites.peek()) != null) {
            int before = head.remaining();
            channel.write(head);
            int sent = before - head.remaining();
            pendingBytes -= sent;
            written += sent;
            if (head.hasRemaining()) {
                break; // socket buffer full: wait for the selector to say writable
            }
            pool.release(pendingWrites.poll());
        }
        if (written > 0) {
            lastActivity = loop.now();
            lastWriteProgress = lastActivity;
        }
        if (pendingWrites.isEmpty()) {
            cancelStallTimer();
        } else {
            armStallTimer();
        }
        boolean resumed = !writable && pendingBytes <= LOW_WATERMARK;
        if (resumed) {
            writable = true;
        }
        updateInterest();
        if (resumed) {
            handler.onWritabilityChanged(this);
        }
        if (closeWhenFlushed && !closed && pendingWrites.isEmpty()) {
            close(CloseReason.APPLICATION);
        }
    }

    /** Read interest while writable; write interest while output is pending. */
    private void updateInterest() {
        int ops = (writable && !closeWhenFlushed ? SelectionKey.OP_READ : 0) | (pendingWrites.isEmpty() ? 0 : SelectionKey.OP_WRITE);
        if (key.interestOps() != ops) {
            key.interestOps(ops);
        }
    }

    private void checkIdle() {
        idleTimer = null;
        if (closed) {
            return;
        }
        long idleFor = loop.now() - lastActivity;
        if (idleFor >= idleNanos) {
            close(CloseReason.IDLE_TIMEOUT);
        } else {
            idleTimer = loop.scheduleNanos(idleCheck, idleNanos - idleFor); // traffic moved the deadline
        }
    }

    /** Starts watching for a peer that stopped reading. Only runs while output is pending. */
    private void armStallTimer() {
        if (stallNanos > 0 && stallTimer == null) {
            lastWriteProgress = loop.now();
            stallTimer = loop.scheduleNanos(stallCheck, stallNanos);
        }
    }

    private void cancelStallTimer() {
        if (stallTimer != null) {
            stallTimer.cancel();
            stallTimer = null;
        }
    }

    private void checkStall() {
        stallTimer = null;
        if (closed || pendingWrites.isEmpty()) {
            return;
        }
        long stalledFor = loop.now() - lastWriteProgress;
        if (stalledFor >= stallNanos) {
            close(CloseReason.WRITE_STALL_TIMEOUT);
        } else {
            stallTimer = loop.scheduleNanos(stallCheck, stallNanos - stalledFor); // some bytes moved
        }
    }

    private void cancelTimers() {
        if (idleTimer != null) {
            idleTimer.cancel();
            idleTimer = null;
        }
        cancelStallTimer();
    }
}