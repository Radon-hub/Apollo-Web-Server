package io.radon.core;

import io.radon.core.eventloop.EventLoop;
import io.radon.core.eventloop.EventLoopGroup;
import io.radon.core.timer.Timeouts;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

/**
 * Owns one listening socket. A dedicated thread blocks in {@code accept()} and hands every new
 * socket to the next event loop in the group. It never reads or writes connection data.
 */
public final class Acceptor implements Runnable {

    private static final System.Logger LOG = System.getLogger(Acceptor.class.getName());
    private static final int BACKLOG = 1024;
    private static final long ACCEPT_ERROR_PAUSE_MILLIS = 50;
    private static final long LOG_INTERVAL_NANOS = 1_000_000_000L;

    private final EventLoopGroup group;
    private final ChannelHandler handler;
    private final Timeouts timeouts;
    private final ServerSocketChannel server;
    private final Thread thread;
    private long lastErrorLogNanos = System.nanoTime() - LOG_INTERVAL_NANOS;

    public Acceptor(EventLoopGroup group, SocketAddress address, ChannelHandler handler, Timeouts timeouts)
            throws IOException {
        this.group = group;
        this.handler = handler;
        this.timeouts = timeouts;
        this.server = ServerSocketChannel.open();
        try {
            server.bind(address, BACKLOG);
        } catch (IOException | RuntimeException e) {
            EventLoop.closeQuietly(server);
            throw e;
        }
        InetSocketAddress bound = localAddress();
        this.thread = new Thread(this, "apollo-acceptor-" + bound.getPort());
        // Also warms up the logging path: log formatting may need to open files on first use,
        // which would fail later when descriptors run out, exactly when the warning matters.
        LOG.log(System.Logger.Level.INFO, "Apollo listening on {0}", bound);
    }

    public void start() {
        thread.start();
    }

    public InetSocketAddress localAddress() throws IOException {
        return (InetSocketAddress) server.getLocalAddress();
    }

    /** Stops accepting. Established connections are not touched. Idempotent. */
    public void close() {
        EventLoop.closeQuietly(server);
        if (Thread.currentThread() != thread) {
            try {
                thread.join(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void run() {
        while (server.isOpen()) {
            try {
                SocketChannel channel = server.accept();
                group.next().adopt(channel, handler, timeouts);
            } catch (ClosedChannelException e) {
                return; // close() was called
            } catch (IOException e) {
                // typically "too many open files": back off instead of spinning
                logAcceptFailure(e);
                pause();
            }
        }
    }

    /**
     * Logging can itself fail when descriptors are exhausted (the logger may need to open files),
     * and an Error escaping from here would silently kill the acceptor thread. So: never let a
     * logging failure out, and log at most once per second to avoid flooding.
     */
    private void logAcceptFailure(IOException cause) {
        long now = System.nanoTime();
        if (now - lastErrorLogNanos < LOG_INTERVAL_NANOS) {
            return;
        }
        lastErrorLogNanos = now;
        try {
            LOG.log(System.Logger.Level.WARNING, "accept failed", cause);
        } catch (Error | RuntimeException loggingFailed) {
            // keep accepting; there is nothing more we can do about the log line
        }
    }

    private static void pause() {
        try {
            Thread.sleep(ACCEPT_ERROR_PAUSE_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
