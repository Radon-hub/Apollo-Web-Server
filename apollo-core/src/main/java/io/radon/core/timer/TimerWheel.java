package io.radon.core.timer;

import java.util.ArrayList;
import java.util.function.LongSupplier;

/**
 * Hashed timing wheel: O(1) schedule and cancel, which matters with 100k connections that each
 * own a timeout. Time is cut into ticks; a timer goes into the bucket {@code targetTick % size}
 * of a circular array and is checked only when the wheel reaches that bucket. Timers further away
 * than one rotation share buckets with nearer ones and are skipped until their own tick.
 *
 * <p>Precision: a timer never fires early and fires at most one tick late. Not thread-safe: it is
 * driven by exactly one event loop.
 */
public final class TimerWheel {

    private static final System.Logger LOG = System.getLogger(TimerWheel.class.getName());
    private static final long MAX_DELAY_NANOS = Long.MAX_VALUE / 4;

    private final long tickNanos;
    private final int mask;
    private final TimerHandle[] buckets;
    private final LongSupplier clock;
    private final Runnable ownerCheck;
    private final long start;
    private final ArrayList<TimerHandle> expiring = new ArrayList<>();
    private long tick; // ticks fully processed so far
    private int pending;

    public TimerWheel(long tickNanos, int wheelSize, LongSupplier clock, Runnable ownerCheck) {
        if (tickNanos < 1 || wheelSize < 1 || Integer.bitCount(wheelSize) != 1) {
            throw new IllegalArgumentException("tick must be positive and wheel size a power of two");
        }
        this.tickNanos = tickNanos;
        this.mask = wheelSize - 1;
        this.buckets = new TimerHandle[wheelSize];
        this.clock = clock;
        this.ownerCheck = ownerCheck;
        this.start = clock.getAsLong();
    }

    /** Runs {@code task} once, no earlier than {@code delayNanos} from now. */
    public TimerHandle schedule(Runnable task, long delayNanos) {
        ownerCheck.run();
        long now = clock.getAsLong();
        fastForwardIfEmpty(now);
        long delay = Math.min(Math.max(delayNanos, 0), MAX_DELAY_NANOS);
        long target = Math.floorDiv(now - start + delay + tickNanos - 1, tickNanos); // round up: never early
        if (target <= tick) {
            target = tick + 1; // already due: fire on the next tick
        }
        TimerHandle handle = new TimerHandle(this, task, target);
        insert(handle);
        pending++;
        return handle;
    }

    public boolean cancel(TimerHandle handle) {
        ownerCheck.run();
        if (handle.state == TimerHandle.PENDING) {
            unlink(handle);
            pending--;
            handle.state = TimerHandle.CANCELLED;
            return true;
        }
        if (handle.state == TimerHandle.EXPIRING) {
            handle.state = TimerHandle.CANCELLED; // skipped when its turn comes
            return true;
        }
        return false;
    }

    /** Runs every timer whose tick has been reached at {@code now}. */
    public void advance(long now) {
        while (true) {
            if (pending == 0) {
                fastForwardIfEmpty(now);
                return;
            }
            if (start + (tick + 1) * tickNanos > now) {
                return;
            }
            tick++;
            collectExpired();
            runExpired();
        }
    }

    /** Nanoseconds until the next tick boundary: how long the loop may sleep. */
    public long nanosUntilNextTick(long now) {
        return Math.max(0, start + (tick + 1) * tickNanos - now);
    }

    public boolean isEmpty() {
        return pending == 0;
    }

    public int pending() {
        return pending;
    }

    /** With nothing scheduled, skip the empty ticks of a long idle period instead of walking them. */
    private void fastForwardIfEmpty(long now) {
        if (pending == 0) {
            tick = Math.max(tick, Math.floorDiv(now - start, tickNanos));
        }
    }

    private void collectExpired() {
        TimerHandle node = buckets[(int) (tick & mask)];
        while (node != null) {
            TimerHandle following = node.next;
            if (node.targetTick <= tick) {
                unlink(node);
                pending--;
                node.state = TimerHandle.EXPIRING;
                expiring.add(node);
            }
            node = following;
        }
    }

    /** Tasks run after collection, so they may freely schedule or cancel other timers. */
    private void runExpired() {
        for (int i = 0; i < expiring.size(); i++) {
            TimerHandle handle = expiring.get(i);
            if (handle.state != TimerHandle.EXPIRING) {
                continue; // cancelled by an earlier task of this tick
            }
            handle.state = TimerHandle.EXPIRED;
            try {
                handle.task.run();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "timer task failed", e);
            }
        }
        expiring.clear();
    }

    private void insert(TimerHandle handle) {
        int index = (int) (handle.targetTick & mask);
        handle.bucket = index;
        handle.prev = null;
        handle.next = buckets[index];
        if (handle.next != null) {
            handle.next.prev = handle;
        }
        buckets[index] = handle;
    }

    private void unlink(TimerHandle handle) {
        if (handle.prev != null) {
            handle.prev.next = handle.next;
        } else {
            buckets[handle.bucket] = handle.next;
        }
        if (handle.next != null) {
            handle.next.prev = handle.prev;
        }
        handle.prev = null;
        handle.next = null;
    }
}