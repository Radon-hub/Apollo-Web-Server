package io.radon.core.eventloop;

import io.radon.core.Acceptor;
import io.radon.core.BufferPool;
import io.radon.core.ChannelHandler;
import io.radon.core.connection.CloseReason;
import io.radon.core.connection.Connection;
import io.radon.core.timer.Timeouts;
import io.radon.core.timer.TimerHandle;
import io.radon.core.timer.TimerWheel;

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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A single thread that waits for socket readiness and drives every connection it owns.
 *
 * <p>Loops are created and started by an {@link EventLoopGroup}; the {@link Acceptor} hands them
 * new sockets. A connection stays on the loop that adopted it for its whole life. Each loop also
 * owns a timer wheel, advanced from the loop's own pass, so timeouts need no extra thread.
 */
public final class EventLoop implements Executor {

    private static final System.Logger LOG = System.getLogger(EventLoop.class.getName());
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final int READ_BUFFER_SIZE = 64 * 1024;
    private static final int SLAB_SIZE = 16 * 1024;
    private static final int MAX_POOLED_SLABS = 256; // up to 4 MB retained per loop
    private static final long TICK_NANOS = 100_000_000L; // timer precision: 100 ms
    private static final int WHEEL_SIZE = 512; // one rotation covers about 51 s
    private static final long STOP_WAIT_MILLIS = 5_000;

    private final Selector selector;
    private final Thread thread;
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    // One read buffer per loop, not per connection: handlers must consume data during onRead.
    private final ByteBuffer sharedReadBuffer = ByteBuffer.allocateDirect(READ_BUFFER_SIZE);
    private final BufferPool pool = new BufferPool(SLAB_SIZE, MAX_POOLED_SLABS);
    private final TimerWheel timers;
    // Time of the current loop pass, taken once after select() returns. Cheaper than calling
    // System.nanoTime() on every read and write, and consistent within a pass. Loop thread only.
    private long now = System.nanoTime();
    private volatile boolean stopRequested;

    EventLoop() throws IOException {
        this.selector = Selector.open();
        this.thread = new Thread(this::run, "apollo-loop-" + IDS.incrementAndGet());
        this.timers = new TimerWheel(TICK_NANOS, WHEEL_SIZE, System::nanoTime, this::assertInLoop);
    }

    void start() {
        thread.start();
    }

    /** Takes ownership of an accepted socket and registers it on this loop's thread. */
    public void adopt(SocketChannel channel, ChannelHandler handler, Timeouts timeouts) {
        execute(() -> {
            Connection connection = null;
            try {
                channel.configureBlocking(false);
                channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                connection = new Connection(channel, this, handler, timeouts);
                connection.attach(channel.register(selector, SelectionKey.OP_READ, connection));
                connection.start();
                handler.onOpen(connection);
            } catch (IOException e) {
                abandon(connection, channel, CloseReason.IO_ERROR);
            } catch (RuntimeException e) {
                // includes ClosedSelectorException when the loop is already shutting down
                abandon(connection, channel, CloseReason.HANDLER_ERROR);
            }
        });
    }

    private static void abandon(Connection connection, SocketChannel channel, CloseReason reason) {
        if (connection != null) {
            connection.close(reason);
        } else {
            closeQuietly(channel);
        }
    }

    /** Runs a task on the loop thread. Safe to call from any thread. */
    @Override
    public void execute(Runnable task) {
        tasks.add(task);
        if (!inLoop()) {
            selector.wakeup();
        }
    }

    /**
     * Runs {@code task} on this loop once, no earlier than {@code delay} from now and at most one
     * timer tick (100 ms) later. O(1). Loop thread only; use {@link #execute} to get onto the loop first.
     */
    public TimerHandle schedule(Runnable task, long delay, TimeUnit unit) {
        assertInLoop();
        return timers.schedule(task, unit.toNanos(delay));
    }

    public TimerHandle scheduleNanos(Runnable task, long delayNanos) {
        return timers.schedule(task, delayNanos);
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

    /** Start time of the current pass in {@link System#nanoTime()} units. Loop thread only. */
    public long now() {
        return now;
    }

    /** Timers scheduled and not yet fired or canceled. Loop thread only. */
    public int pendingTimers() {
        return timers.pending();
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
                selectUntilNextTick();
                now = System.nanoTime();
                processReadyKeys();
                runTasks();
                timers.advance(now);
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "event loop failed", e);
        } finally {
            closeEverything();
            runTasks(); // late adopt() tasks see a closed selector and close their sockets
        }
    }

    /** Sleeps until I/O arrives, a task is submitted, or the timer wheel needs its next tick. */
    private void selectUntilNextTick() throws IOException {
        if (timers.isEmpty()) {
            selector.select(); // nothing scheduled: block until woken
            return;
        }
        long nanos = timers.nanosUntilNextTick(System.nanoTime());
        long millis = (nanos + 999_999) / 1_000_000;
        selector.select(Math.max(1, millis)); // select(0) would block forever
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
                // the connection closed while we were processing this pass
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
                connection.close(CloseReason.SHUTDOWN);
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