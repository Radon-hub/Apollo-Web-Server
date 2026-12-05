package io.radon.core;

import io.radon.core.connection.Connection;
import io.radon.core.eventloop.EventLoop;

import java.nio.ByteBuffer;

/**
 * Receives events for connections accepted by an {@link EventLoop}.
 *
 * <p>All methods are called on the connection's owning event loop thread and must never block.
 */
public interface ChannelHandler {

    /** Called after a connection is accepted and registered for reading. */
    default void onOpen(Connection connection) {}

    /**
     * Called when bytes arrive. {@code data} is only valid during this call: the loop reuses the
     * underlying buffer afterwards, so copy anything you need to keep.
     */
    void onRead(Connection connection, ByteBuffer data);

    /**
     * Called when {@link Connection#isWritable()} flips. While a connection is unwritable its
     * unsent data is above the high watermark: stop producing output until it becomes writable
     * again. Reads from the peer are paused automatically for the same period.
     */
    default void onWritabilityChanged(Connection connection) {}

    /** Called exactly once when the connection is closed, for any reason. */
    default void onClose(Connection connection) {}
}