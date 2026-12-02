package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Intent;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.hardware.usb.UsbDevice;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.WindowManager;
import android.view.KeyEvent;
import android.view.InputDevice;

import org.json.JSONObject;

import java.io.IOException;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class DsdStreamingChecks {
    private static final float USB_GAIN = (float) Math.pow(10, -42.0 / 20.0);

    static String run(Instrumentation test, Bundle args) throws Exception {
        String cpu = args.getString("dsd_stream_sdm_cpu_pair", "");
        String history = args.getString("dsd_stream_sdm_history", "");
        if (cpu.isEmpty() && history.isEmpty()) return runConfigured(test, args);
        require(history.isEmpty() || "ring".equals(history) || "shift".equals(history), "SDM history expects ring or shift");
        try {
            if ("trace".equals(cpu)) NativeDsdStream.configureCpuProbe(true, -1, -1);
            else if ("auto".equals(cpu)) NativeDsdStream.configureCpuProbe(true, -2, -2);
            else if (!cpu.isEmpty()) {
                require(cpu.matches("[0-9]{1,3},[0-9]{1,3}"), "SDM CPU probe expects trace, auto or two CPU ids");
                String[] pair = cpu.split(",");
                NativeDsdStream.configureCpuProbe(true, Integer.parseInt(pair[0]), Integer.parseInt(pair[1]));
            }
            NativeDsdStream.configureRingHistoryProbe("ring".equals(history));
            return runConfigured(test, args);
        } finally {
            NativeDsdStream.configureCpuProbe(false, -1, -1);
            NativeDsdStream.configureRingHistoryProbe(false);
        }
    }

    private static String runConfigured(Instrumentation test, Bundle args) throws Exception {
        Context context = test.getTargetContext();
        String mode = args.getString("dsd_stream_live", "smoke");
        int level = Integer.parseInt(args.getString("dsd_stream_level", "1024"));
        require(LocalAudio.supportsDsd64Conversion(level), "DSD level must be 128/256/512/1024");
        long limit = 1000 * Long.parseLong(args.getString("dsd_stream_timeout_seconds", "900"));
        require(limit >= 10000 && limit <= 7200000, "timeout must be between 10 and 7200 seconds");
        Uri uri = fixture(context, args);
        LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        LocalAudio.DsdSource dsf = audio.sourceDsd(uri);
        require(dsf != null && dsf.level == 64 && dsf.channels == 2 && "DSF".equalsIgnoreCase(dsf.format),
                "authorized source must be a seekable two-channel DSD64 DSF");
        long duration = 1000L * dsf.frames / dsf.dsdRate;
        require(duration >= 9000, "need at least nine seconds of source material");
        if ("ab".equals(mode)) return DsdStreamingAbChecks.run(test, args, uri, dsf, level);
        if ("producer".equals(mode) || "compare".equals(mode))
            return DsdStreamingDigitalChecks.run(test, args, uri, dsf, level, "compare".equals(mode));
        String[] backends;
        switch (mode) {
            case "cpu": backends = new String[]{"cpu"}; break;
            case "auto": backends = new String[]{"auto"}; break;
            case "controls":
            case "adreno": backends = new String[]{"adreno"}; break;
            case "both": backends = new String[]{"cpu", "adreno"}; break;
            case "smoke": backends = new String[]{"cpu", "adreno"}; break;
            default: throw new AssertionError("mode must be smoke/cpu/adreno/auto/both/producer/compare/ab/controls");
        }
        boolean disconnect = "1".equals(args.getString("dsd_stream_disconnect"));
        boolean requireHot = "1".equals(args.getString("dsd_stream_require_hot"));
        String screenMode = args.getString("dsd_stream_screen",
                "1".equals(args.getString("dsd_stream_foreground")) ? "lit" : "observe");
        require("observe".equals(screenMode) || "lit".equals(screenMode) || "sleep".equals(screenMode),
                "screen mode must be observe/lit/sleep");
        boolean foreground = !"observe".equals(screenMode);
        boolean sleep = "sleep".equals(screenMode);
        long sleepAfter = 1000 * Long.parseLong(args.getString("dsd_stream_sleep_after_seconds", "30"));
        require(!sleep || backends.length == 1 && !"controls".equals(mode) && sleepAfter >= 0
                && sleepAfter + 1000 < duration, "sleep case needs one backend and sufficient time before the track ends");
        String execution = args.getString("dsd_stream_execution", "auto");
        require("auto".equals(execution) || "reference".equals(execution),
                "normal playback execution must be auto/reference");
        require(!requireHot || duration >= 180000 && !disconnect, "thermal-tail gate needs at least three minutes and natural completion");
        require(!disconnect || backends.length == 1, "disconnect is only supported for one backend");
        if ("smoke".equals(mode)) require(duration <= 12000, "smoke mode uses a ten-second fixture");
        String transport = args.getString("dsd_stream_transport", "usb");
        require("usb".equals(transport) || "shared".equals(transport), "transport must be usb/shared");
        boolean shared = "shared".equals(transport);
        require(!shared || !disconnect && !"controls".equals(mode), "shared cannot run USB controls or detach");
        require(!shared || "1".equals(args.getString("dsd_stream_shared_confirm")),
                "confirm the already-configured Android media volume and safe output route");
        UsbDevice dac = shared ? null : DsdSource1024Checks.authorizedDcElite(context);
        String caseId = "dsd-stream-check-" + UUID.randomUUID();
        MusicLibrary.Track track = new MusicLibrary.Track(caseId, uri, "DSD64 流式验收", "", "", duration,
                dsf.pcmRate, 1, "audio/dsf", null, "", 0, 0, false, dsf.dsdRate, dsf.level);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        SharedPreferences usbPrefs = context.getSharedPreferences("rlplayer_usb_output", Context.MODE_PRIVATE);
        Map<String, ?> usbBefore = null;
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service());
                connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { service.set(null); }
        };
        boolean bound = false, diagnostic = false;
        MainActivity displayed = null;
        Receipt receipt = Receipt.open(context, args.getString("dsd_stream_receipt", ""));
        try {
            if (receipt != null) publish(test, receipt, "DSD_STREAM_RECEIPT " + receipt.file.getAbsolutePath(), true);
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(8, TimeUnit.SECONDS), "bound the normal playback service");
            PlaybackService player = service.get();
            PlaybackService.State original = StudioListenChecks.read(test, player);
            require(!original.playing && !original.preparing, "pause or stop the original session before instrumentation");
            usbBefore = usbPrefs.getAll();
            isolation.begin(test, player);
            diagnostic = true;
            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                player.setQueue(Collections.emptyList(), 0, "", 1, new JSONObject());
                player.setUsbExclusive(dac);
                if (!shared) player.setUsbExclusiveVolume(USB_GAIN);
            });
            if (foreground) {
                displayed = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
                MainActivity activity = displayed;
                if (!sleep) test.runOnMainSync(() -> {
                    activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    activity.getWindow().getDecorView().setKeepScreenOn(true);
                });
                long visibility = SystemClock.elapsedRealtime() + 8000;
                PowerManager screenPower = context.getSystemService(PowerManager.class);
                while ((!StudioListenChecks.activityIsBound(test, activity) || !windowFocused(test, activity)
                        || !screenPower.isInteractive()) && SystemClock.elapsedRealtime() < visibility) SystemClock.sleep(50);
                require(StudioListenChecks.activityIsBound(test, activity) && windowFocused(test, activity)
                                && screenPower.isInteractive(),
                        "normal MainActivity is visible and bound to the same player");
            }
            StringBuilder output = new StringBuilder(String.format(Locale.ROOT,
                    "DSD_STREAM_SOURCE id=%s sourceHz=%d sourceDsdFrames=%d durationMs=%d selectedLevel=%d transport=%s",
                    caseId, dsf.dsdRate, dsf.frames, duration, level, transport));
            output.append(shared ? " systemVolumeUnchanged=true" : " usbGainDb=-42");
            output.append(" foregroundRequested=").append(foreground).append(" screenMode=").append(screenMode)
                    .append(" requestedSdmExecution=").append(execution).append(" ").append(processScheduling());
            publish(test, receipt, output.toString(), true);
            if ("controls".equals(mode)) {
                String result = DsdStreamingControlsChecks.run(test, player, track, execution, Math.min(limit, 30000));
                publish(test, receipt, result, true);
                return output + "\n" + result;
            }
            for (String backend : backends) {
                String result = play(test, player, track, dsf, level, backend, execution, limit, disconnect,
                        requireHot, displayed, screenMode, sleepAfter, receipt, shared,
                        "1".equals(args.getString("dsd_stream_require_auto_gpu")));
                publish(test, receipt, result, true);
                output.append("\n").append(result);
            }
            return output.toString();
        } catch (Exception | AssertionError failure) {
            if (receipt != null) {
                try { receipt.write("DSD_STREAM_FAILED " + failure, true); }
                catch (IOException writeFailure) { failure.addSuppressed(writeFailure); }
            }
            throw failure;
        } finally {
            try {
                if (diagnostic && service.get() != null) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                try {
                    if (displayed != null) {
                        MainActivity activity = displayed;
                        test.runOnMainSync(activity::finish);
                    }
                    if (bound) context.unbindService(connection);
                    test.waitForIdleSync();
                    if (diagnostic) isolation.saveAndVerify();
                    if (usbBefore != null) require(usbBefore.equals(usbPrefs.getAll()), "restored all persisted USB policies");
                    if (receipt != null) receipt.write("DSD_STREAM_CLEANUP restored=" + diagnostic, true);
                } finally {
                    if (receipt != null) receipt.close();
                }
            }
        }
    }

    static Uri fixture(Context context, Bundle args) throws Exception {
        String external = args.getString("dsd_stream_uri", "");
        if (!external.isEmpty()) {
            Uri declared = Uri.parse(external);
            if (!"content".equals(declared.getScheme())) throw new IOException("test URI must use authorized SAF");
            return declared;
        }
        String document = args.getString("dsd_stream_document", "");
        if (document.isEmpty()) return DsdSource1024Checks.tfFixture(context);
        for (UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            Uri tree = permission.getUri();
            if (!permission.isReadPermission() || !DocumentsContract.isTreeUri(tree)
                    || !"com.android.externalstorage.documents".equals(tree.getAuthority())) continue;
            String root = DocumentsContract.getTreeDocumentId(tree);
            if (document.startsWith(root.endsWith(":") ? root : root + "/"))
                return DocumentsContract.buildDocumentUriUsingTree(tree, document);
        }
        throw new IOException("no retained SAF grant for the requested source document");
    }

    private static String play(Instrumentation test, PlaybackService player, MusicLibrary.Track track,
                               LocalAudio.DsdSource source, int level, String backend, String execution, long timeout,
                               boolean disconnect, boolean requireHot, MainActivity foreground,
                               String screenMode, long sleepAfter, Receipt receipt, boolean shared, boolean requireAutoGpu) throws Exception {
        JSONObject settings = new JSONObject().put("dsdMultiple", level).put("pcmBackend", backend)
                .put("sdmExecution", execution);
        Field streamField = PlaybackService.class.getDeclaredField("stream");
        streamField.setAccessible(true);
        FirstMusic firstMusic = new FirstMusic();
        AtomicReference<GrowingPcm> stream = new AtomicReference<>();
        ArrayDeque<TailSample> hotTail = new ArrayDeque<>();
        PowerManager power = test.getTargetContext().getSystemService(PowerManager.class);
        boolean lit = "lit".equals(screenMode), sleep = "sleep".equals(screenMode);
        boolean initiallyInteractive = power.isInteractive();
        publish(test, receipt, "DSD_STREAM_RUN_START requested=" + backend + " execution=" + execution
                + " transport=" + (shared ? "shared" : "usb") + " screenMode=" + screenMode + " isInteractive=" + initiallyInteractive
                + (foreground == null ? "" : " foregroundWindowFocused=" + windowFocused(test, foreground))
                + " " + processScheduling(), true);
        int thermalAtStart = thermalStatus(power), maxThermal = thermalAtStart;
        long start = SystemClock.elapsedRealtime();
        test.runOnMainSync(() -> player.setQueue(Collections.singletonList(track), 0, "", 1, settings));
        long firstTransfer = -1, firstMusicOnsetUsbMs = -1, firstMusicUsbMs = -1, lastProgress = start, maxWallGap = 0, nextReport = start;
        long lastHead = 0, maxBacklog = 0, maxCacheBytes = 0, maxSessions = 0, maxUnderruns = 0;
        long maxMonitorUnderruns = 0, maxProduced = 0, lastPosition = 0, maxPosition = 0;
        int rebuffers = 0, headResets = 0, positionResets = 0, progressGaps = 0, bufferedOutputGaps = 0;
        boolean rebuffering = false;
        int foregroundFocusLostSamples = 0, nonInteractiveSamples = 0;
        long sleepIssuedAt = -1, nonInteractiveAt = -1;
        boolean previousInteractive = initiallyInteractive;
        PlaybackService.State first = null, lastActive = null;
        while (SystemClock.elapsedRealtime() - start < timeout) {
            PlaybackService.State now = StudioListenChecks.read(test, player);
            PlaybackService.ProcessingFacts facts = now.processingFacts;
            long time = SystemClock.elapsedRealtime();
            long head = shared ? now.presentedFrames : facts.usbCompletedFrames;
            long backlog = facts.bufferedMonitorFrames;
            maxBacklog = Math.max(maxBacklog, backlog);
            maxCacheBytes = Math.max(maxCacheBytes, now.monitorCacheBytes);
            maxSessions = Math.max(maxSessions, facts.usbSessionStarts);
            maxUnderruns = Math.max(maxUnderruns, facts.usbUnderruns);
            maxMonitorUnderruns = Math.max(maxMonitorUnderruns, facts.monitorUnderruns);
            maxProduced = Math.max(maxProduced, facts.producedDsdFrames);
            if (!now.error.isEmpty() && (!disconnect || first == null))
                throw new AssertionError(backend + " failed: " + now.error);
            if (stream.get() == null && facts.streamingDsd) test.runOnMainSync(() -> {
                try { stream.set((GrowingPcm) streamField.get(player)); }
                catch (IllegalAccessException inaccessible) { throw new AssertionError(inaccessible); }
            });
            GrowingPcm pcm = stream.get();
            if (pcm != null && firstMusic.needsProbe(now.renderedFrames))
                firstMusic.probe(pcm, time - start);
            if (firstMusicOnsetUsbMs < 0 && firstMusic.startFrame >= 0 && head > firstMusic.startFrame)
                firstMusicOnsetUsbMs = time - start;
            if (firstMusicUsbMs < 0 && firstMusic.frame >= 0 && head > firstMusic.frame)
                firstMusicUsbMs = time - start;
            if (head > lastHead) {
                if (first == null) {
                    first = now;
                    firstTransfer = time - start;
                    lastProgress = time;
                    require(facts.streamingDsd, "normal playback used the progressive DSD engine");
                    if (receipt != null) publish(test, receipt, (shared ? "DSD_STREAM_FIRST_AUDIOTRACK" : "DSD_STREAM_FIRST_USB") + " wallMs=" + firstTransfer
                            + " completedFrames=" + head + " isInteractive=" + power.isInteractive(), true);
                    if (disconnect) publish(test, receipt, "DSD_STREAM_DISCONNECT_READY: unplug the authorized DAC now", true);
                }
                long gap = time - lastProgress;
                if (gap >= 250) {
                    progressGaps++;
                    if (shared && !now.buffering && facts.audioTrackRate > 0 && backlog >= facts.audioTrackRate)
                        bufferedOutputGaps++;
                }
                maxWallGap = Math.max(maxWallGap, gap);
                lastProgress = time;
            }
            if (first != null && (now.playing || now.preparing || (now.buffering && now.error.isEmpty()))) {
                if (head < lastHead) headResets++;
                if (now.positionMs + 20 < lastPosition) positionResets++;
                if (now.buffering != rebuffering) {
                    if (now.buffering) rebuffers++;
                    if (receipt != null) publish(test, receipt, "DSD_STREAM_BUFFERING_CHANGE wallMs=" + (time - start)
                            + " buffering=" + now.buffering + (shared ? " audioTrackPresented=" : " usbCompleted=") + head
                            + " isInteractive=" + power.isInteractive(), true);
                }
                rebuffering = now.buffering;
                lastHead = head;
                lastPosition = now.positionMs;
                maxPosition = Math.max(maxPosition, lastPosition);
            }
            if (now.playing && head > 0) {
                require(now.track != null && now.track.id.equals(track.id) && now.targetRate == source.dsdRate / 64 * level,
                        "played the selected source at the specified DSD engine rate");
                if (shared) {
                    require(!facts.usbExclusive && !facts.usbSessionActive && !facts.usbNativeDsdActive
                            && facts.audioTrackRate > 0 && facts.audioTrackRate == now.monitorRate,
                            "real Android AudioTrack presented PCM at the configured monitor rate");
                    lastActive = now;
                } else {
                    require(facts.audioTrackRate == 0 && facts.usbExclusive && !facts.usbNativeDsdActive,
                            "used USB PCM exclusive transport");
                    if (facts.usbSessionActive) lastActive = now;
                }
            }
            if (sleep && sleepIssuedAt < 0 && firstTransfer >= 0 && time - start - firstTransfer >= sleepAfter) {
                require(power.isInteractive(), "screen was already noninteractive before KEYCODE_SLEEP");
                sleepIssuedAt = time - start;
                publish(test, receipt, "DSD_STREAM_SLEEP_REQUEST wallMs=" + sleepIssuedAt + " isInteractiveBefore=true", true);
                require(sendSleepKey(test), "could not deliver KEYCODE_SLEEP");
            }
            if (time >= nextReport) {
                boolean interactive = power.isInteractive();
                if (!interactive) {
                    nonInteractiveSamples++;
                    if (nonInteractiveAt < 0) nonInteractiveAt = time - start;
                }
                if (interactive != previousInteractive) {
                    publish(test, receipt, "DSD_STREAM_DISPLAY_CHANGED wallMs=" + (time - start)
                            + " isInteractive=" + interactive + " " + processScheduling(), true);
                    previousInteractive = interactive;
                }
                maxThermal = Math.max(maxThermal, thermalStatus(power));
                boolean focused = foreground != null && windowFocused(test, foreground);
                if (foreground != null && !focused) foregroundFocusLostSamples++;
                JSONObject stageFacts = pcm == null ? null : pcm.reportedFacts();
                String fallbackScope = pcm == null ? "pending" : pcm.done ? "final" : "initial";
                String stageScope = stageFacts == null ? fallbackScope : stageFacts.optString("scope", fallbackScope);
                publish(test, receipt, String.format(Locale.ROOT,
                        "DSD_STREAM_PROGRESS backend=%s wallMs=%d positionMs=%d %s=%d producedPcm=%d producedDsd=%d buffered=%d bufferLimit=%d cacheBytes=%d gpuBlocks=%d fallback=%s usbStarts=%d usbUnderruns=%d rebufferEvents=%d state=%s",
                        backend, time - start, now.positionMs, shared ? "androidPresented" : "usbCompleted", head, now.renderedFrames, facts.producedDsdFrames,
                        backlog, facts.bufferCapacityFrames, now.monitorCacheBytes, facts.gpuDispatchBlocks,
                        facts.streamGpuFallback, facts.usbSessionStarts, facts.usbUnderruns, rebuffers, now.message)
                        + " " + stages(stageFacts, stageScope)
                        + " isInteractive=" + interactive + " wakeLockHeld=" + player.holdsPlaybackWakeLock()
                        + (shared ? " transport=shared audioTrackPresented=" + head + " audioTrackRate="
                            + facts.audioTrackRate + " routeType=" + facts.androidRouteType + " monitorUnderruns="
                            + facts.monitorUnderruns + " bufferedOutputGaps=" + bufferedOutputGaps : "")
                        + (foreground == null ? "" : " foregroundWindowFocused=" + focused), false);
                if (first != null) {
                    hotTail.addLast(new TailSample(time, head, facts.producedDsdFrames, rebuffers, progressGaps, maxSessions,
                            maxUnderruns, maxMonitorUnderruns, headResets, positionResets));
                    while (hotTail.size() > 1 && hotTail.getFirst().at < time - 61000) hotTail.removeFirst();
                }
                nextReport = time + 1000;
            }
            if (first != null && !now.playing && !now.preparing && (!now.paused && !now.buffering || disconnect)) {
                require(lastActive != null, "expected active transport evidence before stop");
                PlaybackService.ProcessingFacts tail = now.lastStreamFacts != null ? now.lastStreamFacts
                        : lastActive.processingFacts;
                if (disconnect) {
                    require(!now.error.isEmpty() && !facts.usbSessionActive && facts.audioTrackRate == 0,
                            "hot unplug must stop the USB session without Android fallback");
                    return "DSD_STREAM_DISCONNECTED firstUsbMs=" + firstTransfer + " lastUsbFrames="
                            + tail.usbCompletedFrames + " error=" + now.error;
                }
                require("已停止".equals(now.message) && now.repeat == PlaybackService.REPEAT_OFF
                        && now.queue.size() == 1 && now.error.isEmpty(), "single track naturally stopped");
                require(maxPosition >= track.durationMs - 600, "transport reached the tail");
                JSONObject stats = shared ? new JSONObject() : new JSONObject(tail.usbStats);
                if (!shared) require(stats.optBoolean("clockVerified") && stats.optInt("clockRate") == lastActive.monitorRate
                        && Math.abs(tail.usbGain - USB_GAIN) < .00001,
                        "read back actual PCM clock and used the diagnostic −42 dB attenuation");
                require(firstMusic.frame >= 0 && firstMusicUsbMs >= 0, "passed the first pre-gain −70 dBFS RMS window to the sink");
                require(!"cpu".equals(backend) || (!tail.usedGpu && tail.gpuDispatchBlocks == 0),
                        "CPU control did not use GPU");
                if ("auto".equals(backend)) {
                    require("auto".equals(tail.requestedBackend), "normal service requested automatic acceleration");
                    if (!shared) require(!tail.usedGpu && tail.gpuDispatchBlocks == 0,
                            "USB auto must stay on CPU");
                    if (requireAutoGpu)
                        require(shared && tail.usedGpu && tail.gpuDispatchBlocks > 0
                                        && lastActive.processingFacts.androidRouteType == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                                "automatic built-in monitor did not complete any GPU interpolation blocks");
                }
                long expectedDsd = Math.multiplyExact(source.frames, level / 64);
                require(tail.firstOutputSourceDsdFrames > 0 && tail.firstOutputSourceDsdFrames < source.frames,
                        "real PCM was ready before the producer read the full source");
                require(tail.producedDsdFrames == expectedDsd, "generated the true complete DSD payload");
                long expectedPcm = (Math.multiplyExact(source.frames, lastActive.monitorRate) + source.dsdRate - 1) / source.dsdRate;
                long finalPcm = tail.completedMonitorFrames;
                boolean counterExact = Math.abs(finalPcm - expectedPcm) <= 1;
                long overflow = Math.max(0, maxBacklog - tail.bufferCapacityFrames);
                long maxRingBytes = Math.addExact(44, Math.multiplyExact(tail.bufferCapacityFrames, 2L * lastActive.monitorBits / 8));
                require(tail.bufferCapacityFrames > 0 && overflow == 0 && maxCacheBytes <= maxRingBytes
                        && firstMusic.maxObservedFileBytes <= maxRingBytes, "PCM queue and backing file remained bounded");
                double sinkRealtime = expectedPcm * 1000.0 / lastActive.monitorRate / Math.max(1, time - start - firstTransfer);
                boolean nearRealtime = sinkRealtime >= .98 && sinkRealtime <= 1.02;
                long drains = shared ? 0 : stats.getLong("outputQueueDrainsWhileFeeding");
                boolean nativeTransportClean = shared || now.lastStreamFacts != null && drains == 0
                        && stats.getLong("errors") == 0;
                boolean stable = nativeTransportClean && (!shared || nearRealtime)
                        && rebuffers == 0 && maxUnderruns == 0 && maxMonitorUnderruns == 0
                        && headResets == 0 && positionResets == 0 && maxSessions == (shared ? 0 : 1) && progressGaps == 0 && counterExact;
                TailSample baseline = hotTail.peekFirst();
                long tailMs = baseline == null ? 0 : time - baseline.at;
                double hotUsbRealtime = tailMs <= 0 ? 0
                        : (finalPcm - baseline.head) * 1000.0 / lastActive.monitorRate / tailMs;
                double hotProducerRealtime = tailMs <= 0 ? 0
                        : (tail.producedDsdFrames - baseline.dsd) * 1000.0 / lastActive.targetRate / tailMs;
                boolean hotObserved = time - start - firstTransfer >= 180000 && tailMs >= 59000;
                boolean hotStable = nativeTransportClean && hotObserved && counterExact && now.lastStreamFacts != null
                        && hotUsbRealtime >= .98 && rebuffers == baseline.rebuffers
                        && progressGaps == baseline.progressGaps && maxSessions == baseline.sessions
                        && maxUnderruns == baseline.usbUnderruns && maxMonitorUnderruns == baseline.monitorUnderruns
                        && headResets == baseline.headResets && positionResets == baseline.positionResets;
                String result = String.format(Locale.ROOT,
                        "DSD_STREAM_RESULT requested=%s naturalEnd=true stable=%s elapsedMs=%d firstPcmMs=%d sourceDsdFramesAtFirstPcm=%d nativeTranscodeMs=%.3f nativeExtractMs=%.3f firstObservedUsbMs=%d sinkFirstTransportMs=%d musicRmsWindowMs=10 musicThresholdDbfsBeforeUsbGain=-70 firstMusicWindowStartFrame=%d firstMusicThresholdReachedFrame=%d firstMusicProducedObservedMs=%d firstMusicOnsetUsbObservedMs=%d firstMusicUsbObservedMs=%d expectedUsbFrames=%d finalUsbFrames=%d counterExact=%s counterBoundary=%s maxProgressGapMs=%d progressGaps250ms=%d rebufferEvents=%d usbStarts=%d headResets=%d positionResets=%d usbUnderruns=%d monitorUnderruns=%d maxBacklogFrames=%d bufferCapacityFrames=%d maxBlockOverCapacity=%d maxCacheBytes=%d observedRingBytes=%d targetHz=%d producedDsdFrames=%d maxSampledDsdFrames=%d usbClockHz=%d usbBits=%d actualGpu=%s gpuBlocks=%d fallback=%s usbStats=%s",
                        backend, stable, time - start, tail.firstPcmBlockMs, tail.firstOutputSourceDsdFrames, tail.dsdTranscodeMs,
                        tail.dsdExtractMs, firstTransfer, tail.firstTransportMs,
                        firstMusic.startFrame,
                        firstMusic.frame, firstMusic.producedAt, firstMusicOnsetUsbMs, firstMusicUsbMs, expectedPcm, finalPcm, counterExact,
                        now.lastStreamFacts != null ? "service-tail" : "last-visible-before-stop",
                        maxWallGap, progressGaps, rebuffers, maxSessions, headResets, positionResets, maxUnderruns,
                        maxMonitorUnderruns, maxBacklog, tail.bufferCapacityFrames, overflow, maxCacheBytes, firstMusic.maxObservedFileBytes,
                        lastActive.targetRate, tail.producedDsdFrames, maxProduced, stats.optInt("clockRate"),
                        lastActive.monitorBits, tail.usedGpu, tail.gpuDispatchBlocks, tail.streamGpuFallback, stats)
                        + " " + firstMusic.evidence()
                        + " " + stages(pcm == null ? null : pcm.reportedFacts(), "final")
                        + String.format(Locale.ROOT, " hotObserved=%s hotStable=%s hotTailWallMs=%d hotTailUsbRealtimeX=%.5f hotTailDsdPublishedRealtimeX=%.5f",
                                hotObserved, hotStable, tailMs, hotUsbRealtime, hotProducerRealtime);
                if (!shared) result += " outputQueueDrainsWhileFeeding=" + drains;
                result += " thermalStart=" + thermalAtStart + " thermalMax=" + maxThermal
                        + " thermalEnd=" + thermalStatus(power)
                        + " foregroundFocusLostSamples=" + foregroundFocusLostSamples
                        + " screenMode=" + screenMode + " interactiveStart=" + initiallyInteractive
                        + " interactiveEnd=" + power.isInteractive() + " nonInteractiveSamples=" + nonInteractiveSamples
                        + " screenSleepRequestedMs=" + sleepIssuedAt + " screenNonInteractiveObservedMs=" + nonInteractiveAt
                        + " " + processScheduling();
                if (shared) {
                    result = result.replace("firstObservedUsbMs=", "firstObservedAudioTrackMs=")
                            .replace("firstMusicOnsetUsbObservedMs=", "firstMusicOnsetAudioTrackObservedMs=")
                            .replace("firstMusicUsbObservedMs=", "firstMusicAudioTrackObservedMs=")
                            .replace("expectedUsbFrames=", "expectedAudioTrackFrames=")
                            .replace("finalUsbFrames=", "finalAudioTrackFrames=")
                            .replace("usbClockHz=0 usbBits=", "audioTrackRate=" + lastActive.processingFacts.audioTrackRate + " monitorBits=")
                            .replace("hotTailUsbRealtimeX=", "hotTailAudioTrackRealtimeX=")
                            + String.format(Locale.ROOT, " transport=shared clockScope=AudioTrackConfigured routeType=%d sinkRealtimeX=%.5f bufferedOutputGaps=%d",
                                    lastActive.processingFacts.androidRouteType, sinkRealtime, bufferedOutputGaps);
                }
                if (lit && (foregroundFocusLostSamples > 0 || nonInteractiveSamples > 0 || !power.isInteractive())) {
                    publish(test, receipt, result, true);
                    throw new AssertionError("the lit foreground run lost window focus or interactive display");
                }
                if (sleep && (sleepIssuedAt < 0 || nonInteractiveAt < sleepIssuedAt || power.isInteractive())) {
                    publish(test, receipt, result, true);
                    throw new AssertionError("the sleep run did not remain noninteractive after the requested key event");
                }
                if (requireHot && (!hotStable || !stable)) {
                    publish(test, receipt, result, true);
                    throw new AssertionError("the final minute did not meet the sustained transport gate");
                }
                return result;
            }
            SystemClock.sleep(25);
        }
        throw new AssertionError("DSD streaming deadline backend=" + backend + " firstTransferMs=" + firstTransfer + " transport=" + (shared ? "shared" : "usb"));
    }

    private static final class TailSample {
        final long at, head, dsd, sessions, usbUnderruns, monitorUnderruns;
        final int rebuffers, progressGaps, headResets, positionResets;
        TailSample(long at, long head, long dsd, int rebuffers, int progressGaps, long sessions, long usbUnderruns,
                   long monitorUnderruns, int headResets, int positionResets) {
            this.at = at;
            this.head = head;
            this.dsd = dsd;
            this.rebuffers = rebuffers;
            this.progressGaps = progressGaps;
            this.sessions = sessions;
            this.usbUnderruns = usbUnderruns;
            this.monitorUnderruns = monitorUnderruns;
            this.headResets = headResets;
            this.positionResets = positionResets;
        }
    }

    static String stages(JSONObject facts, String scope) {
        if (facts == null) return "stageScope=pending";
        long source = facts.optLong("gpuSourceBlocks");
        long interpolation = facts.optLong("gpuInterpolationBlocks");
        long modulation = facts.optLong("gpuModulationBlocks");
        long monitor = facts.optLong("gpuMonitorBlocks");
        String interpolationCpu = facts.optLong("cpuNeonInterpolationSamples") > 0 ? "cpu-neon" : "cpu";
        return "stageScope=" + scope
                + (facts.has("dsdWorkerCoreTargets") ? " dsdWorkerCoreTargets=" + facts.optString("dsdWorkerCoreTargets")
                    + " dsdMonitorFused=" + facts.optBoolean("dsdMonitorFused") : "")
                + (facts.has("cpuInterpolationOverlap") ? " cpuInterpolationOverlap=" + facts.optBoolean("cpuInterpolationOverlap") : "")
                + " sdmRingHistorySamples=" + facts.optLong("sdmRingHistorySamples")
                + (facts.has("sdmCpuProbe") ? " sdmProbeCores=" + facts.optString("sdmProbeCores")
                    + " sdmCpuProbe=" + facts.optString("sdmCpuProbe") : "")
                + " requestedSdmExecution=" + metric(facts, "requestedSdmExecution")
                + " sdmExecution=" + metric(facts, "sdmExecution")
                + " sdmExecutionFallback=" + metric(facts, "sdmExecutionFallback")
                + " sdmTransposedSamples=" + metric(facts, "sdmTransposedSamples")
                + " overlappedInterpolationBlocks=" + metric(facts, "overlappedInterpolationBlocks")
                + " conversionBackend=" + backend(source + interpolation + modulation, "cpu")
                + " monitorBackend=" + backend(monitor, "cpu")
                + " sourceBackend=" + backend(source, "cpu")
                + " interpolationBackend=" + backend(interpolation, interpolationCpu)
                + " modulationBackend=" + backend(modulation, "cpu")
                + " gpuConversionBlocks=" + (source + interpolation + modulation)
                + " gpuSourceBlocks=" + metric(facts, "gpuSourceBlocks")
                + " gpuSourceCicTerms=" + metric(facts, "gpuSourceCicTerms")
                + " gpuSourceMs=" + metric(facts, "gpuSourceMs")
                + " gpuInterpolationBlocks=" + metric(facts, "gpuInterpolationBlocks")
                + " gpuInterpolationSamples=" + metric(facts, "gpuInterpolationSamples")
                + " gpuInterpolationMs=" + metric(facts, "gpuInterpolationMs")
                + " gpuInterpolationMaxError=" + metric(facts, "gpuInterpolationMaxError")
                + " cpuNeonInterpolationSamples=" + metric(facts, "cpuNeonInterpolationSamples")
                + " gpuModulationBlocks=" + metric(facts, "gpuModulationBlocks")
                + " gpuMonitorBlocks=" + metric(facts, "gpuMonitorBlocks")
                + " gpuMonitorCicTerms=" + metric(facts, "gpuMonitorCicTerms")
                + " gpuMonitorMs=" + metric(facts, "gpuMonitorMs")
                + " sourceExtractionMs=" + metric(facts, "sourceExtractionMs")
                + " interpolationMs=" + metric(facts, "interpolationMs")
                + " modulationMs=" + metric(facts, "modulationMs")
                + " monitorExtractionMs=" + metric(facts, "extractMs")
                + " gpuDispatchWallMs=" + metric(facts, "gpuDispatchWallMs");
    }

    private static String backend(long gpuBlocks, String cpu) { return gpuBlocks > 0 ? cpu + "+adreno" : cpu; }

    private static String metric(JSONObject facts, String key) {
        return facts.isNull(key) ? "unreported" : facts.optString(key, "unreported");
    }

    private static boolean windowFocused(Instrumentation test, MainActivity activity) {
        AtomicReference<Boolean> focus = new AtomicReference<>(false);
        test.runOnMainSync(() -> focus.set(activity.hasWindowFocus()));
        return focus.get();
    }

    private static int thermalStatus(PowerManager power) {
        return power != null && Build.VERSION.SDK_INT >= 29 ? power.getCurrentThermalStatus() : -1;
    }

    private static String processScheduling() {
        try {
            String cpus = "unknown";
            for (String line : Files.readAllLines(Paths.get("/proc/self/status"))) {
                if (line.startsWith("Cpus_allowed_list:")) cpus = line.substring(line.indexOf(':') + 1).trim();
            }
            String cpuset = "unreported";
            try {
                List<String> values = Files.readAllLines(Paths.get("/proc/self/cpuset"));
                if (!values.isEmpty()) cpuset = values.get(0).trim();
            } catch (IOException denied) { /* Some devices restrict the cpuset node. */ }
            String stat = Files.readAllLines(Paths.get("/proc/self/stat")).get(0);
            String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" +");
            return "processAllowedCpus=" + cpus + " processCpuset=" + cpuset + " processNice=" + fields[16];
        } catch (Exception unavailable) { return "processScheduling=unavailable"; }
    }

    static final class FirstMusic {
        private static final int RATE = 44100, WINDOW = RATE / 100, REQUIRED_WINDOWS = 3;
        private static final int RMS_BINS = 30, RADIUS = DsdStreamingAbChecks.FIR_RADIUS;
        long frame = -1, startFrame = -1, checked, producedAt = -1, maxObservedFileBytes;
        private int windows, streak, monitorRate;
        private double[] taps;
        private double rawSum, filteredSum;
        private long rawCount;
        private final StringBuilder bins = new StringBuilder();

        boolean needsProbe(long published) {
            return (frame < 0 || windows < RMS_BINS * 5) && published > checked;
        }

        void probe(GrowingPcm stream, long observedMs) throws IOException {
            int inRate = stream.wave.rate, step = stream.wave.frameBytes;
            int channels = stream.wave.channels, bytesPerSample = stream.wave.bits / 8;
            if (taps == null) {
                taps = DsdStreamingAbChecks.lowPass(inRate);
                monitorRate = inRate;
            }
            try (RandomAccessFile pcm = new RandomAccessFile(stream.file, "r")) {
                maxObservedFileBytes = Math.max(maxObservedFileBytes, pcm.length());
                for (int batch = 0; batch < 10 && (frame < 0 || windows < RMS_BINS * 5); batch++) {
                    long outputStart = (long) windows * WINDOW;
                    long start = outputStart * inRate / RATE;
                    long end = (outputStart + WINDOW) * inRate / RATE;
                    long begin = Math.max(0, start - RADIUS);
                    long through = end + RADIUS + 1;
                    if (through > stream.frames) return;
                    checked = through;
                    int frames = (int) (through - begin);
                    byte[] data = new byte[frames * step];
                    for (int copied = 0; copied < frames;) {
                        int count = stream.contiguousDsdFrames(begin + copied, frames - copied);
                        pcm.seek(stream.dsdFileOffset(begin + copied));
                        pcm.readFully(data, copied * step, count * step);
                        copied += count;
                    }
                    double[][] planes = new double[channels][frames];
                    double raw = 0, filtered = 0;
                    for (int c = 0; c < channels; c++) {
                        double[] plane = planes[c];
                        for (int k = 0; k < frames; k++) {
                            int off = k * step + c * bytesPerSample;
                            int signed = data[off + bytesPerSample - 1];
                            for (int q = bytesPerSample - 2; q >= 0; q--) signed = (signed << 8) | (data[off + q] & 255);
                            double value = signed / (double) (1L << (stream.wave.bits - 1));
                            plane[k] = value;
                            if (begin + k >= start && begin + k < end) raw += value * value;
                        }
                        for (int k = 0; k < WINDOW; k++) {
                            long scaled = (outputStart + k) * inRate;
                            int center = (int) (scaled / RATE - begin);
                            double point = filter(plane, center);
                            long fraction = scaled % RATE;
                            if (fraction != 0) point += (filter(plane, center + 1) - point) * fraction / RATE;
                            filtered += point * point;
                        }
                    }
                    if (frame < 0) {
                        streak = filtered / (WINDOW * channels) >= 1e-7 ? streak + 1 : 0;
                        if (streak == REQUIRED_WINDOWS) {
                            startFrame = (outputStart - (REQUIRED_WINDOWS - 1L) * WINDOW) * inRate / RATE;
                            frame = ((outputStart + WINDOW - 1) * inRate + RATE - 1) / RATE;
                            producedAt = observedMs;
                        }
                    }
                    if (windows < RMS_BINS * 5) {
                        rawSum += raw;
                        rawCount += (end - start) * channels;
                        filteredSum += filtered;
                        if ((windows + 1) % 5 == 0) {
                            if (bins.length() > 0) bins.append('|');
                            bins.append(String.format(Locale.ROOT, "%.2f:%.1f/%.1f", (windows - 4) / 100.0,
                                    10 * Math.log10(rawSum / rawCount),
                                    10 * Math.log10(filteredSum / (5L * WINDOW * channels))));
                            rawSum = filteredSum = 0;
                            rawCount = 0;
                        }
                    }
                    windows++;
                }
            }
        }

        private double filter(double[] plane, int center) {
            double value = plane[center] * taps[0];
            if (center >= RADIUS) {
                for (int k = 1; k <= RADIUS; k++) value += taps[k] * (plane[center-k] + plane[center+k]);
            } else {
                for (int k = 1; k <= center; k++) value += taps[k] * (plane[center-k] + plane[center+k]);
                for (int k = center + 1; k <= RADIUS; k++) value += taps[k] * plane[center+k];
            }
            return value;
        }

        boolean hasExcerpt() { return windows >= RMS_BINS * 5; }

        String evidence() {
            return String.format(Locale.ROOT,
                    "musicLowpassHz=20000 musicAnalysisHz=%d musicRequiredWindows=%d musicFirDelayInputFrames=%d musicFirDelayMs=%.4f musicFirDelayCompensated=true musicConfirmationFrame=third-window-end rms50msPreGainRawDbfs/LowpassDbfs=%s",
                    RATE, REQUIRED_WINDOWS, RADIUS, 1000.0 * RADIUS / monitorRate, bins);
        }
    }

    private static boolean sendSleepKey(Instrumentation test) {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SLEEP, 0,
                0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
        boolean pressed = test.getUiAutomation().injectInputEvent(down, true);
        long upAt = SystemClock.uptimeMillis();
        KeyEvent up = new KeyEvent(now, upAt, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SLEEP, 0,
                0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
        boolean released = test.getUiAutomation().injectInputEvent(up, true);
        return pressed && released;
    }

    private static void publish(Instrumentation test, Receipt receipt, String line, boolean force) throws IOException {
        if (receipt != null) receipt.write(line, force);
        try { emit(test, line); }
        catch (RuntimeException unavailable) {
            if (receipt == null) throw unavailable;
        }
    }

    private static final class Receipt implements AutoCloseable {
        final File file;
        private final FileOutputStream stream;
        private long bytes, nextWrite;

        private Receipt(File file) throws IOException {
            this.file = file;
            stream = new FileOutputStream(file);
        }

        static Receipt open(Context context, String tag) throws IOException {
            if (tag.isEmpty()) return null;
            require(tag.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,31}"), "invalid receipt tag");
            return new Receipt(File.createTempFile("dsd-stream-" + tag + "-", ".log", context.getCacheDir()));
        }

        void write(String message, boolean force) throws IOException {
            long now = SystemClock.elapsedRealtime();
            if (!force && (now < nextWrite || bytes >= 1024 * 1024)) return;
            byte[] line = (now + " " + message + "\n").getBytes(StandardCharsets.UTF_8);
            stream.write(line);
            stream.getFD().sync();
            bytes += line.length;
            if (!force) nextWrite = now + 5000;
        }

        @Override public void close() throws IOException { stream.close(); }
    }

    static void emit(Instrumentation test, String line) {
        Bundle progress = new Bundle();
        progress.putString("stream", line + "\n");
        test.sendStatus(1, progress);
    }

    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

