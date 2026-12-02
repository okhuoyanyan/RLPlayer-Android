package org.rlplayer.android;

/** Track-domain estimates from a single active Android shared output. Never a DAC clock reading. */
final class SharedOutputClock {
    enum Status { CHECKING, NORMAL, SLOW, INTERRUPTED }

    static final class Snapshot {
        final Status status;
        final int nominalRate, routeId, underruns;
        final double observedRate, timestampRate, speedRatio;
        final long queuedFrames, sampledAtMs;

        Snapshot(Status status, int nominalRate, int routeId, int underruns, double observedRate,
                 double timestampRate, long queuedFrames, long sampledAtMs) {
            this.status = status;
            this.nominalRate = nominalRate;
            this.routeId = routeId;
            this.underruns = underruns;
            this.observedRate = observedRate;
            this.timestampRate = timestampRate;
            speedRatio = observedRate / nominalRate;
            this.queuedFrames = queuedFrames;
            this.sampledAtMs = sampledAtMs;
        }

        static Snapshot checking(int rate, long at) {
            return new Snapshot(Status.CHECKING, rate, -1, 0, Double.NaN, Double.NaN, 0, at);
        }
    }

    private static final long WINDOW_MS = 1800;
    static final long MAX_SAMPLE_GAP_MS = 3800;
    private static final double NORMAL_MIN = .94, NORMAL_MAX = 1.08, SLOW_MAX = .89;
    private final int nominalRate;
    private int routeId, previousUnderruns, initialUnderruns, lowWindows;
    private long anchorMs, anchorHead, anchorTimestampNs, anchorTimestampFrame;
    private long lastMs = -1, lastHead, leastQueued;
    private Snapshot snapshot;

    SharedOutputClock(int nominalRate) { this.nominalRate = nominalRate; }

    void reset() {
        lastMs = -1;
        lowWindows = 0;
        snapshot = null;
    }

    Snapshot sample(long whenMs, long head, long queued, int route, int underruns,
                    long timestampFrame, long timestampNs, boolean endOfInput) {
        queued = Math.max(0, queued);
        if (lastMs < 0 || route != routeId || whenMs <= lastMs || whenMs - lastMs > MAX_SAMPLE_GAP_MS || head < lastHead
                || underruns < previousUnderruns) {
            reset();
            initialUnderruns = underruns;
            routeId = route;
            startWindow(whenMs, head, queued, timestampFrame, timestampNs);
        }
        boolean dropped = !endOfInput && lastMs >= 0 && lastHead > 0 && underruns > previousUnderruns;
        lastMs = whenMs;
        lastHead = head;
        previousUnderruns = underruns;
        if (dropped) return interruption(whenMs, head, queued, timestampFrame, timestampNs);
        leastQueued = Math.min(leastQueued, queued);
        long elapsed = whenMs - anchorMs;
        if (elapsed < WINDOW_MS) {
            snapshot = snapshot == null ? reading(Status.CHECKING, Double.NaN, Double.NaN, queued, whenMs)
                    : reading(snapshot.status, snapshot.observedRate, snapshot.timestampRate, queued, whenMs);
            return snapshot;
        }

        double rate = 1000.0 * (head - anchorHead) / elapsed;
        double timestampRate = Double.NaN;
        if (anchorTimestampNs > 0 && timestampNs > anchorTimestampNs && timestampFrame >= anchorTimestampFrame) {
            timestampRate = 1.0e9 * (timestampFrame - anchorTimestampFrame) / (timestampNs - anchorTimestampNs);
        }
        double ratio = rate / nominalRate;
        boolean wellFed = leastQueued >= nominalRate / 100L;
        boolean agree = !Double.isFinite(timestampRate) || Math.abs(timestampRate - rate) < nominalRate * .16;
        Status status = Status.CHECKING;
        if (!endOfInput && ratio < .02 && wellFed && agree) {
            status = Status.INTERRUPTED;
            lowWindows = 0;
        } else if (!endOfInput && ratio > .02 && ratio < SLOW_MAX && wellFed && agree) {
            if (++lowWindows >= 2) status = Status.SLOW;
        } else {
            lowWindows = 0;
            if (ratio >= NORMAL_MIN && ratio <= NORMAL_MAX && agree) status = Status.NORMAL;
        }
        snapshot = reading(status, rate, timestampRate, queued, whenMs);
        startWindow(whenMs, head, queued, timestampFrame, timestampNs);
        return snapshot;
    }

    Snapshot sourceStarved(long whenMs, int route, long head) {
        if (route != routeId) {
            reset();
            routeId = route;
            initialUnderruns = previousUnderruns;
        }
        lastMs = whenMs;
        lastHead = head;
        return interruption(whenMs, head, 0, -1, -1);
    }

    private Snapshot interruption(long whenMs, long head, long queued, long timestampFrame, long timestampNs) {
        lowWindows = 0;
        startWindow(whenMs, head, queued, timestampFrame, timestampNs);
        return snapshot = reading(Status.INTERRUPTED, Double.NaN, Double.NaN, queued, whenMs);
    }

    private void startWindow(long whenMs, long head, long queued, long timestampFrame, long timestampNs) {
        anchorMs = whenMs;
        anchorHead = head;
        anchorTimestampFrame = timestampFrame;
        anchorTimestampNs = timestampNs;
        leastQueued = queued;
    }

    private Snapshot reading(Status status, double rate, double timestampRate, long queued, long at) {
        return new Snapshot(status, nominalRate, routeId, Math.max(0, previousUnderruns - initialUnderruns),
                rate, timestampRate, queued, at);
    }
}
