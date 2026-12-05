package io.radon.core.eventloop;

import io.radon.core.Acceptor;
import io.radon.core.ChannelHandler;
import io.radon.core.timer.Timeouts;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A fixed set of event loops plus the acceptors feeding them. This is the entry point of
 * {@code apollo-core}: create a group, start it, and {@link #listen} on one or more addresses.
 */
public final class EventLoopGroup {

    private final List<EventLoop> loops;
    private final List<Acceptor> acceptors = new CopyOnWriteArrayList<>();
    private final AtomicInteger counter = new AtomicInteger();

    /** Creates a group with one loop per available CPU core. */
    public EventLoopGroup() throws IOException {
        this(Runtime.getRuntime().availableProcessors());
    }

    public EventLoopGroup(int size) throws IOException {
        if (size < 1) {
            throw new IllegalArgumentException("size must be at least 1");
        }
        List<EventLoop> created = new ArrayList<>(size);
        try {
            for (int i = 0; i < size; i++) {
                created.add(new EventLoop());
            }
        } catch (IOException | RuntimeException e) {
            created.forEach(EventLoop::closeUnstarted);
            throw e;
        }
        this.loops = List.copyOf(created);
    }

    public int size() {
        return loops.size();
    }

    public void start() {
        loops.forEach(EventLoop::start);
    }

    /** Like {@link #listen(SocketAddress, ChannelHandler, Timeouts)} with {@link Timeouts#DEFAULT}. */
    public InetSocketAddress listen(SocketAddress address, ChannelHandler handler) throws IOException {
        return listen(address, handler, Timeouts.DEFAULT);
    }

    /**
     * Starts accepting connections on {@code address}; each accepted connection is assigned to a
     * loop, governed by {@code timeouts}, and reported to {@code handler}. Returns the bound
     * address (useful with port 0).
     */
    public InetSocketAddress listen(SocketAddress address, ChannelHandler handler, Timeouts timeouts)
            throws IOException {
        Acceptor acceptor = new Acceptor(this, address, handler, timeouts);
        acceptors.add(acceptor);
        acceptor.start();
        return acceptor.localAddress();
    }

    /** Stops accepting, then closes every connection and stops every loop. */
    public void shutdown() {
        acceptors.forEach(Acceptor::close);
        loops.forEach(EventLoop::requestStop); // signal all first so loops stop in parallel
        loops.forEach(EventLoop::awaitTermination);
    }

    /**
     * Buffers currently in use across all loops. Diagnostic for leak tests; it becomes a proper
     * metric when the metrics SPI exists. Blocks until every loop has answered.
     */
    public int outstandingBuffers() {
        int total = 0;
        for (EventLoop loop : loops) {
            total += CompletableFuture.supplyAsync(() -> loop.pool().outstanding(), loop).join();
        }
        return total;
    }

    /** Timers pending across all loops. Diagnostic for tests; becomes a metric later. */
    public int pendingTimers() {
        int total = 0;
        for (EventLoop loop : loops) {
            total += CompletableFuture.supplyAsync(loop::pendingTimers, loop).join();
        }
        return total;
    }

    /** Round-robin assignment. Later strategies (least connections) plug in here. */
    public EventLoop next() {
        return loops.get(Math.floorMod(counter.getAndIncrement(), loops.size()));
    }
}

