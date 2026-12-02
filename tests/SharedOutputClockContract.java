package org.rlplayer.android;

import static org.rlplayer.android.SharedOutputClock.Status.CHECKING;
import static org.rlplayer.android.SharedOutputClock.Status.INTERRUPTED;
import static org.rlplayer.android.SharedOutputClock.Status.NORMAL;
import static org.rlplayer.android.SharedOutputClock.Status.SLOW;

public final class SharedOutputClockContract {
    private static final int RATE = 176400;
    private static final long QUEUED = 14120;

    public static void main(String[] args) {
        SharedOutputClock clock = new SharedOutputClock(RATE);
        sample(clock, 0, 10000, 4, 0, 10000).status(CHECKING);
        sample(clock, 1000, 186400, 4, 0, 186400).status(CHECKING);
        sample(clock, 2000, 362800, 4, 0, 362800).status(NORMAL).ratio(1);
        sample(clock, 3000, 437770, 4, 0, 437770).status(NORMAL);
        sample(clock, 4000, 512740, 4, 0, 512740).status(CHECKING).ratio(.425);
        sample(clock, 5000, 587710, 4, 0, 587710).status(CHECKING);
        sample(clock, 6000, 662680, 4, 0, 662680).status(SLOW).ratio(.425);
        sample(clock, 7000, 737650, 4, 1, 737650).status(INTERRUPTED).underruns(1);
        sample(clock, 8000, 737650, 4, 1, -1).status(INTERRUPTED);
        sample(clock, 9000, 737650, 4, 1, -1).status(INTERRUPTED).ratio(0);

        // A route change, pause/resume, a forward seek, and a backward seek each get a fresh window.
        sample(clock, 10000, 737650, 7, 1, -1).status(CHECKING).unknownRate().underruns(0);
        clock.reset();
        sample(clock, 24000, 737800, 7, 1, -1).status(CHECKING).unknownRate();
        clock.reset();
        sample(clock, 25000, 2578000, 7, 1, -1).status(CHECKING).unknownRate();
        sample(clock, 26000, 2100, 7, 1, -1).status(CHECKING).unknownRate();
        sample(clock, 27000, 178500, 7, 1, -1).status(CHECKING);
        sample(clock, 28000, 354900, 7, 1, -1).status(NORMAL).ratio(1);
        new Reading(clock.sourceStarved(28200, 7, 354900)).status(INTERRUPTED).unknownRate();
        sample(clock, 35000, 354901, 7, 1, -1).status(CHECKING).unknownRate();

        // The output worker extends unsigned 32-bit playback heads before they reach the model.
        clock.reset();
        long beforeWrap = (1L << 32) - 100;
        sample(clock, 36000, beforeWrap, 7, 4, -1).status(CHECKING);
        sample(clock, 37000, beforeWrap + RATE, 7, 4, -1).status(CHECKING);
        sample(clock, 38000, beforeWrap + RATE * 2L, 7, 4, -1).status(NORMAL).ratio(1);
        sample(clock, 39000, beforeWrap + RATE * 3L, 7, 0, -1).status(CHECKING).underruns(0);

        clock.reset();
        // The timestamp independently contradicts approximate head on this route.
        for (int second = 0; second <= 6; second++)
            sample(clock, 1000L * second, 74970L * second, 7, 0, RATE * (long) second).status(CHECKING);
        clock.reset();
        // A short head with no queued data is not evidence of a slow output clock.
        for (int second = 0; second <= 6; second++)
            new Reading(clock.sample(1000L * second, 74970L * second, 0, 7, 0, -1, -1, false)).status(CHECKING);
        System.out.println("PASS SharedOutputClock normal, 0.425x, paused/seek, route, wrap, drop, weak evidence");
    }

    private static Reading sample(SharedOutputClock model, long ms, long head, int route, int underruns, long tsHead) {
        return new Reading(model.sample(ms, head, QUEUED, route, underruns, tsHead,
                tsHead < 0 ? -1 : 1_000_000_000 + 1_000_000 * ms, false));
    }

    private record Reading(SharedOutputClock.Snapshot current) {
        Reading status(SharedOutputClock.Status expected) {
            if (current.status != expected) throw new AssertionError(current.sampledAtMs + ": " + current.status + " should be " + expected);
            return this;
        }
        Reading ratio(double expected) {
            if (!Double.isFinite(current.speedRatio) || Math.abs(current.speedRatio - expected) > 1e-6)
                throw new AssertionError("ratio " + current.speedRatio + " should be " + expected);
            return this;
        }
        Reading unknownRate() {
            if (Double.isFinite(current.observedRate)) throw new AssertionError("leaked stale rate");
            return this;
        }
        Reading underruns(int expected) {
            if (current.underruns != expected) throw new AssertionError("underruns " + current.underruns);
            return this;
        }
    }
}
