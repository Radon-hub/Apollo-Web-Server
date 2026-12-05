package io.radon.core.connection;

import io.radon.core.timer.Timeouts;

/** Why a connection was closed; available from {@link Connection#closeReason()} in {@code onClose}. */
public enum CloseReason {
    /** The application called {@link Connection#close()}. */
    APPLICATION,
    /** The peer closed its side of the connection. */
    PEER_CLOSED,
    /** A socket error such as a reset or broken pipe. */
    IO_ERROR,
    /** A handler threw an exception. */
    HANDLER_ERROR,
    /** No traffic for longer than {@link Timeouts#idle()}. */
    IDLE_TIMEOUT,
    /** Unsent data made no progress for longer than {@link Timeouts#writeStall()}. */
    WRITE_STALL_TIMEOUT,
    /** The event loop group was shut down. */
    SHUTDOWN
}
