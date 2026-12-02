package org.rlplayer.android;

import android.content.Context;
import android.os.Build;
import android.os.PerformanceHintManager;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class AndroidDspHints {
    static DspHintSession forDsd(Context context, boolean enabled, GrowingPcm plan) {
        DspHintSession.Platform platform = null;
        String reason;
        if (!enabled) reason = "diagnostic_disabled";
        else if (Build.VERSION.SDK_INT < 31) reason = "android_api_below_31";
        else if (context == null) reason = "not_playback_service";
        else {
            try { platform = Api31.platform(context); }
            catch (RuntimeException | LinkageError absent) { /* OEM service unavailable. */ }
            reason = platform == null ? "performance_hint_manager_unavailable" : "waiting_for_cpu_work";
        }
        return new DspHintSession(platform, reason, SystemClock::elapsedRealtimeNanos,
                () -> plan.bufferedFrames() * 1000 / plan.wave.rate, plan::gpuStartupHintTrial);
    }

    static JSONObject json(DspHintSession.Facts facts) {
        try {
            JSONArray threads = new JSONArray();
            if (facts.firstTid() > 0) threads.put(facts.firstTid());
            if (facts.secondTid() > 0) threads.put(facts.secondTid());
            return new JSONObject().put("scope", "raw_dsd64_to_dsd1024_cpu_sdm")
                    .put("api", Build.VERSION.SDK_INT)
                    .put("state", facts.state()).put("reason", facts.reason())
                    .put("supported", facts.supported()).put("active", facts.active()).put("closed", facts.closed())
                    .put("sessionOpens", facts.opens()).put("sessionCloses", facts.closes()).put("reports", facts.reports())
                    .put("targetUpdates", facts.targetUpdates()).put("minimumTargetNs", facts.minimumTargetNs())
                    .put("maximumTargetNs", facts.maximumTargetNs())
                    .put("reportedLoads", new JSONArray(java.util.Arrays.asList(DspHintSession.reportedLoads(facts.reportedLoads()))))
                    .put("threadIds", threads).put("targetNs", facts.targetNs()).put("actualNs", facts.actualNs())
                    .put("blockNs", facts.blockNs()).put("bufferMs", facts.bufferMs()).put("load", facts.load())
                    .put("durationBasis", "cpu_sdm_parallel_wall_ns")
                    .put("reportBasis", "java_hint_api_returned_without_error")
                    .put("physicalSchedulingReadback", false)
                    .put("thermalStatus", facts.thermalStatus() < 0 ? JSONObject.NULL : facts.thermalStatus())
                    .put("thermalHeadroom", Float.isFinite(facts.headroom()) && facts.headroom() >= 0
                            ? (double)facts.headroom() : JSONObject.NULL)
                    .put("powerEfficiencyRequested", facts.efficiencyRequested())
                    .put("everRequestedPowerEfficiency", facts.everRequestedEfficiency())
                    .put("powerEfficiencyHintApplied", facts.efficiencyApplied())
                    .put("gpuStartupTrial", facts.gpuStartupTrial());
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static final class Api31 {
        static DspHintSession.Platform platform(Context context) {
            PerformanceHintManager manager = context.getSystemService(PerformanceHintManager.class);
            if (manager == null) return null;
            PowerManager power = context.getSystemService(PowerManager.class);
            return new DspHintSession.Platform() {
                @Override public DspHintSession.Session open(int[] tids, long targetNs) {
                    PerformanceHintManager.Session session = manager.createHintSession(tids, targetNs);
                    if (session == null) return null;
                    return new DspHintSession.Session() {
                        @Override public void updateTarget(long targetNs) { session.updateTargetWorkDuration(targetNs); }
                        @Override public void report(long actualNs) { session.reportActualWorkDuration(actualNs); }
                        @Override public boolean preferEfficiency(boolean enabled) {
                            if (Build.VERSION.SDK_INT < 35) return false;
                            try { Api35.preferEfficiency(session, enabled); return true; }
                            catch (RuntimeException | LinkageError unavailable) { return false; }
                        }
                        @Override public void close() { session.close(); }
                    };
                }
                @Override public int thermalStatus() { return power == null ? -1 : power.getCurrentThermalStatus(); }
                @Override public float thermalHeadroom() { return power == null ? Float.NaN : power.getThermalHeadroom(0); }
            };
        }
    }

    private static final class Api35 {
        static void preferEfficiency(PerformanceHintManager.Session session, boolean enabled) {
            session.setPreferPowerEfficiency(enabled);
        }
    }

    private AndroidDspHints() {}
}
