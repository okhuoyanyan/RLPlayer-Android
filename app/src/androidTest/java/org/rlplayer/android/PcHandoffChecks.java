package org.rlplayer.android;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

final class PcHandoffChecks {
    // Host entry. The server is an isolated PC 3.4.0 process with a long WAV already paused.
    public static void main(String[] args) throws Exception {
        if (args.length != 3 && args.length != 5 && args.length != 4) {
            throw new AssertionError("Expected PC address, filename, duration ms, duplicate or optional CUE start/end");
        }
        PcRemote remote = new PcRemote(args[0]);
        long duration = Long.parseLong(args[2]);
        long cueStart = args.length == 5 ? Long.parseLong(args[3]) : -1;
        long cueEnd = args.length == 5 ? Long.parseLong(args[4]) : -1;
        PcHandoff.Source source = new PcHandoff.Source(args[1], duration, cueStart, cueEnd);
        JSONObject initial = remote.handoffStatus();
        if (!initial.optBoolean("paused")) throw new AssertionError("Isolated fixture must be paused");
        String queue = remote.handoffQueue().toString();
        if (args.length == 4) {
            if (!"duplicate".equals(args[3])) throw new AssertionError("Unknown test fixture");
            reject(remote, source, () -> true, "多个同名");
            if (!remote.handoffStatus().optBoolean("paused")
                    || !queue.equals(remote.handoffQueue().toString())) {
                throw new AssertionError("Ambiguous handoff changed the PC");
            }
            System.out.println("ambiguous filename rejected; PC still paused and queue unchanged");
            return;
        }

        AtomicInteger checks = new AtomicInteger();
        reject(remote, source, () -> checks.incrementAndGet() < 3, "取消");
        reject(remote, new PcHandoff.Source(args[1], duration, 1, 750), () -> true, "分轨范围");
        reject(remote, new PcHandoff.Source(args[1], duration + 3000, cueStart, cueEnd),
                () -> true, "实际时长");
        if (!remote.handoffStatus().optBoolean("paused")) {
            throw new AssertionError("Rejected handoff resumed the PC");
        }

        if (Boolean.getBoolean("rlplayer.handoff.waitForNullPacing")) {
            remote.resumeForHandoff();
            long deadline = System.nanoTime() + 4_000_000_000L;
            while (true) {
                JSONObject first = remote.handoffStatus();
                long sampleAt = System.nanoTime();
                Thread.sleep(400);
                JSONObject second = remote.handoffStatus();
                double elapsed = (System.nanoTime() - sampleAt) / 1_000_000_000.0;
                double advance = second.getDouble("pos") - first.getDouble("pos");
                if (first.optBoolean("playing") && !first.optBoolean("paused")
                        && second.optBoolean("playing") && !second.optBoolean("paused")
                        && Math.abs(advance - elapsed) <= 0.2) break;
                if (System.nanoTime() >= deadline) throw new AssertionError("Null pacing did not stabilize");
            }
        }
        long targetMs = Long.getLong("rlplayer.handoff.targetMs", 6300);
        JSONObject confirmed = PcHandoff.transfer(remote, source, targetMs, () -> true);
        if (!confirmed.optBoolean("playing") || confirmed.optBoolean("paused")
                || Math.abs(confirmed.getDouble("pos") - targetMs / 1000.0) > 1.2) {
            throw new AssertionError("PC did not resume near the transferred position");
        }
        if (!queue.equals(remote.handoffQueue().toString())) throw new AssertionError("Queue changed");
        System.out.println("handoff confirmed position=" + confirmed.getDouble("pos")
                + " duration=" + confirmed.getDouble("dur") + " queueUnchanged=true");
    }

    private static void reject(PcRemote remote, PcHandoff.Source source, BooleanSupplier active,
                               String message) throws Exception {
        try {
            PcHandoff.transfer(remote, source, 6300, active);
        } catch (java.io.IOException expected) {
            if (expected.getMessage().contains(message)) return;
            throw expected;
        }
        throw new AssertionError("Expected rejection: " + message);
    }
}
