import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import io.radon.core.timer.TimerHandle;
import io.radon.core.timer.TimerWheel;
import org.junit.jupiter.api.Test;

/** Deterministic: time is a fake clock that only moves when the test says so. */
class TimerWheelTest {

    private static final long TICK = 100_000_000L; // 100 ms
    private static final long MS = 1_000_000L;

    private final AtomicLong clock = new AtomicLong(5_000_000_000L); // arbitrary origin
    private final long origin = clock.get();
    private final TimerWheel wheel = new TimerWheel(TICK, 8, clock::get, () -> {});

    /** Moves the fake clock to {@code origin + millis} and lets the wheel catch up. */
    private void advanceToMillis(long millis) {
        clock.set(origin + millis * MS);
        wheel.advance(clock.get());
    }

    @Test
    void firesAtTheFirstTickAtOrAfterTheDeadlineNeverBefore() {
        AtomicInteger fired = new AtomicInteger();
        wheel.schedule(fired::incrementAndGet, 250 * MS);

        advanceToMillis(299);
        assertEquals(0, fired.get());
        advanceToMillis(300);
        assertEquals(1, fired.get());
    }

    @Test
    void cancelPreventsTheTaskAndFreesTheSlot() {
        AtomicInteger fired = new AtomicInteger();
        TimerHandle handle = wheel.schedule(fired::incrementAndGet, 250 * MS);

        assertTrue(handle.cancel());
        assertFalse(handle.cancel(), "second cancel must report false");
        assertEquals(0, wheel.pending());
        advanceToMillis(1_000);
        assertEquals(0, fired.get());
    }

    @Test
    void cancelAfterFiringReportsFalse() {
        TimerHandle handle = wheel.schedule(() -> {}, 100 * MS);
        advanceToMillis(100);
        assertTrue(handle.isExpired());
        assertFalse(handle.cancel());
    }

    @Test
    void delayLongerThanOneRotationWaitsForItsOwnTick() {
        // 8 slots x 100 ms = 800 ms per rotation; this timer shares its slot with earlier rotations
        AtomicInteger fired = new AtomicInteger();
        wheel.schedule(fired::incrementAndGet, 2_000 * MS);

        for (long t = 100; t < 2_000; t += 100) {
            advanceToMillis(t);
            assertEquals(0, fired.get(), "fired early at " + t + " ms");
        }
        advanceToMillis(2_000);
        assertEquals(1, fired.get());
    }

    @Test
    void manyTimersFireWithinOneTickOfTheirDeadline() {
        Random random = new Random(42);
        int count = 2_000;
        long[] deadline = new long[count];
        long[] firedAt = new long[count];
        for (int i = 0; i < count; i++) {
            int index = i;
            long delay = (1 + random.nextInt(5_000)) * MS;
            deadline[i] = clock.get() + delay;
            wheel.schedule(() -> firedAt[index] = clock.get(), delay);
        }

        long step = 7; // deliberately not aligned with the 100 ms tick
        for (long t = step; t <= 6_000; t += step) {
            advanceToMillis(t);
        }

        for (int i = 0; i < count; i++) {
            assertTrue(firedAt[i] != 0, "timer " + i + " never fired");
            assertTrue(firedAt[i] >= deadline[i], "timer " + i + " fired early");
            assertTrue(firedAt[i] - deadline[i] < TICK + step * MS, "timer " + i + " fired too late");
        }
        assertEquals(0, wheel.pending());
    }

    @Test
    void aTaskCancellingItsSiblingInTheSameTickStopsIt() {
        AtomicInteger fired = new AtomicInteger();
        TimerHandle[] handles = new TimerHandle[2];
        handles[0] = wheel.schedule(() -> { fired.incrementAndGet(); handles[1].cancel(); }, 100 * MS);
        handles[1] = wheel.schedule(() -> { fired.incrementAndGet(); handles[0].cancel(); }, 100 * MS);

        advanceToMillis(100);

        assertEquals(1, fired.get(), "whichever ran first must have cancelled the other");
    }

    @Test
    void aTaskMayScheduleAnotherTimer() {
        List<String> log = new ArrayList<>();
        wheel.schedule(() -> {
            log.add("first");
            wheel.schedule(() -> log.add("second"), 200 * MS);
        }, 100 * MS);

        advanceToMillis(100);
        assertEquals(List.of("first"), log);
        advanceToMillis(299);
        assertEquals(List.of("first"), log);
        advanceToMillis(300);
        assertEquals(List.of("first", "second"), log);
    }

    @Test
    void zeroAndNegativeDelaysFireOnTheNextTick() {
        AtomicInteger fired = new AtomicInteger();
        wheel.schedule(fired::incrementAndGet, 0);
        wheel.schedule(fired::incrementAndGet, -5 * MS);

        advanceToMillis(99);
        assertEquals(0, fired.get());
        advanceToMillis(100);
        assertEquals(2, fired.get());
    }

    @Test
    void catchesUpInTickOrderAfterALongPause() {
        List<Integer> order = new ArrayList<>();
        wheel.schedule(() -> order.add(3), 300 * MS);
        wheel.schedule(() -> order.add(1), 100 * MS);
        wheel.schedule(() -> order.add(2), 200 * MS);

        advanceToMillis(10_000); // the loop was blocked for 10 s

        assertEquals(List.of(1, 2, 3), order);
    }

    @Test
    void worksCorrectlyAfterALongIdlePeriod() {
        long oneHour = 3_600_000;
        advanceToMillis(oneHour); // nothing scheduled: the wheel must not walk 36,000 empty ticks
        AtomicInteger fired = new AtomicInteger();
        wheel.schedule(fired::incrementAndGet, 100 * MS);

        advanceToMillis(oneHour + 50);
        assertEquals(0, fired.get());
        advanceToMillis(oneHour + 200);
        assertEquals(1, fired.get());
    }

    @Test
    void reportsHowLongTheLoopMaySleep() {
        wheel.schedule(() -> {}, 500 * MS);
        assertEquals(TICK, wheel.nanosUntilNextTick(clock.get()));
        advanceToMillis(40);
        assertEquals(60 * MS, wheel.nanosUntilNextTick(clock.get()));
    }

    @Test
    void enforcesThatOnlyTheOwnerThreadUsesIt() {
        TimerWheel guarded = new TimerWheel(TICK, 8, clock::get, () -> {
            throw new IllegalStateException("wrong thread");
        });
        assertThrows(IllegalStateException.class, () -> guarded.schedule(() -> {}, MS));
    }
}