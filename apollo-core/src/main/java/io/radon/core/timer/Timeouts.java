package io.radon.core.timer;

import io.radon.core.eventloop.EventLoop;

import java.time.Duration;
import java.util.Objects;

/**
 * Per-connection timeouts applied by the network core. {@link Duration#ZERO} disables a timeout.
 * Protocol-level timeouts (header read, body read, TLS handshake) are added by the layers above,
 * using {@link EventLoop#schedule}.
 *
 * @param idle        close a connection with no bytes read or written for this long
 * @param writeStall  close a connection that has unsent data but has not accepted a single byte
 *                    for this long (a peer that stopped reading)
 */
public record Timeouts(Duration idle, Duration writeStall) {

    public static final Timeouts DEFAULT = new Timeouts(Duration.ofSeconds(60), Duration.ofSeconds(30));
    public static final Timeouts NONE = new Timeouts(Duration.ZERO, Duration.ZERO);

    public Timeouts {
        Objects.requireNonNull(idle, "idle");
        Objects.requireNonNull(writeStall, "writeStall");
        if (idle.isNegative() || writeStall.isNegative()) {
            throw new IllegalArgumentException("timeouts must not be negative");
        }
    }

    public long idleNanos() {
        return idle.toNanos();
    }

    public long writeStallNanos() {
        return writeStall.toNanos();
    }
}