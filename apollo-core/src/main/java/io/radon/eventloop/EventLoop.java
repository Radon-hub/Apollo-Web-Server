package io.radon.eventloop;

import io.radon.Acceptor;
import io.radon.BufferPool;
import io.radon.ChannelHandler;
import io.radon.connection.Connection;

import java.io.IOException;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.Channel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A single thread that waits for socket readiness and drives every connection it owns.
 *
 * <p>Loops are created and started by an {@link EventLoopGroup}; the {@link Acceptor} hands them
 * new sockets. A connection stays on the loop that adopted it for its whole life.
 */
public final class EventLoop implements Executor {

    private static final System.Logger LOG = System.getLogger(EventLoop.class.getName());
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final int READ_BUFFER_SIZE = 64 * 1024;
    private static final int SLAB_SIZE = 16 * 1024;
    private static final int MAX_POOLED_SLABS = 256; // up to 4 MB retained per loop
    private static final long STOP_WAIT_MILLIS = 5_000;

    private final Selector selector;
    private final Thread thread;
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    // One read buffer per loop, not per connection: handlers must consume data during onRead.
    private final ByteBuffer sharedReadBuffer = ByteBuffer.allocateDirect(READ_BUFFER_SIZE);
    private final BufferPool pool = new BufferPool(SLAB_SIZE, MAX_POOLED_SLABS);
    private volatile boolean stopRequested;

    EventLoop() throws IOException {
        this.selector = Selector.open();
        this.thread = new Thread(this::run, "apollo-loop-" + IDS.incrementAndGet());
    }

    void start() {
        thread.start();
    }

    /** Takes ownership of an accepted socket and registers it on this loop's thread. */
    public void adopt(SocketChannel channel, ChannelHandler handler) {
        execute(() -> {
            Connection connection = null;
            try {
                channel.configureBlocking(false);
                channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                connection = new Connection(channel, this, handler);
                connection.attach(channel.register(selector, SelectionKey.OP_READ, connection));
                handler.onOpen(connection);
            } catch (IOException | RuntimeException e) {
                // includes ClosedSelectorException when the loop is already shutting down
                if (connection != null) {
                    connection.close();
                } else {
                    closeQuietly(channel);
                }
            }
        });
    }

    /** Runs a task on the loop thread. Safe to call from any thread. */
    @Override
    public void execute(Runnable task) {
        tasks.add(task);
        if (!inLoop()) {
            selector.wakeup();
        }
    }

    public boolean inLoop() {
        return Thread.currentThread() == thread;
    }

    public void assertInLoop() {
        if (!inLoop()) {
            throw new IllegalStateException("must be called on " + thread.getName() + ", use execute()");
        }
    }

    public ByteBuffer sharedReadBuffer() {
        return sharedReadBuffer;
    }

    /** The loop's buffer pool. Only use it from the loop thread. */
    public BufferPool pool() {
        return pool;
    }

    void requestStop() {
        execute(() -> stopRequested = true);
    }

    void awaitTermination() {
        if (inLoop()) {
            return;
        }
        try {
            thread.join(STOP_WAIT_MILLIS);
            if (thread.isAlive()) {
                LOG.log(System.Logger.Level.WARNING, "{0} did not stop in time", thread.getName());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Releases resources of a loop that was created but never started. */
    void closeUnstarted() {
        try {
            selector.close();
        } catch (IOException ignored) {
            // nothing useful to do
        }
    }

    private void run() {
        try {
            while (!stopRequested) {
                selector.select();
                processReadyKeys();
                runTasks();
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "event loop failed", e);
        } finally {
            closeEverything();
            runTasks(); // late adopt() tasks see a closed selector and close their sockets
        }
    }

    private void processReadyKeys() {
        Set<SelectionKey> selected = selector.selectedKeys();
        for (Iterator<SelectionKey> it = selected.iterator(); it.hasNext(); ) {
            SelectionKey key = it.next();
            it.remove();
            try {
                if (key.attachment() instanceof Connection connection) {
                    connection.handleReady();
                }
            } catch (CancelledKeyException ignored) {
                // connection closed while we were processing this pass
            }
        }
    }

    private void runTasks() {
        Runnable task;
        while ((task = tasks.poll()) != null) {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "task failed", e);
            }
        }
    }

    private void closeEverything() {
        for (SelectionKey key : new ArrayList<>(selector.keys())) {
            if (key.attachment() instanceof Connection connection) {
                connection.close();
            }
        }
        try {
            selector.close();
        } catch (IOException ignored) {
            // shutting down anyway
        }
    }

    public static void closeQuietly(Channel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // nothing useful to do
        }
    }
}