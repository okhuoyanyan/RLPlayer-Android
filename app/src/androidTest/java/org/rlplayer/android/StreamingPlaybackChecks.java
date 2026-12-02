package org.rlplayer.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class StreamingPlaybackChecks {
    static String run(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        File longWav = File.createTempFile("pcm-stream-check-", ".wav", target.getCacheDir());
        File nextWav = File.createTempFile("pcm-next-check-", ".wav", target.getCacheDir());
        File dsdWav = File.createTempFile("dsd-stream-check-", ".wav", target.getCacheDir());
        Activity activity = null;
        ServiceConnection connection = null;
        AtomicReference<PlaybackService> reference = new AtomicReference<>();
        try {
            writeSilence(longWav, 44100, 180 * 44100);
            writeSilence(nextWav, 48000, 4 * 48000);
            writeSilence(dsdWav, 44100, 44100);
            MusicLibrary.Track first = track(longWav, 44100, 180000);
            MusicLibrary.Track second = track(nextWav, 48000, 4000);
            MusicLibrary.Track dsd = track(dsdWav, 44100, 1000);
            activity = test.startActivitySync(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            CountDownLatch bound = new CountDownLatch(1);
            connection = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                    reference.set(((PlaybackService.LocalBinder) binder).service());
                    bound.countDown();
                }
                @Override public void onServiceDisconnected(ComponentName name) { reference.set(null); }
            };
            require(target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE), "bind service");
            require(bound.await(5, TimeUnit.SECONDS), "obtain service");
            PlaybackService service = reference.get();
            isolation.begin(test, service);
            JSONObject pcm = new JSONObject().put("outputBits", 16).put("pcmBackend", "cpu");
            long start = SystemClock.elapsedRealtime();
            test.runOnMainSync(() -> service.setQueue(Arrays.asList(first, second), 0, "poly-sinc-short-lp", 8, pcm));
            PlaybackService.State immediate = await(test, service,
                    s -> s.playing && s.writtenFrames > 0 && s.presentedFrames > 0 && !s.renderComplete, "early PCM playback / AudioTrack head");
            long firstHeadMs = SystemClock.elapsedRealtime() - start;
            require(immediate.targetRate == 352800 && immediate.monitorRate > 0 && immediate.monitorRate % 44100 == 0,
                    "44.1-family high engine plus actual system PCM");
            require(immediate.processingFacts.audioTrackRate == immediate.monitorRate, "Actual AudioTrack getter agrees with monitor PCM");
            require(immediate.processingFacts.engineVerified && !immediate.processingFacts.stages.isEmpty()
                            && immediate.processingFacts.stages.get(0).tapsPerPhase > 0
                            && !immediate.processingFacts.usedGpu,
                    "First PCM head has actual filter taps and CPU facts before EOF");
            test.runOnMainSync(service::playPause);
            await(test, service, s -> s.paused && !s.playing, "pause");
            test.runOnMainSync(() -> service.seekTo(500));
            test.runOnMainSync(service::playPause);
            await(test, service, s -> s.playing && s.positionMs >= 540 && s.presentedFrames > 0, "seek and resume");
            test.runOnMainSync(service::next);
            PlaybackService.State changed = await(test, service,
                    s -> s.playing && s.track.id.equals(second.id) && s.presentedFrames > 0, "next retires old renderer and source");
            require(changed.index == 1 && changed.targetRate == 384000 && changed.monitorRate > 0 && changed.monitorRate % 48000 == 0,
                    "48-family next has its own output rate");
            test.runOnMainSync(service::stop);
            JSONObject dsdMode = new JSONObject().put("dsdMultiple", 64);
            test.runOnMainSync(() -> service.setQueue(Collections.singletonList(dsd), 0, "", 1, dsdMode));
            PlaybackService.State listened = await(test, service,
                    s -> s.playing && s.writtenFrames > 0 && s.presentedFrames > 0 && s.renderComplete, "DSD64 to actual AudioTrack PCM");
            require(listened.targetRate == 2822400 && listened.monitorRate > 0 && listened.monitorRate <= 352800
                    && listened.dsdMultiple == 64 && listened.processingEvidence.contains("真实 DSD64"), "DSD and monitor rates are distinct");
            require(listened.scanFrames == 0 && listened.scanTotalFrames == 0
                            && "reference_headroom_linked_lookahead".equals(listened.processingFacts.peakPolicy)
                            && Double.isFinite(listened.processingFacts.peakGainDb)
                            && !listened.processingFacts.stages.isEmpty(),
                    "DSD monitoring uses one-pass reference gain with linked lookahead and reports actual filter stages");
            return "高率 PCM AudioTrack 首个 head " + firstHeadMs + " ms，提前播放时已写入 " + immediate.writtenFrames
                    + " 帧，" + immediate.targetRate + " → Android " + immediate.monitorRate + " Hz；下一轨 "
                    + changed.targetRate + " → " + changed.monitorRate + " Hz；DSD64 " + listened.targetRate
                    + " → PCM " + listened.monitorRate + " Hz，AudioTrack 已呈现 " + listened.presentedFrames
                    + " 帧；暂停、定位、取消与换轨；正式队列和最近播放快照一致";
        } finally {
            try {
                if (reference.get() != null) isolation.restoreBeforeUnbind(test, reference.get());
            } finally {
                if (connection != null) target.unbindService(connection);
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                isolation.saveAndVerify();
            }
            longWav.delete();
            nextWav.delete();
            dsdWav.delete();
        }
    }

    static String checkPcm1536(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        File source = File.createTempFile("pcm1536-realtime-", ".wav", target.getCacheDir());
        final int inputRate = 48_000;
        final long duration = 45_000;
        Activity activity = null;
        boolean bound = false;
        AtomicReference<PlaybackService> instance = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                instance.set(((PlaybackService.LocalBinder) binder).service());
                connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { instance.set(null); }
        };
        try {
            writeQuietTones(source, inputRate, 45);
            MusicLibrary.Track sample = track(source, inputRate, duration);
            activity = test.startActivitySync(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            bound = target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(5, TimeUnit.SECONDS), "Bind PCM1536 playback service");
            PlaybackService service = instance.get();
            isolation.begin(test, service);
            JSONObject options = new JSONObject().put("outputBits", 24).put("pcmBackend", "adreno");
            long started = SystemClock.elapsedRealtime();
            test.runOnMainSync(() -> {
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.setShuffle(false);
                service.setQueue(Collections.singletonList(sample), 0, "poly-sinc-short-2s", 32, options);
            });
            PlaybackService.State first = await(test, service, state -> state.playing && state.track.id.equals(sample.id)
                    && state.writtenFrames > 0 && state.presentedFrames > 0, "PCM1536 first AudioTrack head", 120_000);
            long firstAt = SystemClock.elapsedRealtime();
            require(first.targetRate == 1_536_000 && first.monitorRate > 0 && first.monitorRate % inputRate == 0,
                    "PCM1536 target and Android listener rates");
            GrowingPcm stream = activeStream(service);
            require(stream != null, "PCM1536 active cache");
            HeadObservation observed = observe(test, service, first, firstAt, duration + 30_000, true);
            require(observed.completedAt > 0 && observed.last.renderComplete && stream.facts != null,
                    "PCM1536 did not complete naturally before deadline");
            long tail = observed.last.renderedFrames - observed.last.presentedFrames;
            require(tail <= first.monitorRate / 4L && observed.completedAt - started >= duration - 250,
                    "PCM1536 final sampled head did not reach the end: remaining frames=" + tail);
            JSONObject facts = stream.facts;
            require(facts.getInt("engineBits") == 24 && facts.getInt("targetRate") == 1_536_000
                    && facts.getInt("monitorRate") == first.monitorRate
                    && facts.getLong("outputFrames") == observed.last.renderedFrames, "PCM1536 completed engine and sink facts");
            boolean completedGpu = facts.optBoolean("usedGpu");
            long dispatchBlocks = facts.optLong("gpuDispatchBlocks");
            require(!completedGpu || dispatchBlocks > 0, "PCM1536 claimed GPU use without a completed dispatch");
            return "PCM1536_REALTIME sourceHz=48000 sourceBits=16 sourceChannels=2 durationMs=" + duration
                    + " targetHz=" + first.targetRate + " engineBits=" + facts.getInt("engineBits")
                    + " monitorHz=" + first.monitorRate + " monitorBits=" + first.monitorBits
                    + " monitorEncoding=" + first.processingFacts.monitorEncoding + " firstRoute=" + first.outputDevice
                    + " lastRoute=" + observed.last.outputDevice + " exactRateToAudioTrack=" + (first.targetRate == first.monitorRate)
                    + " monitorAntiAliased=" + facts.optBoolean("monitorAntiAliased")
                    + " usedFixed=" + facts.optBoolean("usedFixed") + " stages=" + facts.getJSONArray("stages")
                    + " hardwareRate=unverified firstHeadMs=" + (firstAt - started)
                    + " renderCompleteAtFirstHead=" + first.renderComplete
                    + " firstEngineVerified=" + first.processingFacts.engineVerified
                    + " firstGpuBlocks=" + first.processingFacts.gpuDispatchBlocks
                    + " generationRealtimeX=" + observed.last.processingFacts.productionRealtimeX
                    + " firstHeadToEndMs=" + (observed.completedAt - firstAt)
                    + " totalElapsedMs=" + (observed.completedAt - started)
                    + " finalSampledHeadFrames=" + observed.last.presentedFrames
                    + " totalRenderedFrames=" + stream.frames + " maxNoProgressMs=" + observed.maxGap
                    + " rebufferCount=" + observed.rebuffers + " rebufferMs=" + observed.rebufferMs
                    + " naturalEnd=true requestedBackend=" + facts.optString("requestedBackend")
                    + " usedGpu=" + completedGpu + " gpuDispatchBlocks=" + dispatchBlocks
                    + " gpuDevice=" + facts.optString("gpuDevice") + " gpuFallback=" + facts.optString("gpuFallbackReason")
                    + "\nPCM1536_ISOLATION original queue, session and recent rows unchanged";
        } finally {
            try {
                if (instance.get() != null) isolation.restoreBeforeUnbind(test, instance.get());
            } finally {
                if (bound) target.unbindService(connection);
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                try {
                    isolation.saveAndVerify();
                } finally {
                    source.delete();
                }
            }
        }
    }

    private static void writeQuietTones(File source, int rate, int seconds) throws Exception {
        writeSilence(source, rate, rate * seconds);
        ByteBuffer period = ByteBuffer.allocate(rate * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int frame = 0; frame < rate; frame++) {
            period.putShort((short) Math.round(260 * Math.sin(2 * Math.PI * 431 * frame / rate)));
            period.putShort((short) Math.round(230 * Math.sin(2 * Math.PI * 587 * frame / rate)));
        }
        try (RandomAccessFile output = new RandomAccessFile(source, "rw")) {
            output.seek(44);
            for (int second = 0; second < seconds; second++) output.write(period.array());
        }
    }

    static String runTf(Instrumentation test, String listenSeconds, boolean allDsd,
                        String fullDsd, String firstHeadTimeoutSeconds, boolean expectEarlyFacts,
                        boolean finishShortest) throws Exception {
        if (finishShortest && fullDsd == null) fullDsd = "128";
        long listenMs = listenSeconds == null ? 0 : Math.multiplyExact(Long.parseLong(listenSeconds), 1000);
        require(listenSeconds == null || listenMs > 0, "tf_listen_seconds must be a positive whole number");
        Context target = test.getTargetContext();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        File clip = File.createTempFile("tf-listen-excerpt-", ".wav", target.getCacheDir());
        Activity activity = null;
        ServiceConnection connection = null;
        boolean boundOk = false;
        AtomicReference<PlaybackService> reference = new AtomicReference<>();
        try {
            LocalAudio audio = new LocalAudio(target.getContentResolver(), target.getCacheDir());
            Uri source = null;
            LocalAudio.PcmSource format = null;
            for (Uri candidate : TfReadChecks.authorizedWaves(target)) {
                LocalAudio.PcmSource value = audio.sourcePcm(candidate);
                if (value == null || (value.rate != 44100 && value.rate != 48000) || value.channels != 2) continue;
                double seconds = value.frames / (double) value.rate;
                boolean choose = finishShortest
                        ? value.frames > 0 && (format == null || seconds < format.frames / (double) format.rate)
                            && hasNonSilentProbe(target, candidate, clip, value.frames)
                        : seconds >= 768 && seconds <= 774 && (format == null || value.frames > format.frames);
                if (choose) {
                    source = candidate;
                    format = value;
                }
            }
            require(source != null, finishShortest ? "TF directory has no authorized non-silent stereo WAV"
                    : "TF directory has no authorized 770.86-second full-length stereo WAV");
            String name = TfReadChecks.documentName(source);
            long duration = format.frames * 1000 / format.rate;
            long full32 = LocalAudio.outputBytesFloor(format.frames, format.rate, format.rate * 32, format.channels, 24, 0);
            require(finishShortest || full32 > LocalAudio.MAX_RIFF_BYTES, "32× fixture must exceed ordinary high-rate RIFF capacity");
            LocalAudio.PcmSource excerpt = null;
            if (fullDsd == null) {
                TfReadChecks.copyWavSlice(target.getContentResolver(), source, clip, format.rate * 12L, format.rate * 2);
                excerpt = audio.sourcePcm(Uri.fromFile(clip));
                require(excerpt != null && excerpt.frames == format.rate * 2, "TF music excerpt length");
                require(nonSilent(clip), "TF music excerpt must contain nonzero original PCM");
            }

            activity = test.startActivitySync(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            CountDownLatch bound = new CountDownLatch(1);
            connection = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName id, IBinder binder) {
                    reference.set(((PlaybackService.LocalBinder) binder).service());
                    bound.countDown();
                }
                @Override public void onServiceDisconnected(ComponentName name) { reference.set(null); }
            };
            boundOk = target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE);
            require(boundOk && bound.await(5, TimeUnit.SECONDS), "bind TF playback service");
            PlaybackService service = reference.get();
            isolation.begin(test, service);
            final int sourceRate = format.rate;
            test.runOnMainSync(() -> {
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.setShuffle(false);
            });
            if (fullDsd != null) {
                long timeout = firstHeadTimeoutSeconds == null ? 2_400_000
                        : Math.multiplyExact(Long.parseLong(firstHeadTimeoutSeconds), 1000L);
                return checkFullTfDsd(test, service, source, name, format, Integer.parseInt(fullDsd),
                        listenMs == 0 ? 24_000 : listenMs, timeout, expectEarlyFacts, finishShortest)
                        + "\nTF_ISOLATION original queue, session and recent rows unchanged";
            }
            StringBuilder report = new StringBuilder("TF_LISTEN source=").append(name).append(" durationMs=")
                    .append(duration).append(" full32Bytes=").append(full32);
            JSONObject pcm = new JSONObject().put("pcmBackend", "cpu").put("outputBits", 24);
            for (int multiple : new int[]{16, 32}) {
                String preset = multiple == 16 ? "poly-sinc-short-mp" : "poly-sinc-short-2s";
                String[] allowed = NativeDsp.supportedPresetNamesForRates(sourceRate, sourceRate * multiple);
                if (!Arrays.asList(allowed).contains(preset)) preset = "poly-sinc-short-2s";
                final String chosen = preset;
                MusicLibrary.Track full = new MusicLibrary.Track("tf-full-" + multiple, source, name,
                        "", "", duration, sourceRate, format.bits, "audio/wav", null);
                long started = SystemClock.elapsedRealtime();
                test.runOnMainSync(() -> service.setQueue(Collections.singletonList(full), 0, chosen, multiple, pcm));
                PlaybackService.State first = await(test, service, s -> s.playing && s.presentedFrames > 0
                        && s.writtenFrames > 0 && !s.renderComplete, "TF real " + multiple + "× early AudioTrack");
                long firstMs = SystemClock.elapsedRealtime() - started;
                long firstHeadAt = SystemClock.elapsedRealtime();
                require(first.targetRate == sourceRate * multiple && first.monitorRate > 0
                        && first.monitorRate < first.targetRate && first.monitorRate % sourceRate == 0
                        && first.processingFacts.audioTrackRate == first.monitorRate
                        && first.monitorCacheBytes < LocalAudio.MAX_RIFF_BYTES, "native engine and bounded same-family monitor");
                require(listenMs < duration - first.positionMs, "TF listening window exceeds the remaining track duration");
                HeadObservation continuous = listenMs == 0 ? null : observe(test, service, first, firstHeadAt, listenMs);
                PlaybackService.State next = continuous != null ? continuous.last : await(test, service, s -> s.positionMs >= 1000
                        && s.presentedFrames > first.presentedFrames && !s.renderComplete, "TF real " + multiple + "× head advances");
                report.append("\nTF_PCM mode=").append(multiple).append("x engineHz=").append(first.targetRate)
                        .append(" androidPcmHz=").append(first.monitorRate).append(" firstHeadMs=").append(firstMs)
                        .append(" audioTrackHz=").append(first.processingFacts.audioTrackRate)
                        .append(" routeAdvertisedHz=").append(Arrays.toString(first.processingFacts.routeAdvertisedRates))
                        .append(" actualHalHz=unobserved")
                        .append(" engineBits=").append(first.engineBits).append(" monitorBits=").append(first.monitorBits)
                        .append(" sinkWritten=").append(next.writtenFrames).append(" sinkPresented=").append(next.presentedFrames)
                        .append(" cacheBytesAtCancel=").append(next.monitorCacheBytes).append(" complete=").append(next.renderComplete);
                if (continuous != null) {
                    report.append(" elapsedMs=").append(continuous.lastAt - firstHeadAt)
                            .append(" presentedDeltaFrames=").append(next.presentedFrames - first.presentedFrames)
                            .append(" presentedDeltaMs=").append(1000 * (next.presentedFrames - first.presentedFrames) / first.monitorRate)
                            .append(" maxNoProgressMs=").append(continuous.maxGap)
                            .append(" rebufferCount=").append(continuous.rebuffers)
                            .append(" rebufferMs=").append(continuous.rebufferMs);
                }
            }

            int[] dsdLevels = allDsd ? new int[]{64, 128, 256, 512, 1024} : new int[]{64, 128};
            for (int multiple : dsdLevels) {
                MusicLibrary.Track sample = new MusicLibrary.Track("tf-dsd-" + multiple, Uri.fromFile(clip),
                        "TF 原曲试听 " + multiple, "", "", 2000, sourceRate, excerpt.bits, "audio/wav", null);
                JSONObject mode = new JSONObject().put("dsdMultiple", multiple);
                long dsdStarted = SystemClock.elapsedRealtime();
                test.runOnMainSync(() -> service.setQueue(Collections.singletonList(sample), 0, "", 1, mode));
                long dsdTimeout = multiple >= 256 ? 120_000 : 20_000;
                PlaybackService.State played = await(test, service, s -> s.playing && s.writtenFrames > 0
                        && s.presentedFrames > 0 && s.track.id.equals(sample.id), "TF real DSD" + multiple + " PCM head", dsdTimeout);
                long prepareMs = SystemClock.elapsedRealtime() - dsdStarted;
                require(played.targetRate == sourceRate * multiple && played.monitorRate % sourceRate == 0
                        && played.monitorRate < played.targetRate && played.scanFrames == 0
                        && played.processingEvidence.contains("真实 DSD" + multiple), "TF DSD verified rate, no peak scan, listener PCM");
                report.append("\nTF_DSD mode=").append(multiple).append(" dsdHz=").append(played.targetRate)
                        .append(" androidPcmHz=").append(played.monitorRate).append(" scanned=").append(played.scanFrames)
                        .append(" prepareSeconds=").append(prepareMs / 1000.0)
                        .append(" framesWritten=").append(played.writtenFrames).append(" head=").append(played.presentedFrames);
                GrowingPcm diagnostics = allDsd ? activeStream(service) : null;
                if (!played.renderComplete) {
                    await(test, service, s -> s.renderComplete && s.track.id.equals(sample.id),
                            "TF DSD finishes rendering", dsdTimeout);
                }
                if (allDsd) appendDsdDiagnostics(report, diagnostics);
                await(test, service, s -> !s.playing && !s.preparing && s.message.equals("已停止"), "TF DSD excerpt plays to completion");
            }
            report.append("\n").append(checkTfAdreno(test, service, audio, clip, excerpt));
            return report.append("\nTF_ISOLATION original queue, session and recent rows unchanged").toString();
        } finally {
            try {
                if (reference.get() != null) isolation.restoreBeforeUnbind(test, reference.get());
            } finally {
                if (boundOk) target.unbindService(connection);
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                isolation.saveAndVerify();
            }
            clip.delete();
        }
    }

    private static String checkFullTfDsd(Instrumentation test, PlaybackService service, Uri source, String name,
                                         LocalAudio.PcmSource format, int multiple, long windowMs,
                                         long timeoutMs, boolean expectEarlyFacts, boolean finishShortest) throws Exception {
        require(multiple >= 64 && multiple <= 1024 && (multiple & (multiple - 1)) == 0 && timeoutMs > 0,
                "Invalid full-track DSD rate or startup timeout");
        long duration = format.frames * 1000 / format.rate;
        MusicLibrary.Track track = new MusicLibrary.Track("tf-full-dsd-" + multiple, source, name, "", "",
                duration, format.rate, format.bits, "audio/wav", null);
        JSONObject mode = new JSONObject().put("dsdMultiple", multiple);
        AtomicReference<PlaybackService.State> state = new AtomicReference<>();
        long started = SystemClock.elapsedRealtime();
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(track), 0, "", 1, mode));
        long firstGenerated = -1, firstProduced = 0, lastGenerationAt = -1, lastProduced = 0, nextStatus = started + 15_000;
        long now;
        PlaybackService.State first;
        do {
            test.runOnMainSync(() -> state.set(service.state()));
            first = state.get();
            now = SystemClock.elapsedRealtime();
            require(first.error.isEmpty(), "TF DSD playback preparation: " + first.error);
            if (first.renderedFrames > lastProduced) {
                lastProduced = first.renderedFrames;
                lastGenerationAt = now;
                if (firstGenerated < 0) {
                    firstGenerated = now;
                    firstProduced = lastProduced;
                }
            }
            if (first.playing && first.writtenFrames > 0 && first.presentedFrames > 0) break;
            if (now >= nextStatus) {
                android.os.Bundle progress = new android.os.Bundle();
                progress.putString("stream", "\nTF_DSD_FULL_PROGRESS mode=" + multiple + " elapsedMs=" + (now - started)
                        + " scannedFrames=" + first.scanFrames + " renderedFrames=" + first.renderedFrames + "\n");
                test.sendStatus(0, progress);
                nextStatus = now + 15_000;
            }
            require(now - started < timeoutMs, "TF DSD first head timeout: " + first.message
                    + " scanned=" + first.scanFrames + " rendered=" + first.renderedFrames);
            SystemClock.sleep(70);
        } while (true);
        require(first.targetRate == format.rate * multiple && first.dsdMultiple == multiple
                && first.monitorRate > 0 && first.monitorRate % format.rate == 0, "TF full DSD actual rates");
        require(finishShortest || windowMs < duration - first.positionMs, "TF listening window exceeds remaining track");
        boolean firstEngineVerified = false;
        String firstTaps = "";
        try {
            PlaybackService.ProcessingFacts initial = first.processingFacts;
            firstEngineVerified = initial.engineVerified;
            java.util.StringJoiner taps = new java.util.StringJoiner(",");
            for (PlaybackService.FilterStage stage : initial.stages) taps.add(Integer.toString(stage.tapsPerPhase));
            firstTaps = taps.toString();
            if (expectEarlyFacts) {
                require(!first.renderComplete && firstEngineVerified && initial.stages.size() == 2
                                && initial.stages.get(0).tapsPerPhase > 0 && initial.stages.get(1).tapsPerPhase > 0
                                && Double.isFinite(initial.peakGainDb) && !initial.usedGpu,
                        "TF first DSD head has both actual FIR stages and reference gain before EOF");
            }
        } catch (LinkageError legacy) {
            // The comparison runner can still measure an installed 0.3.1 APK.
            if (expectEarlyFacts) throw legacy;
        }
        long firstAt = now;
        HeadObservation observed = finishShortest
                ? observe(test, service, first, firstAt, duration + 30_000, true)
                : observe(test, service, first, firstAt, windowMs);
        if (finishShortest) {
            require(observed.completedAt > 0 && observed.last.renderComplete,
                    "TF DSD did not complete naturally before deadline");
            long unheardFrames = observed.last.renderedFrames - observed.last.presentedFrames;
            require(unheardFrames <= first.monitorRate / 4L && observed.completedAt - started >= duration - 250,
                    "TF DSD did not present the complete track: final sampled tail frames=" + unheardFrames);
        }
        long generatedAt = observed.lastProductionAt > firstAt ? observed.lastProductionAt : lastGenerationAt;
        long generatedFrames = observed.lastProductionAt > firstAt ? observed.last.renderedFrames : lastProduced;
        double speed = generatedAt > firstGenerated && firstGenerated >= 0
                ? 1000.0 * (generatedFrames - firstProduced) / ((generatedAt - firstGenerated) * first.monitorRate) : 0;
        return "TF_DSD_FULL source=" + name + " mode=" + multiple + " durationMs=" + duration
                + " dsdHz=" + first.targetRate + " monitorHz=" + first.monitorRate + " firstHeadMs=" + (firstAt - started)
                + " firstGeneratedMs=" + (firstGenerated < 0 ? -1 : firstGenerated - started)
                + " preparation=" + first.processingFacts.preparationReason
                + " recentGenerationRealtimeX=" + first.processingFacts.recentRealtimeX
                + " audioTrackHz=" + first.processingFacts.audioTrackRate + " actualHalHz=unobserved"
                + " scannedAtFirstHead=" + first.scanFrames + " renderedAtFirstHead=" + first.renderedFrames
                + " renderCompleteAtFirstHead=" + first.renderComplete + " firstEngineVerified=" + firstEngineVerified
                + " firstTaps=" + (firstTaps.isEmpty() ? "unreported" : firstTaps) + " elapsedMs=" + (observed.lastAt - firstAt)
                + " presentedDeltaFrames=" + (observed.last.presentedFrames - first.presentedFrames)
                + " maxNoProgressMs=" + observed.maxGap + " rebufferCount=" + observed.rebuffers
                + " rebufferMs=" + observed.rebufferMs + " observedGenerationRealtimeX=" + speed
                + (finishShortest ? " naturalEnd=true totalElapsedMs=" + (observed.completedAt - started)
                    + " firstHeadToEndMs=" + (observed.completedAt - firstAt)
                    + " finalSampledHeadFrames=" + observed.last.presentedFrames
                    + " totalRenderedFrames=" + observed.last.renderedFrames : "");
    }

    private static GrowingPcm activeStream(PlaybackService service) throws ReflectiveOperationException {
        Field active = PlaybackService.class.getDeclaredField("stream");
        active.setAccessible(true);
        return (GrowingPcm) active.get(service);
    }

    private static void appendDsdDiagnostics(StringBuilder report, GrowingPcm streamed) throws Exception {
        require(streamed != null && streamed.facts != null, "TF DSD completed render diagnostics");
        JSONObject facts = streamed.facts;
        JSONArray stages = facts.getJSONArray("stages");
        require(stages.length() == 2, "TF DSD expected two actual interpolator stages");
        double modulationMs = facts.getDouble("dsdMonitorModulationMs");
        double extractMs = facts.getDouble("dsdMonitorExtractMs");
        report.append(" nativeTotalMs=").append(facts.getDouble("dsdMonitorTotalMs"))
                .append(" sourceFirMs=").append(facts.getDouble("dsdMonitorSourceFirMs"))
                .append(" modulationMs=").append(modulationMs)
                .append(" extractMs=").append(extractMs)
                .append(" modulationAndExtractMs=").append(modulationMs + extractMs)
                .append(" otherMs=").append(facts.getDouble("dsdMonitorOtherMs"))
                .append(" tapsPerPhase=").append(stages.getJSONObject(0).getInt("tapsPerPhase"))
                .append(',').append(stages.getJSONObject(1).getInt("tapsPerPhase"))
                .append(" gainDb=").append(facts.getDouble("dsdMonitorGainDb"))
                .append(" extraAttenuationDb=").append(facts.getDouble("dsdMonitorExtraAttenuationDb"))
                .append(" triggeredBlocks=").append(facts.getLong("dsdMonitorTriggeredBlocks"))
                .append(" protectedBlocks=").append(facts.getLong("dsdMonitorProtectedBlocks"))
                .append(" protectedFrames=").append(facts.getLong("dsdMonitorProtectedSamples"))
                .append(" modulatorPeakLinear=").append(facts.getDouble("dsdMonitorModulatorPeakLinear"))
                .append(" targetPeakLinear=").append(facts.getDouble("dsdMonitorTargetPeakLinear"));
    }

    private static String checkTfAdreno(Instrumentation test, PlaybackService service, LocalAudio audio,
                                        File clip, LocalAudio.PcmSource excerpt) throws Exception {
        JSONObject capability = new JSONObject(NativeDsp.openClProbe());
        if (!capability.optBoolean("available")) {
            return "TF_ADRENO SKIP " + capability.optString("reason", "OpenCL unavailable");
        }
        final String preset = "poly-sinc-short-2s";
        final int engineRate = excerpt.rate * 32;
        MusicLibrary.Track sample = new MusicLibrary.Track("tf-pcm-adreno", Uri.fromFile(clip), "TF Adreno 试听",
                "", "", 2000, excerpt.rate, excerpt.bits, "audio/wav", null);
        JSONObject gpu = new JSONObject().put("pcmBackend", "adreno").put("outputBits", 24);
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(sample), 0, preset, 32, gpu));
        PlaybackService.State first = await(test, service, s -> s.playing && s.track.id.equals(sample.id)
                && s.writtenFrames > 0 && s.presentedFrames > 0, "TF Adreno production AudioTrack head");
        require(first.targetRate == engineRate && first.monitorRate > 0 && first.monitorBits == 24,
                "TF Adreno engine and actual system PCM");
        test.runOnMainSync(service::playPause);
        await(test, service, s -> s.paused && s.renderComplete, "TF Adreno monitor file completion");

        // Observe the buffer owned by the actual service, without adding test APIs to production.
        GrowingPcm streamed = activeStream(service);
        require(streamed != null && streamed.facts != null, "TF Adreno production render facts");
        JSONObject facts = streamed.facts;
        require("adreno".equals(facts.optString("requestedBackend")) && facts.optBoolean("usedGpu")
                        && facts.optLong("gpuDispatchBlocks") > 0 && facts.optInt("monitorRate") == first.monitorRate,
                "TF Adreno production did not dispatch GPU: " + facts.optString("gpuFallbackReason"));

        JSONObject cpu = new JSONObject().put("pcmBackend", "cpu").put("outputBits", 24);
        AtomicReference<File> cpuCache = new AtomicReference<>();
        try {
            LocalAudio.Rendered comparison = audio.renderStreaming(Uri.fromFile(clip), engineRate, preset, cpu,
                    0, buffer -> cpuCache.set(buffer.file));
            require(!comparison.facts.optBoolean("usedGpu")
                            && comparison.facts.optInt("monitorRate") == first.monitorRate
                            && comparison.facts.optInt("monitorBits") == first.monitorBits
                            && Arrays.equals(Files.readAllBytes(streamed.file.toPath()), Files.readAllBytes(comparison.wav.toPath())),
                    "TF Adreno and CPU streamed monitoring WAV differ");
            return "TF_ADRENO engineHz=" + engineRate + " androidPcmHz=" + first.monitorRate
                    + " monitorBits=" + first.monitorBits + " head=" + first.presentedFrames
                    + " gpuDispatchBlocks=" + facts.optLong("gpuDispatchBlocks") + " cpuGpuMonitorWavEqual=true";
        } finally {
            File temporary = cpuCache.get();
            if (temporary != null) temporary.delete();
            test.runOnMainSync(service::stop);
        }
    }

    private static HeadObservation observe(Instrumentation test, PlaybackService service,
                                           PlaybackService.State first, long firstAt, long windowMs) {
        return observe(test, service, first, firstAt, windowMs, false);
    }

    private static HeadObservation observe(Instrumentation test, PlaybackService service,
                                           PlaybackService.State first, long firstAt, long windowMs, boolean waitForEnd) {
        HeadObservation result = new HeadObservation(first, firstAt);
        long deadline = Math.addExact(firstAt, windowMs);
        Runnable sample = () -> {
            PlaybackService.State state = service.state();
            long now = SystemClock.elapsedRealtime();
            if (waitForEnd && state.track != null && result.track.equals(state.track.id)
                    && !state.playing && !state.preparing && "已停止".equals(state.message) && state.error.isEmpty()) {
                result.completedAt = now;
            } else {
                result.sample(state, now);
            }
        };
        test.runOnMainSync(() -> service.addListener(sample));
        try {
            do {
                test.runOnMainSync(sample);
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0 || result.completedAt > 0 || result.issue != null) break;
                SystemClock.sleep(Math.min(35, remaining));
            } while (true);
        } finally {
            test.runOnMainSync(() -> service.removeListener(sample));
        }
        require(result.issue == null, result.issue);
        require(result.last.presentedFrames > first.presentedFrames, "AudioTrack head never advanced");
        return result;
    }

    private static final class HeadObservation {
        final String track;
        final int rate;
        PlaybackService.State last;
        long lastAt, lastAdvanceAt, lastProductionAt, maxGap, rebufferMs, completedAt;
        int rebuffers;
        String issue;

        HeadObservation(PlaybackService.State first, long now) {
            track = first.track.id;
            rate = first.monitorRate;
            last = first;
            lastAt = lastAdvanceAt = now;
            rebuffers = first.buffering ? 1 : 0;
        }

        void sample(PlaybackService.State state, long now) {
            if (state.track == null || !track.equals(state.track.id) || state.monitorRate != rate
                    || !state.playing || !state.error.isEmpty() || state.presentedFrames < last.presentedFrames) {
                if (issue == null) issue = "AudioTrack changed during the listening window: " + state.message + " " + state.error;
                return;
            }
            maxGap = Math.max(maxGap, now - lastAdvanceAt);
            if (state.presentedFrames > last.presentedFrames) lastAdvanceAt = now;
            if (state.renderedFrames > last.renderedFrames) lastProductionAt = now;
            if (last.buffering) rebufferMs += now - lastAt;
            else if (state.buffering) rebuffers++;
            last = state;
            lastAt = now;
        }
    }

    private static boolean hasNonSilentProbe(Context target, Uri source, File probe, long frames) throws Exception {
        for (int quarter = 0; quarter < 4; quarter++) {
            long offset = frames * quarter / 4;
            TfReadChecks.copyWavSlice(target.getContentResolver(), source, probe, offset,
                    (int) Math.min(8192, frames - offset));
            if (nonSilent(probe)) return true;
        }
        return false;
    }

    private static boolean nonSilent(File clip) throws Exception {
        try (RandomAccessFile input = new RandomAccessFile(clip, "r")) {
            PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.read(input);
            input.seek(wave.offset);
            byte[] data = new byte[4096];
            for (int read; (read = input.read(data)) >= 0;) {
                for (int i = 0; i < read; i++) if (data[i] != 0) return true;
            }
            return false;
        }
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService service,
                                               Predicate<PlaybackService.State> rule, String action) {
        return await(test, service, rule, action, 20_000);
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService service,
                                               Predicate<PlaybackService.State> rule, String action, long timeoutMs) {
        AtomicReference<PlaybackService.State> state = new AtomicReference<>();
        long until = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            test.runOnMainSync(() -> state.set(service.state()));
            PlaybackService.State snapshot = state.get();
            require(snapshot.error.isEmpty(), action + ": " + snapshot.error);
            if (rule.test(snapshot)) return snapshot;
            SystemClock.sleep(35);
        } while (SystemClock.elapsedRealtime() < until);
        PlaybackService.State last = state.get();
        throw new AssertionError(action + ": rendered=" + last.renderedFrames + ", presented=" + last.presentedFrames
                + ", complete=" + last.renderComplete + ", position=" + last.positionMs + ", message=" + last.message);
    }

    private static MusicLibrary.Track track(File wave, int rate, long duration) {
        return new MusicLibrary.Track(wave.getName(), Uri.fromFile(wave), wave.getName(), "", "", duration,
                rate, 16, "audio/wav", null);
    }

    private static void writeSilence(File file, int rate, int frames) throws Exception {
        int bytes = frames * 4;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R','I','F','F'}).putInt(36 + bytes).put(new byte[]{'W','A','V','E'});
        header.put(new byte[]{'f','m','t',' '}).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(rate).putInt(rate * 4).putShort((short) 4).putShort((short) 16);
        header.put(new byte[]{'d','a','t','a'}).putInt(bytes);
        try (RandomAccessFile output = new RandomAccessFile(file, "rw")) {
            output.write(header.array());
            output.setLength(44L + bytes);
        }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
