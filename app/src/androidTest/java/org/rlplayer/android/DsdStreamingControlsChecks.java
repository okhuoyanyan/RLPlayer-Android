package org.rlplayer.android;

import android.app.Instrumentation;
import android.os.SystemClock;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class DsdStreamingControlsChecks {
    private final Instrumentation test;
    private final PlaybackService player;
    private final long timeout;
    private final Field streamField;
    private final Field jobField;

    private DsdStreamingControlsChecks(Instrumentation test, PlaybackService player, long timeout) throws Exception {
        this.test = test;
        this.player = player;
        this.timeout = timeout;
        streamField = PlaybackService.class.getDeclaredField("stream");
        jobField = PlaybackService.class.getDeclaredField("job");
        streamField.setAccessible(true);
        jobField.setAccessible(true);
    }

    static String run(Instrumentation test, PlaybackService player, MusicLibrary.Track track,
                      String execution, long timeout) throws Exception {
        return new DsdStreamingControlsChecks(test, player, timeout).run(track, execution);
    }

    private String run(MusicLibrary.Track first, String execution) throws Exception {
        DsdStreamingChecks.require(first.durationMs >= 9700 && first.durationMs <= 12000,
                "controls requires the authorized ten-second test clip");
        MusicLibrary.Track second = new MusicLibrary.Track(first.id + "-next", first.uri, "下一首 · 环形缓存验收",
                "", "", first.durationMs, first.sampleRate, 1, "audio/dsf", null,
                "", 0, 0, false, first.sourceDsdRate, first.sourceDsdLevel);
        JSONObject options = new JSONObject().put("dsdMultiple", 1024).put("pcmBackend", "adreno")
                .put("sdmExecution", execution);
        test.runOnMainSync(() -> player.setQueue(Arrays.asList(first, second), 0, "", 1, options));

        Sample initial = await(s -> s.transferring(first.id) && s.state.positionMs >= 350, "first USB progression");
        checkBackend(initial);
        test.runOnMainSync(player::playPause);
        Sample paused = await(s -> s.state.paused && !s.state.processingFacts.usbSessionActive,
                "pause released the USB transport");
        SystemClock.sleep(350);
        Sample quiet = read();
        require(quiet.state.paused && quiet.plan == initial.plan
                && quiet.state.processingFacts.usbCompletedFrames == paused.state.processingFacts.usbCompletedFrames
                && Math.abs(quiet.state.positionMs - paused.state.positionMs) <= 10,
                "paused track did not advance its position or its USB completed frame count");
        test.runOnMainSync(player::playPause);
        Sample resumed = await(s -> s.transferring(first.id) && s.plan == initial.plan
                        && s.state.positionMs > quiet.state.positionMs + 150
                        && s.state.processingFacts.usbCompletedFrames > quiet.state.processingFacts.usbCompletedFrames
                        && s.state.processingFacts.usbSessionStarts > initial.state.processingFacts.usbSessionStarts,
                "resume reopened USB from the paused position on the same ring");

        long backward = 100;
        long consumedFrame = backward * resumed.state.monitorRate / 1000;
        require(resumed.plan.alreadyReclaimed(consumedFrame), "backward target had already been consumed in the old ring");
        test.runOnMainSync(() -> player.seekTo(backward));
        Sample afterBack = firstAt(first.id, resumed.plan, backward, "backward seek");
        await(s -> s.plan == afterBack.plan && s.transferring(first.id)
                && s.state.processingFacts.usbCompletedFrames > afterBack.state.processingFacts.usbCompletedFrames
                && s.state.positionMs >= afterBack.state.positionMs + 100, "backward seek resumed progressing at target");
        await(s -> retired(resumed), "old backward-seek ring and worker were retired");

        long forward = first.durationMs - 650;
        Sample beforeForward = read();
        long futureFrame = forward * beforeForward.state.monitorRate / 1000;
        require(beforeForward.plan == afterBack.plan && futureFrame > beforeForward.plan.renderedUntilFrame(),
                "forward seek target remained unproduced");
        test.runOnMainSync(() -> player.seekTo(forward));
        long previousSessions = beforeForward.state.processingFacts.usbSessionStarts;
        Sample afterForward = await(s -> {
            require(s.plan == afterBack.plan && s.job == afterBack.job, "forward seek retains the stateful producer");
            if (!s.transferring(first.id) || s.state.processingFacts.usbSessionStarts <= previousSessions
                    || s.state.positionMs <= forward) return false;
            require(s.state.positionMs <= forward + 550, "first new USB completion is near the forward target");
            checkBackend(s);
            return true;
        }, "forward seek first USB completion without producer restart");
        Sample forwardProgress = await(s -> s.plan == afterForward.plan && s.transferring(first.id)
                && s.state.processingFacts.usbCompletedFrames > afterForward.state.processingFacts.usbCompletedFrames
                && s.state.positionMs >= afterForward.state.positionMs + 60, "forward seek continued at tail");

        test.runOnMainSync(player::next);
        Sample switched = firstAt(second.id, afterForward.plan, 0, "explicit next");
        require(switched.state.index == 1, "the requested successor, not a stale callback, owns USB");
        await(s -> retired(afterForward), "old track ring and worker were retired during switch");

        // Start a fresh job on the successor so Stop exercises a live producer, even on fast hardware.
        test.runOnMainSync(() -> player.playQueueItem(1, "", 1, options));
        Sample inFlight = await(s -> s.plan != null && s.plan != switched.plan && !s.plan.done
                        && s.job != null && !s.job.isDone(), "fresh successor producer is in-flight");
        test.runOnMainSync(player::stop);
        await(s -> retired(switched) && retired(inFlight) && s.plan == null && !s.state.playing && !s.state.preparing
                        && !s.state.processingFacts.usbSessionActive, "stop cancelled in-flight producer and removed both successor rings");
        long framesWhenStopped = inFlight.plan.frames;
        SystemClock.sleep(300);
        require(inFlight.job.isCancelled() && inFlight.plan.frames == framesWhenStopped && !inFlight.plan.file.exists()
                && read().plan == null, "cancelled producer did not publish or recreate a ring after stop");
        return String.format(Locale.ROOT,
                "DSD_STREAM_CONTROLS pauseMs=%d resumeMs=%d resumeUsbFrames=%d backRequestedMs=%d backFirstMs=%d backFirstUsbFrames=%d forwardRequestedMs=%d forwardFirstMs=%d forwardFirstUsbFrames=%d forwardAdvancedMs=%d nextTrackUsbFrames=%d monitorHz=%d monitorBits=%d actualAdrenoAtStart=%s gpuBlocksAtStart=%d releasedAllRetiredRings=true cancelledProducer=true",
                quiet.state.positionMs, resumed.state.positionMs, resumed.state.processingFacts.usbCompletedFrames,
                backward, afterBack.state.positionMs, afterBack.state.processingFacts.usbCompletedFrames,
                forward, afterForward.state.positionMs, afterForward.state.processingFacts.usbCompletedFrames,
                forwardProgress.state.positionMs, switched.state.processingFacts.usbCompletedFrames,
                switched.state.monitorRate, switched.state.monitorBits,
                initial.state.processingFacts.usedGpu, initial.state.processingFacts.gpuDispatchBlocks);
    }

    private Sample firstAt(String id, GrowingPcm old, long targetMs, String action) {
        return await(s -> {
            if (s.plan == null || s.plan == old || !s.transferring(id)) return false;
            long expectedFrame = targetMs * s.state.monitorRate / 1000;
            require(s.plan.startFrame() == expectedFrame && s.state.positionMs >= targetMs - 2
                            && s.state.positionMs <= targetMs + 550,
                    action + " must deliver the first observed USB frames at target, never restart from the start");
            checkBackend(s);
            return true;
        }, action + " first USB completion");
    }

    private static boolean retired(Sample old) {
        return old.plan != null && !old.plan.file.exists() && (old.job == null || old.job.isDone());
    }

    private static void checkBackend(Sample sample) {
        PlaybackService.ProcessingFacts f = sample.state.processingFacts;
        JSONObject facts = sample.plan.reportedFacts();
        require(f.audioTrackRate == 0 && f.streamingDsd && !f.usbNativeDsdActive && facts != null
                && f.targetRate == sample.state.track.sourceDsdRate * 16 && f.usbRate == f.monitorRate
                && f.usbBits == f.monitorBits && "adreno".equals(facts.optString("requestedBackend")),
                "performed DSD1024 with requested Adreno and actual PCM USB output");
        try {
            JSONObject usb = new JSONObject(f.usbStats);
            require(usb.optBoolean("clockVerified") && usb.optInt("clockRate") == f.usbRate,
                    "USB clock was read back after reopening");
        } catch (org.json.JSONException malformed) {
            throw new AssertionError("missing USB transport statistics: " + f.usbStats, malformed);
        }
    }

    private Sample await(Predicate<Sample> accepted, String detail) {
        long until = SystemClock.elapsedRealtime() + timeout;
        Sample value;
        do {
            value = read();
            require(value.state.error.isEmpty(), detail + ": " + value.state.error);
            if (accepted.test(value)) return value;
            SystemClock.sleep(18);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError(detail + ": " + value.state.message + " position=" + value.state.positionMs
                + " usbFrames=" + value.state.processingFacts.usbCompletedFrames
                + " usbStarts=" + value.state.processingFacts.usbSessionStarts
                + " renderedFrames=" + value.state.renderedFrames + " readyToPlay=" + value.state.playing
                + " complete=" + value.state.renderComplete + " buffering=" + value.state.buffering
                + (value.plan == null ? "" : " ringOrigin=" + value.plan.startFrame()
                    + " ringPublishedUntil=" + value.plan.renderedUntilFrame()
                    + " ringAvailable=" + value.plan.bufferedFrames()
                    + " jobDone=" + (value.job == null || value.job.isDone())));
    }

    private Sample read() {
        AtomicReference<Sample> value = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { value.set(new Sample(player.state(), (GrowingPcm) streamField.get(player), (Future<?>) jobField.get(player))); }
            catch (IllegalAccessException inaccessible) { throw new AssertionError(inaccessible); }
        });
        return value.get();
    }

    private static final class Sample {
        final PlaybackService.State state;
        final GrowingPcm plan;
        final Future<?> job;

        Sample(PlaybackService.State state, GrowingPcm plan, Future<?> job) {
            this.state = state;
            this.plan = plan;
            this.job = job;
        }

        boolean transferring(String track) {
            return plan != null && state.track != null && track.equals(state.track.id) && state.playing
                    && state.processingFacts.usbSessionActive && state.processingFacts.usbCompletedFrames > 0;
        }
    }

    private static void require(boolean okay, String detail) { DsdStreamingChecks.require(okay, detail); }
}
