package org.rlplayer.android;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** CPU workload hints owned by the render thread. Transport callbacks only set the control word. */
final class DspHintSession {
    interface Platform {
        Session open(int[] tids, long targetNs);
        int thermalStatus();
        float thermalHeadroom();
    }

    interface Session {
        void updateTarget(long targetNs);
        void report(long actualNs);
        boolean preferEfficiency(boolean enabled);
        void close();
    }

    private enum Load {
        PRESSURE("pressure", .56, .75), THERMAL_PRESSURE("thermal_pressure", .70, .84),
        STEADY("steady", .74, .92), THERMAL_STEADY("thermal_steady", .84, .98),
        RESERVE("reserve", .99, 1.14), THERMAL_RESERVE("thermal_reserve", 1.05, 1.22);

        final String label;
        final double floor, ceiling;
        Load(String label, double floor, double ceiling) {
            this.label = label;
            this.floor = floor;
            this.ceiling = ceiling;
        }
    }

    record Facts(String state, String reason, boolean supported, boolean active, boolean closed,
                 int opens, int closes, long reports, int firstTid, int secondTid,
                 long targetNs, long actualNs, long blockNs, long bufferMs, int thermalStatus,
                 float headroom, boolean efficiencyRequested, boolean efficiencyApplied, String load,
                 long targetUpdates, long minimumTargetNs, long maximumTargetNs, int reportedLoads,
                 boolean everRequestedEfficiency, boolean gpuStartupTrial) {}

    private static final long NS_PER_MS = 1_000_000L;
    private final Platform platform;
    private final LongSupplier clock;
    private final LongSupplier bufferMilliseconds;
    private final BooleanSupplier gpuStartupQualifying;
    private final AtomicLong control = new AtomicLong(1);
    private long observedControl = 1;
    private Session session;
    private boolean unavailable, ended, efficiencyRequested, efficiencyApplied, efficiencyAttempted;
    private String state, reason;
    private int opens, closes, firstTid, secondTid;
    private long reports, targetNs, actualNs, blockNs, bufferMs;
    private long targetUpdates, minimumTargetNs, maximumTargetNs;
    private int reportedLoads;
    private boolean everRequestedEfficiency;
    private int thermalStatus = -1;
    private float headroom = Float.NaN;
    private long nextStatusAt, nextHeadroomAt, nextTargetAt, nextFactsAt;
    private long averageActualNs, averageBlockNs;
    private boolean pressure = true, spare, hot, gpuStartupTrial;
    private Load load = Load.PRESSURE;
    private volatile Facts facts;

    DspHintSession(Platform platform, String initialReason, LongSupplier clock, LongSupplier bufferMilliseconds) {
        this(platform, initialReason, clock, bufferMilliseconds, () -> false);
    }

    DspHintSession(Platform platform, String initialReason, LongSupplier clock, LongSupplier bufferMilliseconds,
                   BooleanSupplier gpuStartupQualifying) {
        this.platform = platform;
        this.gpuStartupQualifying = gpuStartupQualifying;
        this.clock = clock;
        this.bufferMilliseconds = bufferMilliseconds;
        reason = initialReason;
        state = platform != null ? "starting" : initialReason.equals("diagnostic_disabled") ? "disabled" : "unavailable";
        publish();
    }

    boolean canMeasure() { return platform != null && !unavailable; }
    Facts facts() { return facts; }

    void setPlaying(boolean playing) {
        control.getAndUpdate(old -> {
            if (((old & 1) != 0) == playing) return old;
            return ((old & ~1L) + 2) | (playing ? 1 : 0);
        });
    }

    void seek() { control.getAndAdd(2); }

    // JNI callback after parallel work joined. Negative disables measurement and 2 keeps the thread set.
    int onCpuWork(int tidA, int tidB, long blockDuration, long actualDuration) {
        checkControl();
        if (platform == null || unavailable) return -1;
        if (ended || (observedControl & 1) == 0) return 0;
        if (tidA <= 0 || tidB <= 0 || blockDuration < 500_000L || actualDuration <= 0) return session != null ? 2 : 0;
        long now = clock.getAsLong();
        int first = Math.min(tidA, tidB), second = tidA == tidB ? 0 : Math.max(tidA, tidB);
        if (session != null && (firstTid != first || secondTid != second)) {
            closeSession("threads_changed");
            resetTuning();
        }
        refreshThermal(now);
        long buffered = Math.max(0, bufferMilliseconds.getAsLong());
        gpuStartupTrial = gpuStartupQualifying.getAsBoolean();
        long chosen = chooseTarget(blockDuration, actualDuration, buffered);
        boolean changed = !load.label.equals(facts.load()) || gpuStartupTrial != facts.gpuStartupTrial();
        double urgencyCeiling = gpuStartupTrial && !hot ? .75 : .84;
        boolean shortenForPressure = (pressure || gpuStartupTrial)
                && targetNs > urgencyCeiling * Math.min(blockDuration, averageBlockNs);
        boolean targetSettled = now >= nextTargetAt
                && Math.abs(chosen - targetNs) >= (changed ? 200_000 : Math.max(200_000, targetNs / 9));
        try {
            if (session == null) {
                session = platform.open(second == 0 ? new int[]{first} : new int[]{first, second}, chosen);
                if (session == null) { unavailable("session_rejected"); return -1; }
                ++opens;
                firstTid = first;
                secondTid = second;
                targetNs = chosen;
                nextTargetAt = now + 200 * NS_PER_MS;
                state = "active";
                reason = "";
                changed = true;
            } else if (shortenForPressure || targetSettled) {
                session.updateTarget(chosen);
                ++targetUpdates;
                targetNs = chosen;
                nextTargetAt = now + 200 * NS_PER_MS;
                changed = true;
            }
            boolean efficient = !gpuStartupTrial && !pressure && spare;
            if (!efficiencyAttempted || efficient != efficiencyRequested) {
                efficiencyRequested = efficient;
                try { efficiencyApplied = session.preferEfficiency(efficient); }
                catch (RuntimeException | LinkageError optionalHint) { efficiencyApplied = false; }
                efficiencyAttempted = true;
                changed = true;
            }
            session.report(actualDuration);
            ++reports;
            minimumTargetNs = minimumTargetNs == 0 ? targetNs : Math.min(minimumTargetNs, targetNs);
            maximumTargetNs = Math.max(maximumTargetNs, targetNs);
            reportedLoads |= 1 << load.ordinal();
            everRequestedEfficiency |= efficiencyRequested;
            actualNs = actualDuration;
            blockNs = blockDuration;
            bufferMs = buffered;
            if (changed || now >= nextFactsAt) {
                publish();
                nextFactsAt = now + 250 * NS_PER_MS;
            }
            return 1;
        } catch (RuntimeException | LinkageError failure) {
            unavailable(session == null ? "session_open_error" : "session_report_error");
            return -1;
        }
    }

    // Ring-capacity wait is outside the measured work. It still handles pause/seek promptly.
    void checkControl() {
        long current = control.get();
        if (current == observedControl) return;
        observedControl = current;
        if (platform == null || unavailable || ended) return;
        boolean playing = (current & 1) != 0;
        closeSession(playing ? "seek_or_resume" : "paused");
        resetTuning();
        state = playing ? "starting" : "paused";
        publish();
    }

    void endPass(String cause) {
        if (platform == null || unavailable) return;
        gpuStartupTrial = false;
        if (opens == 0 && state.equals("starting") && cause.equals("render_finished")) {
            state = "unavailable";
            reason = "no_measurable_cpu_work";
            ended = true;
            publish();
            return;
        }
        closeSession(cause);
        state = "closed";
        ended = true;
        publish();
    }

    void restartPass() {
        if (platform == null || unavailable) return;
        ended = false;
        resetTuning();
        state = (control.get() & 1) == 0 ? "paused" : "starting";
        reason = "renderer_reopened";
        publish();
    }

    private void refreshThermal(long now) {
        if (now >= nextStatusAt) {
            try { thermalStatus = platform.thermalStatus(); }
            catch (RuntimeException | LinkageError error) { thermalStatus = -1; }
            nextStatusAt = now + 1000 * NS_PER_MS;
        }
        if (now >= nextHeadroomAt) {
            try { headroom = platform.thermalHeadroom(); }
            catch (RuntimeException | LinkageError error) { headroom = Float.NaN; }
            nextHeadroomAt = now + 10_000 * NS_PER_MS;
        }
        boolean knownHeadroom = Float.isFinite(headroom) && headroom >= 0;
        hot = thermalStatus >= 3 || knownHeadroom && headroom >= (hot ? .84f : .95f);
    }

    private long chooseTarget(long duration, long actual, long buffer) {
        averageBlockNs = averageBlockNs == 0 ? duration : averageBlockNs + (duration - averageBlockNs) / 8;
        averageActualNs = averageActualNs == 0 ? actual : averageActualNs + (actual - averageActualNs) / 8;
        long periodMs = Math.max(1, averageBlockNs / NS_PER_MS);
        pressure = buffer < Math.max(150, 6 * periodMs) || pressure && buffer < Math.max(330, 12 * periodMs);
        spare = buffer >= Math.max(1050, 35 * periodMs) || spare && buffer >= Math.max(650, 22 * periodMs);

        // Targets adapt to the available audio lead and recent measured work.
        // An unqualified GPU pipeline still needs CPU budget for sustained production.
        // Keep the measured water level while treating that startup budget like low water.
        boolean urgent = pressure || gpuStartupTrial;
        Load current;
        if (urgent) current = hot ? Load.THERMAL_PRESSURE : Load.PRESSURE;
        else if (spare) current = hot ? Load.THERMAL_RESERVE : Load.RESERVE;
        else current = hot ? Load.THERMAL_STEADY : Load.STEADY;
        load = current;
        long workBudget = averageActualNs + averageActualNs / 8;
        long period = urgent ? Math.min(duration, averageBlockNs) : averageBlockNs;
        long bounded = Math.min((long)(current.ceiling * period),
                Math.max((long)(current.floor * period), workBudget));
        return Math.max(250_000, bounded);
    }

    private void resetTuning() {
        averageBlockNs = averageActualNs = nextTargetAt = 0;
        pressure = true;
        spare = false;
        gpuStartupTrial = false;
        load = Load.PRESSURE;
    }

    private void unavailable(String cause) {
        closeSession(cause);
        gpuStartupTrial = false;
        unavailable = true;
        state = "unavailable";
        publish();
    }

    private void closeSession(String cause) {
        reason = cause;
        if (session == null) return;
        Session ending = session;
        session = null;
        efficiencyAttempted = efficiencyRequested = efficiencyApplied = false;
        try { ending.close(); ++closes; }
        catch (RuntimeException | LinkageError error) { reason += "_close_error"; }
    }

    private void publish() {
        facts = new Facts(state, reason, opens > 0, session != null, opens > 0 && session == null && opens == closes,
                opens, closes, reports, firstTid, secondTid, targetNs, actualNs, blockNs, bufferMs,
                thermalStatus, headroom, efficiencyRequested, efficiencyApplied,
                session == null && opens == 0 ? "startup" : load.label, targetUpdates, minimumTargetNs,
                maximumTargetNs, reportedLoads, everRequestedEfficiency, gpuStartupTrial);
    }

    static String[] reportedLoads(int bits) {
        return java.util.Arrays.stream(Load.values()).filter(load -> (bits & 1 << load.ordinal()) != 0)
                .map(load -> load.label).toArray(String[]::new);
    }
}
