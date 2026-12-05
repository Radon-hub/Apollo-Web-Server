package io.radon.core.timer;

import io.radon.core.eventloop.EventLoop;

/**
 * Handle for a timer scheduled on an {@link EventLoop}. Like everything else owned by a loop, it
 * may only be used from that loop's thread.
 */
public final class TimerHandle {

    static final int PENDING = 0;
    static final int EXPIRING = 1; // due; will run unless canceled before its turn in the same tick
    static final int EXPIRED = 2;
    static final int CANCELLED = 3;

    private final TimerWheel wheel;
    final Runnable task;
    final long targetTick;
    int state = PENDING;
    int bucket;
    TimerHandle prev;
    TimerHandle next;

    TimerHandle(TimerWheel wheel, Runnable task, long targetTick) {
        this.wheel = wheel;
        this.task = task;
        this.targetTick = targetTick;
    }

    /** Prevents the task from running. Returns false if it already ran or was already cancelled. */
    public boolean cancel() {
        return wheel.cancel(this);
    }

    public boolean isCancelled() {
        return state == CANCELLED;
    }

    public boolean isExpired() {
        return state == EXPIRED;
    }
}