package org.rlplayer.android;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class DspHintSessionContract {
    private static final long MS = 1_000_000;

    private static class Platform implements DspHintSession.Platform {
        final List<Handle> sessions = new ArrayList<>();
        boolean reject, failReport, failEfficiency;
        long now, water;
        int thermal, headroomReads;
        float headroom = Float.NaN;

        @Override public DspHintSession.Session open(int[] tids, long target) {
            if (reject) return null;
            Handle handle = new Handle(tids, target);
            sessions.add(handle);
            return handle;
        }
        @Override public int thermalStatus() { return thermal; }
        @Override public float thermalHeadroom() { ++headroomReads; return headroom; }

        final class Handle implements DspHintSession.Session {
            final int[] tids;
            long target;
            final List<Long> reportValues = new ArrayList<>();
            boolean efficient, closed;
            Handle(int[] tids, long target) { this.tids = tids; this.target = target; }
            @Override public void updateTarget(long target) { this.target = target; }
            @Override public void report(long actual) {
                if (failReport) throw new IllegalStateException("Android stopped accepting reports");
                reportValues.add(actual);
            }
            @Override public boolean preferEfficiency(boolean enabled) {
                if (failEfficiency) throw new UnsupportedOperationException("optional API");
                efficient = enabled;
                return true;
            }
            @Override public void close() {
                require(!closed, "one close per lifetime");
                closed = true;
            }
        }
    }

    private static void require(boolean result, String label) {
        if (!result) throw new AssertionError(label);
    }

    private static DspHintSession policy(Platform platform) {
        return new DspHintSession(platform, "", () -> platform.now, () -> platform.water);
    }

    private static void unavailable() {
        DspHintSession legacy = new DspHintSession(null, "android_api_below_31", () -> 0, () -> 0);
        require(!legacy.canMeasure() && legacy.onCpuWork(10, 11, 12 * MS, 8 * MS) < 0
                && legacy.facts().reports() == 0, "low Android API must leave legacy scheduling in control");
        Platform rejected = new Platform();
        rejected.reject = true;
        DspHintSession attempt = policy(rejected);
        require(attempt.onCpuWork(10, 11, 12 * MS, 8 * MS) < 0 && !attempt.canMeasure()
                && attempt.facts().reason().equals("session_rejected"), "OEM session rejection must not block rendering");
        Platform lost = new Platform();
        DspHintSession working = policy(lost);
        require(working.onCpuWork(10, 11, 12 * MS, 5 * MS) > 0, "working hint session");
        lost.failReport = true;
        require(working.onCpuWork(10, 11, 12 * MS, 8 * MS) < 0
                && working.facts().closed() && working.facts().reports() == 1,
                "report failure closes the session and resumes legacy scheduling");
    }

    private static void thermalAndBuffer() {
        Platform platform = new Platform();
        platform.water = 1800;
        DspHintSession session = policy(platform);
        require(session.onCpuWork(601, 602, 12 * MS, 9 * MS) > 0, "initial session");
        Platform.Handle handle = platform.sessions.get(0);
        require(handle.efficient && handle.target >= 11 * MS && Float.isNaN(session.facts().headroom()),
                "safely buffered producer can request efficiency without inventing thermal headroom");
        platform.now += 1001 * MS;
        platform.thermal = 3;
        session.onCpuWork(602, 601, 12 * MS, 11 * MS);
        require(handle.target > 12 * MS, "reserve permits a gentler thermal target");
        platform.now += 12 * MS; // The new low water must react before the usual target update interval.
        platform.water = 70;
        session.onCpuWork(601, 602, 12 * MS, 11 * MS);
        require(handle.target <= 10_080_000 && handle.target >= 8_400_000 && !handle.efficient,
                "hot and low water still leave time for other stages");
        require(handle.reportValues.equals(List.of(9 * MS, 11 * MS, 11 * MS)), "send actual timings without a fabricated cap");
        require(platform.headroomReads == 1, "thermal headroom is polled slowly");
        session.endPass("render_finished");
        require(session.facts().closed() && session.facts().reports() == 3, "final real counters");
        require(session.facts().targetUpdates() == 2 && session.facts().minimumTargetNs() < 12 * MS
                && session.facts().maximumTargetNs() > 12 * MS
                && List.of(DspHintSession.reportedLoads(session.facts().reportedLoads())).contains("thermal_pressure"),
                "terminal diagnostics distinguish real target updates, thermal pressure and target range");
    }

    private static void lifecycle() throws Exception {
        Platform platform = new Platform();
        platform.failEfficiency = true;
        DspHintSession session = policy(platform);
        require(session.onCpuWork(1, 2, 12 * MS, 10 * MS) == 1 && session.facts().reports() == 1,
                "optional efficiency failure preserves base reports");
        Thread audioControl = new Thread(() -> session.setPlaying(false));
        audioControl.start();
        audioControl.join();
        require(!platform.sessions.get(0).closed, "pause action on the transport thread does not call the API");
        session.checkControl();
        require(platform.sessions.get(0).closed && session.facts().state().equals("paused"), "idle producer closes on pause");
        require(session.onCpuWork(1, 2, 12 * MS, 10 * MS) == 0, "paused renderer does not report background bursts");
        session.setPlaying(true);
        require(session.onCpuWork(1, 2, 12 * MS, 10 * MS) == 1, "resume creates a new session");
        session.seek();
        require(session.onCpuWork(3, 1, 12 * MS, 10 * MS) == 1 && platform.sessions.get(1).closed
                && Arrays.equals(platform.sessions.get(2).tids, new int[]{1, 3}), "seek renews membership with actual TIDs");
        session.onCpuWork(3, 3, 12 * MS, 10 * MS);
        require(platform.sessions.get(2).closed && platform.sessions.get(3).tids.length == 1, "changed TIDs close and reopen");
        session.endPass("render_interrupted_or_failed");
        require(session.facts().opens() == 4 && session.facts().closes() == 4 && session.facts().closed(),
                "renderer exit closes final resumed session");
    }

    public static void main(String[] arguments) throws Exception {
        unavailable();
        thermalAndBuffer();
        lifecycle();
        System.out.println("ADPF policy: unsupported, OEM failures, water/thermal priority, pause, seek, threads and exit passed.");
    }
}
