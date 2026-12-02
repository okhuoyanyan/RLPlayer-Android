package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.media.AudioManager;
import android.media.AudioDeviceInfo;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class UsbPlaybackChecks {
    private static final String PRESET = "poly-sinc-short-2s";
    private static final int VENDOR = 0x2fc6, PRODUCT = 0xf0b5;

    static String run(Instrumentation test, Bundle args) throws Exception {
        Context target = test.getTargetContext();
        if ("1".equals(args.getString("usb_zisan_pcm_notice_ui_only")))
            return StudioUsbFormatNoticeChecks.structure(test, target);
        if ("1".equals(args.getString("usb_analog_fixture_only"))) {
            require("1".equals(args.getString("usb_native_dsd1024_service"))
                            && "1".equals(args.getString("usb_analog_line"))
                            && "300".equals(args.getString("usb_native_dsd1024_seconds")),
                    "fixture-only requires the 300-second DSD64 analog line source");
            File cache = Files.createTempDirectory(target.getCacheDir().toPath(), "analog-fixture-qa-").toFile();
            try {
                return playNativeRemodulated(test, null, target, cache, args);
            } finally {
                File[] files = cache.listFiles();
                if (files != null) for (File file : files) file.delete();
                cache.delete();
            }
        }
        UsbManager manager = target.getSystemService(UsbManager.class);
        boolean shared = "1".equals(args.getString("usb_shared_formats"));
        UsbDevice device = shared ? null : chooseDevice(manager, args);
        if (shared) {
            AudioManager audio = target.getSystemService(AudioManager.class);
            require(audio != null && java.util.Arrays.stream(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                    .anyMatch(item -> item.isSink() && usbAndroidType(item.getType())),
                    "connect and select the external DAC as Android's media output for this baseline");
        }
        Map<String, ?> originalUsb = new HashMap<>(target.getSharedPreferences("rlplayer_usb_output", 0).getAll());
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        File cache = Files.createTempDirectory(target.getCacheDir().toPath(), "usb-playback-qa-").toFile();
        AtomicReference<PlaybackService> reference = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder value) {
                reference.set(((PlaybackService.LocalBinder) value).service());
                connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        MainActivity activity = null;
        boolean bound = false, isolated = false;
        try {
            activity = (MainActivity) test.startActivitySync(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            bound = target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(5, TimeUnit.SECONDS), "bind playback to the app service");
            PlaybackService service = reference.get();
            PlaybackService.State original = state(test, service);
            require(!original.playing && !original.preparing, "stop existing playback before running the USB diagnostic");
            isolation.begin(test, service);
            isolated = true;
            test.runOnMainSync(() -> {
                service.setUsbExclusive(device);
                service.setUsbExclusiveVolume(0.01584893f);
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.setShuffle(false);
            });
            if ("1".equals(args.getString("usb_shared_continuous"))) {
                require(shared, "shared playback fixture needs Android USB output");
                return playSharedContinuous(test, service, cache);
            }
            if ("1".equals(args.getString("usb_verified_format"))) {
                require(!shared, "需要已授权的 USB DAC 实际独占读取和完成帧");
                return verifiedFormat(test, service, cache);
            }
            if ("1".equals(args.getString("usb_pcm1536_service"))) {
                require(!shared && device.getVendorId() == 0x152a && device.getProductId() == 0x8807,
                        "1.536 MHz studio PCM requires authorized ZiSan");
                return playStudio1536(test, activity, service, cache, args);
            }
            if ("1".equals(args.getString("usb_pcm_focus"))) {
                require(!shared && device.getVendorId() == 0x152a && device.getProductId() == 0x8807,
                        "exclusive focus test needs authorized ZiSan");
                return playExclusiveFocus(test, service, target, cache);
            }
            if ("1".equals(args.getString("usb_pcm_source_direct"))) {
                require(!shared && device.getVendorId() == 0x152a && device.getProductId() == 0x8807,
                        "44.1 kHz fixed low-level tone requires authorized ZiSan");
                return playSourceDirect(test, service, cache);
            }
            if ("1".equals(args.getString("usb_pcm_payload_audit"))) {
                require(!shared && device.getVendorId() == 0x152a && device.getProductId() == 0x8807,
                        "payload audit requires authorized ZiSan");
                return pcmPayloadAudit(test, service, cache, args);
            }
            if ("1".equals(args.getString("usb_pcm_native_dsd_service"))) {
                require(!shared, "PCM native DSD requires an authorized USB DAC");
                return playPcmNativeDsd(test, service, device, cache, args);
            }
            if ("1".equals(args.getString("usb_native_dsd1024_service"))) {
                require(!shared && device.getVendorId() == 0x152a && device.getProductId() == 0x8807,
                        "原生 DSD1024 固定试音要求已授权 ZiSan 152a:8807");
                return playNativeRemodulated(test, service, target, cache, args);
            }
            if ("1".equals(args.getString("usb_native_dsf_service"))) {
                require(!shared, "原生 DSD 固定试音只走 USB 独占");
                return playNativeDsf(test, service, target, cache);
            }
            if ("1".equals(args.getString("usb_wake_lock"))) {
                require(!shared, "唤醒锁专项要求使用已授权的 USB 独占接收器");
                return verifyWakeLock(test, service, cache);
            }
            if ("1".equals(args.getString("usb_float_playback"))) {
                require(!shared, "浮点回归要求已授权的 USB 独占接收器");
                return floatPlayback(test, service, cache);
            }
            if ("1".equals(args.getString("usb_tf_listen"))) {
                require(!shared, "TF USB continuous clock mode requires exclusive transport");
                return listenTf(test, service, target, args);
            }
            File f16 = wav(new File(cache, "pcm16.wav"), 44100, 16, 2, 25);
            Case base = new Case(f16, "WAV16", "audio/wav", 44100, 16, 1, 0);
            if ("1".equals(args.getString("usb_expect_detach"))) {
                require(!shared, "physical USB detach probe requires exclusive transport");
                String line = play(test, service, base);
                require(isOutputAwake(test, service), "独占未拔出时持有音乐输出唤醒锁");
                Bundle status = new Bundle();
                status.putString("stream", line + "\n请立即拔出 DAC。\n");
                test.sendStatus(0, status);
                PlaybackService.State detached = await(test, service, s -> !s.playing && !s.preparing
                        && s.error.contains("USB"), false, 18000);
                require(!detached.processingFacts.usbExclusive && !service.usbExclusiveRequested()
                        && detached.processingFacts.audioTrackRate == 0 && !isOutputAwake(test, service),
                        "disconnect stops playback, switches back to local system output, releases wake lock and does not blast speakers");
                return line + "\nUSB_DETACH stopped=true switchedToSystemOutput=true audioTrackRate=0";
            }

            List<Case> cases = new ArrayList<>();
            cases.add(base);
            cases.add(new Case(wav(new File(cache, "pcm24.wav"), 48000, 24, 2, 5), "WAV24", "audio/wav", 48000, 24, 1, 0));
            cases.add(new Case(wav(new File(cache, "pcm32.wav"), 44100, 32, 2, 5), "WAV32", "audio/wav", 44100, 32, 1, 0));
            cases.add(asset(test, cache, "usb-quiet-16.flac", "FLAC", "audio/flac", 44100, 16));
            cases.add(asset(test, cache, "kernel-silent.mp3", "MP3", "audio/mpeg", 44100, 0));
            cases.add(asset(test, cache, "kernel-silent.m4a", "AAC_M4A", "audio/mp4", 48000, 0));
            cases.add(asset(test, cache, "usb-quiet.ogg", "OGG", "audio/ogg", 48000, 0));
            File shortWav = wav(new File(cache, "source-dsf.wav"), 44100, 16, 2, 3);
            LocalAudio decoder = new LocalAudio(target.getContentResolver(), cache);
            LocalAudio.Rendered dsf = decoder.renderDsd(Uri.fromFile(shortWav), 64);
            File sourceDsf = new File(cache, "source.dsf");
            Files.move(dsf.wav.toPath(), sourceDsf.toPath());
            cases.add(new Case(sourceDsf, "DSF_PCM", "audio/x-dsf", 176400, 32, 1, 2822400));
            cases.add(new Case(dff(new File(cache, "source.dff")), "DFF_PCM", "audio/x-dff", 192000, 32, 1, 3072000));
            cases.add(new Case(shortWav, "PCM_44_FAMILY_16X", "audio/wav", 44100, 16, 16, 0));
            cases.add(new Case(wav(new File(cache, "high48.wav"), 48000, 24, 2, 5),
                    "PCM_48_FAMILY_16X", "audio/wav", 48000, 24, 16, 0));

            StringBuilder report = new StringBuilder();
            String only = args.getString("usb_fixture", "");
            int verified = 0;
            for (Case sample : cases) {
                if (!only.isEmpty() && !only.equals(sample.label)) continue;
                String line = shared ? playShared(test, service, sample) : play(test, service, sample);
                report.append(line).append('\n');
                Bundle progress = new Bundle();
                progress.putString("stream", line + "\n");
                test.sendStatus(0, progress);
                if (!shared && sample == base && only.isEmpty()) {
                    PlaybackService.State before = state(test, service);
                    test.runOnMainSync(service::playPause);
                    PlaybackService.State paused = await(test, service, s -> s.paused && !s.processingFacts.usbSessionActive, true, 4500);
                    test.runOnMainSync(service::playPause);
                    PlaybackService.State resumed = await(test, service, s -> s.playing && s.processingFacts.usbSessionActive
                            && s.processingFacts.usbCompletedFrames > paused.processingFacts.usbCompletedFrames, true, 6500);
                    require(resumed.positionMs >= before.positionMs - 120, "USB resumed at previous cursor");
                    test.runOnMainSync(() -> service.seekTo(13_000));
                    PlaybackService.State moved = await(test, service, s -> s.playing && s.positionMs >= 13080
                            && s.processingFacts.usbSessionActive && s.processingFacts.usbCompletedFrames > 0, true, 8000);
                    require(moved.index == 0 && moved.processingFacts.usbGain == 0.01584893f,
                            "USB seek resumed safely and retained volume");
                    report.append("USB_CONTROLS pause=true resume=true seekMs=").append(moved.positionMs).append('\n');
                }
                test.runOnMainSync(service::stop);
                verified++;
            }
            require(verified > 0, "no matching USB fixture: " + only);
            if (!shared && only.isEmpty()) {
                Case second = cases.get(1);
                test.runOnMainSync(() -> service.setQueue(java.util.Arrays.asList(base.track(), second.track()),
                        0, "", 1, new JSONObject()));
                await(test, service, s -> s.index == 0 && s.processingFacts.usbCompletedFrames > 0, true, 12000);
                test.runOnMainSync(service::next);
                PlaybackService.State next = await(test, service, s -> s.index == 1 && s.processingFacts.usbCompletedFrames > 0
                        && s.track.id.equals(second.label), true, 12000);
                require(next.processingFacts.usbRate == 48000 && next.processingFacts.audioTrackRate == 0
                        && next.processingFacts.usbGain == 0.01584893f, "cutting to next track reopens the actual new USB clock and retains volume");
                report.append("USB_NEXT rate=").append(next.processingFacts.usbRate).append(" gain=")
                        .append(next.processingFacts.usbGain).append(" noSpeakerFallback=true\n");
                test.runOnMainSync(service::stop);
                Case bad = new Case(wav(new File(cache, "unsupported-channel.wav"), 44100, 16, 6, 3),
                        "UNSUPPORTED_CHANNELS", "audio/wav", 44100, 16, 1, 0);
                test.runOnMainSync(() -> service.setQueue(Collections.singletonList(bad.track()), 0, "", 1, new JSONObject()));
                PlaybackService.State refused = await(test, service, s -> !s.error.isEmpty(), false, 12000);
                require(!refused.playing && refused.processingFacts.usbExclusive && refused.processingFacts.audioTrackRate == 0
                        && refused.writtenFrames == 0 && refused.error.contains("USB"), "incompatible USB format stops without AudioTrack");
                report.append("USB_REJECT noSpeakerFallback=true ").append(refused.error).append('\n');
            }
            return report.append("USB_PLAYBACK originalsQueueAndUsbPreferencesRetained=true").toString();
        } finally {
            try {
                if (isolated && reference.get() != null) isolation.restoreBeforeUnbind(test, reference.get());
            } finally {
                if (bound) target.unbindService(connection);
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                try {
                    if (isolated) isolation.saveAndVerify();
                    require(originalUsb.equals(target.getSharedPreferences("rlplayer_usb_output", 0).getAll()),
                            "test changed the user's USB preferences");
                } finally {
                    File[] files = cache.listFiles();
                    if (files != null) for (File file : files) file.delete();
                    cache.delete();
                }
            }
        }
    }

    private static UsbDevice chooseDevice(UsbManager manager, Bundle args) {
        int vendor = Integer.decode(args.getString("usb_vendor", Integer.toString(VENDOR)));
        int product = Integer.decode(args.getString("usb_product", Integer.toString(PRODUCT)));
        UsbDevice found = null;
        for (UsbDevice candidate : UsbExclusive.devices(manager)) {
            if (candidate.getVendorId() == vendor && candidate.getProductId() == product) {
                require(found == null, "only one explicitly selected test DAC may be connected");
                found = candidate;
            }
        }
        require(found != null && manager.hasPermission(found), "connect and authorize the specified USB DAC first");
        return found;
    }

    private static boolean usbAndroidType(int type) {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }

    private static String playShared(Instrumentation test, PlaybackService service, Case source) throws Exception {
        long launched = SystemClock.elapsedRealtime();
        JSONObject options = new JSONObject();
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(source.track()), 0,
                source.multiplier == 1 ? "" : PRESET, source.multiplier, options));
        PlaybackService.State first = await(test, service, s -> s.track != null && s.track.id.equals(source.label)
                && (s.presentedFrames > 0 || s.positionMs > 0), true, 25000);
        long firstMs = SystemClock.elapsedRealtime() - launched;
        require(!first.processingFacts.usbExclusive && (usbAndroidType(first.processingFacts.androidRouteType)
                        || first.processingFacts.androidRouteType == AudioDeviceInfo.TYPE_UNKNOWN),
                "shared Android playback selected a non-USB route: " + first.outputDevice);
        PlaybackService.State actual = await(test, service, s -> s.track != null && s.track.id.equals(source.label)
                && ((s.processingFacts.audioTrackRate > 0 && s.presentedFrames >= s.processingFacts.audioTrackRate / 3)
                    || ("system".equals(s.processingFacts.mode) && s.positionMs >= 300))
                && usbAndroidType(s.processingFacts.androidRouteType), true, 9500);
        PlaybackService.ProcessingFacts f = actual.processingFacts;
        require(!f.usbExclusive && f.usbCompletedFrames == 0 && !f.outputDevice.isEmpty(), "shared path must not report exclusive USB");
        if (f.audioTrackRate > 0) {
            require(actual.writtenFrames > 0 && actual.presentedFrames > 0
                    && f.targetRate == source.rate * source.multiplier, "shared AudioTrack PCM engine and read head");
        } else {
            require("system".equals(f.mode) && actual.positionMs > 0 && actual.presentedFrames == 0,
                    "shared MediaPlayer position advanced; its transport frame count is unavailable");
        }
        if (source.dsdRate > 0) {
            require(f.sourceBits == 1 && f.sourceRate == source.dsdRate && f.engineBits != 1 && f.audioTrackRate > 0,
                    "shared native DSD file decoded to real PCM");
        }
        return "USB_SHARED_CASE " + source.label + " backend=" + (f.audioTrackRate > 0 ? "AudioTrack" : "MediaPlayer")
                + " androidRouteType=" + f.androidRouteType + " route=" + f.outputDevice + " firstAdvanceMs=" + firstMs
                + " engine=" + f.targetRate + "/" + f.engineBits + " audioTrackRate=" + f.audioTrackRate
                + " written=" + (f.audioTrackRate > 0 ? actual.writtenFrames : "unavailable")
                + " presented=" + (f.audioTrackRate > 0 ? actual.presentedFrames : "unavailable")
                + " positionMs=" + actual.positionMs + " dacClockReadback=unavailable androidMixingMayApply=true";
    }

    private static String listenTf(Instrumentation test, PlaybackService service, Context target, Bundle args)
            throws Exception {
        int seconds = Integer.parseInt(args.getString("usb_tf_seconds", "20"));
        require(seconds >= 5 && seconds <= 180, "USB TF time must be 5–180 seconds per setting");
        String backend = args.getString("usb_tf_backend", "cpu");
        require(backend.equals("cpu") || backend.equals("auto") || backend.equals("adreno"), "invalid USB TF backend");
        List<Integer> modes = new ArrayList<>();
        for (String item : args.getString("usb_tf_multipliers", "1,16,32").split(",")) {
            int mode = Integer.parseInt(item.trim());
            require((mode == 1 || mode == 16 || mode == 32) && !modes.contains(mode), "USB TF modes must be distinct 1,16,32");
            modes.add(mode);
        }
        String requestedTrack = args.getString("usb_tf_track", "");
        LocalAudio local = new LocalAudio(target.getContentResolver(), target.getCacheDir());
        Uri selected = null;
        LocalAudio.PcmSource source = null;
        boolean selectedKanon = false;
        for (Uri item : TfReadChecks.authorizedWaves(target)) {
            String name = TfReadChecks.documentName(item);
            boolean kanon = name.toLowerCase(java.util.Locale.ROOT).contains("kanon");
            if (!requestedTrack.isEmpty() && !name.equals(requestedTrack)) continue;
            LocalAudio.PcmSource probe = local.sourcePcm(item);
            if (probe == null || probe.rate != 44100 || probe.channels != 2
                    || probe.frames < 44100L * (seconds + 8)) continue;
            if (source == null || (kanon && !selectedKanon) || (kanon == selectedKanon && probe.frames > source.frames)) {
                selected = item;
                source = probe;
                selectedKanon = kanon;
            }
        }
        require(selected != null, "no authorized 44.1 kHz stereo TF WAV with enough frames for this window");
        final String trackName = TfReadChecks.documentName(selected);
        MusicLibrary.Track track = new MusicLibrary.Track("usb-tf-continuous-qa", selected, trackName, "", "",
                source.frames * 1000 / source.rate, source.rate, source.bits, "audio/wav", null);
        test.runOnMainSync(() -> service.setUsbExclusiveVolume((float) Math.pow(10, -42 / 20.0)));
        StringBuilder results = new StringBuilder("USB_TF_SOURCE name=").append(trackName)
                .append(" rate=").append(source.rate).append(" inputBits=").append(source.bits)
                .append(" totalMs=").append(track.durationMs).append(" gainDb=-42");
        List<Integer> unsteady = new ArrayList<>();
        for (int mode : modes) {
            JSONObject effects = new JSONObject().put("pcmBackend", mode == 1 ? "cpu" : backend);
            long launch = SystemClock.elapsedRealtime();
            test.runOnMainSync(() -> service.setQueue(Collections.singletonList(track), 0, mode == 1 ? "" : PRESET, mode, effects));
            PlaybackService.State first = await(test, service, s -> s.playing && s.track != null && track.id.equals(s.track.id)
                    && s.processingFacts.usbCompletedFrames > 0 && s.processingFacts.engineVerified, true, 45000);
            long firstAt = SystemClock.elapsedRealtime();
            UsbWindow window = new UsbWindow(first, firstAt);
            long end = firstAt + 1000L * seconds;
            PlaybackService.State last = first;
            long now = firstAt;
            while (now < end) {
                SystemClock.sleep(50);
                last = state(test, service);
                now = SystemClock.elapsedRealtime();
                require(last.error.isEmpty() && last.playing && last.track != null && track.id.equals(last.track.id),
                        "TF USB " + mode + "× stopped during observation: " + last.message + " " + last.error);
                window.observe(last, now);
            }
            PlaybackService.ProcessingFacts f = last.processingFacts;
            JSONObject completed = new JSONObject(f.usbStats);
            long frames = f.usbCompletedFrames - first.processingFacts.usbCompletedFrames;
            double average = frames * 1000.0 / (now - firstAt);
            boolean verifiedRoute = f.usbExclusive && f.usbSessionActive && f.audioTrackRate == 0
                    && last.presentedFrames == 0 && completed.getInt("clockRate") == f.usbRate
                    && completed.optBoolean("clockVerified") && "PCM".equals(completed.optString("format"))
                    && last.targetRate == 44100 * mode;
            boolean steady = verifiedRoute && completed.getLong("errors") == 0 && f.usbUnderruns == 0
                    && completed.getLong("outputQueueDrainsWhileFeeding") == 0
                    && window.rebuffers == 0 && f.usbSessionStarts == first.processingFacts.usbSessionStarts
                    && Math.abs(average / f.usbRate - 1) <= .08;
            if (!steady) unsteady.add(mode);
            String line = String.format(java.util.Locale.ROOT,
                    "USB_TF_CONTINUOUS mode=%dx target=%dHz/%dbit usb=%dHz/%dbit clockReadback=%d "
                    + "firstMs=%d pumpFirstMs=%d windowMs=%d submitted=%d completedDelta=%d avgFramesPerSec=%.1f "
                    + "adjacentMin=%.1f adjacentMax=%.1f adjacentWindows=%d maxGapMs=%d "
                    + "startupBufferMs=%d minCacheAheadMs=%d producerX=%.3f "
                    + "usbUnderruns=%d rebufferCount=%d nativeErrors=%d outputQueueDrainsWhileFeeding=%d feedbackPackets=%d "
                    + "gpuBlocks=%d usbRouteVerified=%s realtimePass=%s",
                    mode, f.targetRate, f.engineBits, f.usbRate, f.usbBits, completed.getInt("clockRate"),
                    firstAt - launch, first.processingFacts.usbFirstWriteMs, now - firstAt, last.writtenFrames,
                    frames, average, window.minRate(), window.maxRate, window.intervals, window.maxGap,
                    UsbWindow.ahead(first), window.minAhead, f.productionRealtimeX, f.usbUnderruns,
                    window.rebuffers, completed.getLong("errors"), completed.getLong("outputQueueDrainsWhileFeeding"),
                    completed.optLong("feedbackPackets"),
                    f.gpuDispatchBlocks, verifiedRoute, steady);
            results.append('\n').append(line);
            Bundle progress = new Bundle();
            progress.putString("stream", "\n" + line + "\n");
            test.sendStatus(0, progress);
            test.runOnMainSync(service::stop);
        }
        require(unsteady.isEmpty(), "TF USB sustained verification failed for modes " + unsteady);
        return results.append("\nUSB_TF_ISOLATION queue/history/USB setting unchanged").toString();
    }

    private static final class UsbWindow {
        long sampleAt, sampleFrames, lastFrames, lastProgress, maxGap, minAhead;
        int intervals, rebuffers;
        double minimum = Double.POSITIVE_INFINITY, maxRate;
        boolean buffering;

        UsbWindow(PlaybackService.State first, long now) {
            sampleAt = lastProgress = now;
            sampleFrames = lastFrames = first.processingFacts.usbCompletedFrames;
            minAhead = ahead(first);
            buffering = first.buffering;
        }

        void observe(PlaybackService.State state, long now) {
            long frames = state.processingFacts.usbCompletedFrames;
            minAhead = Math.min(minAhead, ahead(state));
            if (state.buffering && !buffering) rebuffers++;
            buffering = state.buffering;
            maxGap = Math.max(maxGap, now - lastProgress);
            if (frames > lastFrames) lastProgress = now;
            lastFrames = frames;
            long elapsed = now - sampleAt;
            if (elapsed >= 500) {
                double rate = 1000.0 * (frames - sampleFrames) / elapsed;
                minimum = Math.min(minimum, rate);
                maxRate = Math.max(maxRate, rate);
                sampleAt = now;
                sampleFrames = frames;
                intervals++;
            }
        }

        double minRate() { return intervals == 0 ? 0 : minimum; }

        static long ahead(PlaybackService.State state) {
            int rate = state.processingFacts.usbRate;
            return rate <= 0 ? 0 : 1000 * Math.max(0, state.renderedFrames - state.writtenFrames) / rate;
        }
    }

    private static String verifyWakeLock(Instrumentation test, PlaybackService service, File cache) throws Exception {
        require(!isOutputAwake(test, service), "仅选择了 USB 独占设备时不持锁");
        File source = wav(new File(cache, "wake-lock-input.wav"), 44100, 16, 2, 6);
        Case clip = new Case(source, "USB_WAKE_LIFECYCLE", "audio/wav", 44100, 16, 1, 0);
        test.runOnMainSync(() -> {
            service.setQueue(Collections.singletonList(clip.track()), 0, "", 1, new JSONObject());
            require(service.state().preparing && service.holdsPlaybackWakeLock(), "USB 真正开始准备即持锁");
        });
        await(test, service, s -> s.playing && s.processingFacts.usbCompletedFrames >= 4410, true, 10000);
        require(isOutputAwake(test, service), "实际 USB 传输期间持锁");
        test.runOnMainSync(service::playPause);
        await(test, service, s -> s.paused && !s.processingFacts.usbSessionActive, true, 7000);
        require(!isOutputAwake(test, service), "暂停释放唤醒锁");
        test.runOnMainSync(service::playPause);
        await(test, service, s -> s.playing && s.processingFacts.usbSessionActive, true, 7500);
        require(isOutputAwake(test, service), "继续播放重新持锁");
        test.runOnMainSync(service::stop);
        require(!isOutputAwake(test, service), "手动停止释放唤醒锁");

        test.runOnMainSync(() -> {
            service.setUsbExclusive(null);
            service.setQueue(Collections.singletonList(clip.track()), 0, "poly-sinc-short-lp", 4, new JSONObject());
            require(service.state().preparing && service.holdsPlaybackWakeLock(), "共享 4× DSP 准备期间持锁");
        });
        await(test, service, s -> s.playing && s.presentedFrames > 200, true, 10000);
        require(isOutputAwake(test, service), "共享 DSP 实际播放期间持锁");
        await(test, service, s -> !s.playing && !s.preparing, true, 12000);
        require(!isOutputAwake(test, service), "共享 DSP 自然结束释放唤醒锁");

        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(clip.track()), 0, "", 1, new JSONObject()));
        await(test, service, s -> s.playing && s.presentedFrames > 200, true, 10000);
        require(!isOutputAwake(test, service), "普通共享直通无需产品持锁");
        return "PLAYBACK_WAKE_LOCK USB preparation=true playing=true pauseReleased=true resumeReacquired=true"
                + " stopReleased=true sharedDSP=true naturalEndReleased=true ordinarySharedLock=false screenPolicyUnchanged=true";
    }

    private static boolean isOutputAwake(Instrumentation test, PlaybackService service) {
        java.util.concurrent.atomic.AtomicBoolean held = new java.util.concurrent.atomic.AtomicBoolean();
        test.runOnMainSync(() -> held.set(service.holdsPlaybackWakeLock()));
        return held.get();
    }

    private static String floatPlayback(Instrumentation test, PlaybackService service, File cache) throws Exception {
        test.runOnMainSync(() -> service.setUsbExclusiveVolume((float) Math.pow(10, -42 / 20.0)));
        File fp32 = floatFixture(new File(cache, "tone-ieee-fp32.wav"), 44100, 32);
        File fp64 = floatFixture(new File(cache, "tone-extended-fp64.wav"), 48000, 64);
        String raw32 = floatCase(test, service, fp32, 44100, 32, 1);
        String raw64 = floatCase(test, service, fp64, 48000, 64, 1);
        String eq = floatCase(test, service, fp32, 44100, 32, 4);
        return raw32 + "\n" + raw64 + "\n" + eq;
    }

    private static String floatCase(Instrumentation test, PlaybackService service, File path,
                                    int rate, int bits, int factor) throws Exception {
        String id = "qa-usb-float-" + java.util.UUID.randomUUID();
        MusicLibrary.Track track = new MusicLibrary.Track(id, Uri.fromFile(path), "浮点 USB 试音", "", "",
                6500, rate, bits, "audio/wav", null, "", 0, 0, false, 0, 0, path.getName());
        JSONObject effects = new JSONObject();
        if (factor > 1) effects.put("eq", new org.json.JSONArray().put(new JSONObject().put("hz", 997)
                .put("db", -6.0).put("q", 1.0)));
        long start = SystemClock.elapsedRealtime();
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(track), 0,
                factor == 1 ? "" : "poly-sinc-short-lp", factor, effects));
        PlaybackService.State first = await(test, service, state -> state.track != null && state.track.id.equals(id)
                && state.playing && state.processingFacts.usbCompletedFrames > 0, true, 30000);
        long firstMs = SystemClock.elapsedRealtime() - start;
        PlaybackService.State completed = await(test, service, state -> state.playing && state.renderComplete
                && state.processingFacts.engineVerified && !state.buffering
                && state.processingFacts.usbCompletedFrames
                > first.processingFacts.usbCompletedFrames + (rate * factor / 2), true, 18000);
        PlaybackService.ProcessingFacts facts = completed.processingFacts;
        JSONObject stats = new JSONObject(facts.usbStats);
        require(facts.sourceBits == bits && facts.sourceRate == rate && facts.inputSampleFormat.equals("ieee_float" + bits)
                        && facts.dspSampleFormat.equals("float64") && facts.integerQuantizationStages == 1
                        && facts.targetRate == rate * factor && (factor == 1 || !facts.stages.isEmpty()),
                "真实浮点精度、处理级和整数量化次数符合链路");
        require(facts.usbExclusive && facts.usbSessionActive && facts.audioTrackRate == 0 && facts.usbRate == rate * factor
                        && stats.getBoolean("clockVerified") && stats.getInt("clockRate") == facts.usbRate
                        && stats.getLong("completedPackets") > 0 && stats.getLong("errors") == 0 && facts.usbUnderruns == 0
                        && !completed.buffering && facts.usbVolumeMode.equals("digital")
                        && Math.abs(facts.usbGain - (float) Math.pow(10, -42 / 20.0)) < 1e-6,
                "USB 浮点案例 FP" + bits + "/" + rate + "×" + factor
                        + " expectedUsb=" + rate * factor + " actualUsb=" + facts.usbRate
                        + " monitor=" + facts.monitorRate + "/" + facts.monitorBits + " engine=" + facts.targetRate
                        + " exclusive=" + facts.usbExclusive + " sessionActive=" + facts.usbSessionActive
                        + " audioTrackRate=" + facts.audioTrackRate + " completed=" + facts.usbCompletedFrames
                        + " underruns=" + facts.usbUnderruns + " buffering=" + completed.buffering
                        + " gain=" + facts.usbGain + " volumeMode=" + facts.usbVolumeMode + " stats=" + stats);

        java.lang.reflect.Field streaming = PlaybackService.class.getDeclaredField("stream");
        streaming.setAccessible(true);
        AtomicReference<File> result = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { result.set(((GrowingPcm) streaming.get(service)).file); }
            catch (IllegalAccessException failure) { throw new AssertionError(failure); }
        });
        double level = verifyFloatTone(result.get(), facts.usbRate);
        require(Math.abs(level - (factor == 1 ? 0 : -6)) < 0.6, "实际播放临时 PCM 保有输入信号并应用正确 PEQ " + level);
        test.runOnMainSync(service::playPause);
        PlaybackService.State paused = await(test, service, state -> state.paused && !state.playing
                && !state.processingFacts.usbSessionActive, true, 7000);
        SystemClock.sleep(100);
        require(state(test, service).positionMs == paused.positionMs, "真实 USB 在暂停后停止推进");
        return String.format(java.util.Locale.ROOT,
                "USB_FLOAT source=FP%d/%d core=%s/%d usb=%dHz/%dbit verifiedClock=%d completed=%d firstMs=%d errors=0 underruns=0 outputToneDbRelative=%.3f digitalGainDb=-42 exactBits=false",
                bits, rate, facts.dspSampleFormat, facts.targetRate, facts.usbRate, facts.usbBits,
                stats.getInt("clockRate"), facts.usbCompletedFrames, firstMs, level);
    }

    private static File floatFixture(File path, int rate, int bits) throws Exception {
        boolean extended = bits == 64;
        int stride = bits / 8 * 2;
        int frames = rate * 13 / 2;
        int fmtSize = extended ? 40 : 16;
        ByteBuffer bytes = ByteBuffer.allocate(28 + fmtSize + frames * stride).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(new byte[]{'R','I','F','F'}).putInt(bytes.capacity() - 8).put(new byte[]{'W','A','V','E','f','m','t',' '})
                .putInt(fmtSize).putShort((short) (extended ? 0xfffe : 3)).putShort((short) 2)
                .putInt(rate).putInt(rate * stride).putShort((short) stride).putShort((short) bits);
        if (extended) {
            bytes.putShort((short) 22).putShort((short) bits).putInt(3);
            bytes.put(new byte[]{3,0,0,0, 0,0,16,0, (byte) 128,0,0,(byte) 170,0,56,(byte) 155,113});
        }
        bytes.put(new byte[]{'d','a','t','a'}).putInt(frames * stride);
        for (int frame = 0; frame < frames; frame++) {
            double ramp = Math.min(1, Math.min(frame, frames - 1 - frame) / (0.04 * rate));
            double left = 0.06 * ramp * Math.sin(2 * Math.PI * 997 * frame / rate);
            double right = 0.04 * ramp * Math.sin(2 * Math.PI * 1499 * frame / rate);
            if (extended) bytes.putDouble(left).putDouble(right);
            else bytes.putFloat((float) left).putFloat((float) right);
        }
        Files.write(path.toPath(), bytes.array());
        return path;
    }

    private static double verifyFloatTone(File path, int rate) throws Exception {
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(path, "r")) {
            PcmTrackOutput.Wave wav = PcmTrackOutput.Wave.read(file);
            require(wav.rate == rate && wav.channels == 2 && wav.frames >= rate * 2L, "实际 USB 播放前 PCM 文件完整");
            byte[] payload = new byte[wav.frameBytes * rate];
            file.seek(wav.offset + (long) wav.frameBytes * rate);
            file.readFully(payload);
            ByteBuffer data = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
            double leftCos = 0, leftSin = 0, rightCos = 0, rightSin = 0, leftCross = 0, leftCrossSin = 0;
            for (int frame = 0; frame < rate; frame++) {
                double l = pcm(data, wav.bits), r = pcm(data, wav.bits);
                double p = 2 * Math.PI * 997 * frame / rate, q = 2 * Math.PI * 1499 * frame / rate;
                leftCos += l * Math.cos(p); leftSin += l * Math.sin(p);
                rightCos += r * Math.cos(q); rightSin += r * Math.sin(q);
                leftCross += l * Math.cos(q); leftCrossSin += l * Math.sin(q);
            }
            require(Math.hypot(leftCross, leftCrossSin) / Math.hypot(leftCos, leftSin) < 0.012,
                    "左右声道仍保持独立");
            require(Math.hypot(rightCos, rightSin) * 2 / rate > 0.020, "右声道存在原始 1499Hz 信号");
            return 20 * Math.log10(Math.hypot(leftCos, leftSin) * 2 / rate / .06);
        }
    }

    private static double pcm(ByteBuffer data, int bits) {
        if (bits == 16) return data.getShort() / 32768.0;
        if (bits == 32) return data.getInt() / 2147483648.0;
        return ((data.get() & 255) | ((data.get() & 255) << 8) | (data.get() << 16)) / 8388608.0;
    }

    private static String playNativeDsf(Instrumentation test, PlaybackService service, Context target, File cache)
            throws Exception {
        File input = wav(new File(cache, "raw-dsd-fade.wav"), 44100, 16, 2, 10, true);
        QuietPeak peak = verifyQuietPcm(input, 44100, 16, 0.00025, true);
        LocalAudio audio = new LocalAudio(target.getContentResolver(), cache);
        LocalAudio.Rendered encoded = audio.renderDsd(Uri.fromFile(input), 64);
        File dsf = new File(cache, "raw-dsd-fade.dsf");
        Files.move(encoded.wav.toPath(), dsf.toPath());
        try (UsbDsfSource probe = new UsbDsfSource(dsf)) {
            require(probe.dsdRate == 2822400 && probe.samples >= 10L * 2822400 &&
                    probe.samples < 11L * 2822400, "固定试音的 DSF 格式、位率和时长");
        }
        // Measure the audio band; the one-bit noise shaping intentionally produces
        // ultrasonic energy that is present in the 176.4 kHz decoded signal.
        LocalAudio.Rendered monitor = audio.renderStreaming(Uri.fromFile(dsf), 0, "", new JSONObject(), 0,
                ignored -> {}, 0, (rate, channels, bits, sourceRate, dsd) -> new int[]{44100, 32});
        QuietPeak decodedPeak;
        try {
            decodedPeak = verifyQuietPcm(monitor.wav, 44100, 32, 0.001, false);
        } finally {
            Files.deleteIfExists(monitor.wav.toPath());
        }
        Case source = new Case(dsf, "DSF_NATIVE_64", "audio/x-dsf", 176400, 32, 1, 2822400);
        test.runOnMainSync(() -> {
            service.setUsbNativeDsd(true);
            service.setQueue(Collections.singletonList(source.track()), 0, "", 1, new JSONObject());
        });
        PlaybackService.State first = await(test, service, s -> s.processingFacts.usbNativeDsdActive
                && s.processingFacts.usbCompletedFrames >= 44100, true, 12000);
        PlaybackService.ProcessingFacts active = first.processingFacts;
        JSONObject stats = new JSONObject(active.usbStats);
        require(active.usbNativeDsdRequested && active.sourceBits == 1 && active.usbNativeDsdRate == 2822400
                && stats.getInt("alt") == 4 && stats.getInt("clockRate") == 88200
                && "DSD_U32_BE".equals(stats.getString("format")) && stats.getInt("errors") == 0
                && stats.getLong("completedPackets") > 0 && active.audioTrackRate == 0, stats.toString());
        test.runOnMainSync(service::playPause);
        PlaybackService.State paused = await(test, service, s -> s.paused && !s.processingFacts.usbNativeDsdActive,
                true, 4500);
        test.runOnMainSync(() -> {
            service.seekTo(4400);
            service.playPause();
        });
        PlaybackService.State moved = await(test, service, s -> s.positionMs >= 4600 &&
                s.processingFacts.usbNativeDsdActive &&
                s.processingFacts.usbCompletedFrames > paused.processingFacts.usbCompletedFrames, true, 8500);
        test.runOnMainSync(() -> service.setUsbNativeDsd(false));
        PlaybackService.State disabled = state(test, service);
        require(!disabled.playing && !disabled.processingFacts.usbNativeDsdActive
                && !disabled.processingFacts.usbNativeDsdRequested, "关闭原生 DSD 暂停并解除原生许可");
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(source.track()), 0, "", 1, new JSONObject()));
        PlaybackService.State pcm = await(test, service, s -> s.processingFacts.usbCompletedFrames > 0
                && !s.processingFacts.usbNativeDsdActive, true, 12000);
        JSONObject pcmStats = new JSONObject(pcm.processingFacts.usbStats);
        require("PCM".equals(pcmStats.getString("format")) && pcmStats.getInt("alt") != 4,
                "关闭后恢复明确的 USB PCM：" + pcmStats);
        return "USB_NATIVE_DSF DSD64 fixed-fixture peak=" + peak + " decodedPeak=" + decodedPeak
                + " physicalVolume=unobserved " + stats
                + " pause=true seekMs=" + moved.positionMs + " afterDisable=" + pcmStats;
    }

    private static String playSharedContinuous(Instrumentation test, PlaybackService service, File cache) throws Exception {
        int seconds = 16, rate = 44100;
        File wav = ZiSanUsbChecks.writeQuietWav(new File(cache, "zisan-shared-source.wav"), seconds);
        QuietPeak peak = verifyQuietPcm(wav, rate, 16, 0.00025, true, seconds);
        Case input = new Case(wav, "ZISAN_SHARED_SERVICE", "audio/wav", rate, 16, 1, 0);
        JSONObject direct = ListeningMode.BIT_PERFECT.options(null);
        long begun = SystemClock.elapsedRealtime();
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(input.track()), 0, "", 1, direct));
        PlaybackService.State observed = await(test, service, s -> s.playing && s.presentedFrames > 0, true, 10000);
        long first = SystemClock.elapsedRealtime(), previousAt = first, previous = observed.presentedFrames;
        long minimum = Long.MAX_VALUE;
        long maxUnderruns = 0;
        while (SystemClock.elapsedRealtime() - first < 19000) {
            SystemClock.sleep(500);
            PlaybackService.State next = state(test, service);
            if (!next.error.isEmpty()) throw new AssertionError(next.error);
            if (!next.playing) break;
            observed = next;
            long now = SystemClock.elapsedRealtime();
            long delta = observed.presentedFrames - previous;
            minimum = Math.min(minimum, delta);
            maxUnderruns = Math.max(maxUnderruns, observed.sharedOutputClock.underruns);
            Bundle update = new Bundle();
            update.putString("stream", "\nZISAN_SHARED_SERVICE_WINDOW elapsedMs=" + (now - previousAt) +
                    " servicePositionMs=" + observed.positionMs + " deltaFrames=" + delta +
                    " head=" + observed.presentedFrames + " underruns=" + observed.sharedOutputClock.underruns + "\n");
            test.sendStatus(0, update);
            previousAt = now;
            previous = observed.presentedFrames;
        }
        PlaybackService.ProcessingFacts facts = observed.processingFacts;
        require(!facts.usbExclusive && usbAndroidType(facts.androidRouteType)
                && facts.audioTrackRate == rate && minimum > 0 && previous >= (seconds - 1L) * rate,
                "normal Android shared PCM completed >15s on actual USB route");
        return "ZISAN_SHARED_SERVICE sourceHz=44100 sourceBits=16 androidRouteType=" + facts.androidRouteType
                + " firstMs=" + (first - begun) + " completedObserved=" + previous
                + " minHalfSecFrames=" + minimum + " maxUnderruns=" + maxUnderruns + " peak=" + peak;
    }

    private static String playStudio1536(Instrumentation test, MainActivity activity, PlaybackService service, File cache, Bundle args) throws Exception {
        int seconds = Integer.parseInt(args.getString("usb_pcm1536_seconds", "4"));
        require(seconds >= 4 && seconds <= 300, "invalid studio PCM diagnostic duration");
        int sourceRate = Integer.parseInt(args.getString("usb_pcm_clock_source_hz", "48000"));
        require(sourceRate == 48000 || sourceRate == 44100, "invalid PCM sample-rate family");
        String policy = args.getString("usb_zisan_pcm_policy", "");
        require(policy.isEmpty() || "alt24".equals(policy) || "same-family".equals(policy),
                "select the expected ZiSan PCM policy");
        int requested = sourceRate * 32;
        int destination = "same-family".equals(policy) ? requested / 2 : requested;
        int expectedBits = "alt24".equals(policy) ? 24 : 32;
        StudioUsbFormatNoticeChecks notice = policy.isEmpty() ? null
                : new StudioUsbFormatNoticeChecks(test, activity, test.getTargetContext());
        if (notice != null) notice.screen();
        require(cache.getUsableSpace() > (long) seconds * (destination * 8L + sourceRate * 4L) + 32L * 1024 * 1024,
                "private cache needs enough room for the real 1.536 MHz PCM output");
        boolean line = "1".equals(args.getString("usb_analog_line"));
        boolean wireAudit = "1".equals(args.getString("usb_pcm1536_wire_audit"));
        boolean silenceControl = "1".equals(args.getString("usb_pcm1536_wire_silence"));
        require(!wireAudit || line && expectedBits == 32, "Sparse wire audit requires actual PCM32");
        require(!silenceControl || wireAudit, "PCM silence control requires sparse wire audit");
        File wav = fixedLineSource(cache, sourceRate, seconds, line, "zisan-studio-48k", silenceControl);
        QuietPeak peak = verifyQuietPcm(wav, sourceRate, 16, line ? .016 : .00025, true, seconds, silenceControl);
        String sourceSha256 = line ? testSha256(wav) : "";
        Case input = new Case(wav, "ZISAN_32X_STUDIO", "audio/wav", sourceRate, 16, 32, 0);
        JSONObject studio = new JSONObject().put("outputBits", 32);
        long begun = SystemClock.elapsedRealtime();
        long epoch = System.currentTimeMillis(), captured = SystemClock.elapsedRealtime();
        test.runOnMainSync(() -> {
            service.setUsbNativeDsd(false);
            if (line) service.setUsbExclusiveVolume(1f);
            if (wireAudit) service.enableDiagnosticSparseUsbPayload(997, 1499);
            if (seconds > 4) service.enableDiagnosticCaptureCompletion();
            service.setQueue(Collections.singletonList(input.track()), 0, PRESET, 32, studio);
        });
        if (line) publishAnalogOrigin(test, "pcm1536-line", begun, epoch, captured);
        PlaybackService.State first = await(test, service, s -> s.processingFacts.usbCompletedFrames > 0, true, 25000);
        PlaybackService.ProcessingFacts facts;
        if (!policy.isEmpty()) {
            SignalChainData.Entry transfer = SignalChainData.from(first).entries.get("android");
            String actualUi = UiStrings.f("PCM %1$s · %2$s 位\nUSB 已完成 %3$s 帧",
                    MainActivity.rate(destination), expectedBits, first.processingFacts.usbCompletedFrames);
            String adjustedUi = UiStrings.f("请求 %1$s · PCM %2$s 位，实际 %3$s · PCM %4$s 位",
                    MainActivity.rate(requested), 32, MainActivity.rate(destination), expectedBits);
            require(transfer != null && transfer.value.contains(actualUi) && transfer.value.contains(adjustedUi),
                    "signal chain omitted the true USB format or its requested PCM format");
            notice.checkVisible(adjustedUi);
        }
        if (seconds == 4) {
            PlaybackService.State observed = await(test, service,
                    s -> s.processingFacts.usbCompletedFrames >= (seconds - 1L) * destination, true, 25000);
            facts = observed.processingFacts;
        } else {
            PlaybackService.State observed = first;
            long deadline = begun + Math.max(45000L, seconds * 2200L);
            long lastAt = SystemClock.elapsedRealtime(), lastFrames = first.processingFacts.usbCompletedFrames;
            while (observed.lastStreamFacts == null || observed.playing || observed.preparing) {
                require(observed.error.isEmpty() && SystemClock.elapsedRealtime() < deadline,
                        observed.error + " studio PCM playback took too long");
                PlaybackService.ProcessingFacts progress = observed.processingFacts;
                long now = SystemClock.elapsedRealtime();
                Bundle update = new Bundle();
                update.putString("stream", "\nPCM1536_WINDOW ms=" + (now - begun)
                        + " windowMs=" + (now - lastAt) + " frames=" + (progress.usbCompletedFrames - lastFrames)
                        + " framesTotal=" + progress.usbCompletedFrames + " renderedTotal=" + progress.renderedOutputFrames
                        + " " + progress.usbStats + "\n");
                test.sendStatus(0, update);
                lastAt = now;
                lastFrames = progress.usbCompletedFrames;
                SystemClock.sleep(500);
                observed = state(test, service);
            }
            facts = observed.lastStreamFacts;
            if (notice != null) notice.checkStopped();
            require(facts.usbSessionStarts == 1 && facts.renderedOutputFrames == facts.usbCompletedFrames
                    && Math.abs(facts.usbCompletedFrames - (long) seconds * destination) < destination / 10,
                    "long PCM source clock/frame count differs from expected range: render="
                    + facts.renderedOutputFrames + " USB=" + facts.usbCompletedFrames + " sessions=" + facts.usbSessionStarts);
        }
        JSONObject wire = new JSONObject(facts.usbStats);
        if (wireAudit) {
            require("iso_urb_submitted".equals(wire.getString("payloadSparseTap")), "Missing sparse USB payload tap");
            var windows = wire.getJSONArray("payloadSparseWindows");
            require(windows.length() >= Math.min(seconds - 1, 120), "USB payload observation windows incomplete");
            for (int i = 1; i < windows.length() - 1; ++i) {
                var window = windows.getJSONArray(i);
                require(window.getLong(0) == (long) i * destination && window.getInt(1) >= 940,
                        "Sparse USB observations missed a source interval");
                for (int channel = 0; channel < 2; ++channel) {
                    double rms = window.getDouble(2 + channel), tone = window.getDouble(4 + channel);
                    require(silenceControl ? rms < -110 && tone < -110 : rms > -70 && tone > -65,
                            "Unexpected sample content at submitted USB OUT: " + window);
                }
            }
        }
        require(facts.sourceRate == sourceRate && facts.targetRate == destination && facts.usbRate == destination
                && facts.monitorRate == destination && facts.audioTrackRate == 0 && facts.usbBits == expectedBits
                && (policy.isEmpty() || facts.requestedUsbPcmRate == requested && facts.requestedUsbPcmBits == 32
                && facts.engineBits == expectedBits && facts.engineValidBits == expectedBits
                && facts.monitorBits == expectedBits && wire.getInt("subslotBytes") == 4)
                && facts.stages.size() > 0 && (line ? facts.usbModifiedPcmFrames == 0 && facts.usbGain == 1f
                        : facts.usbModifiedPcmFrames > 0) && !facts.usbPcmDigitalUnity
                && wire.getInt("alt") == (expectedBits == 24 ? 2 : 1) && wire.getInt("clockRate") == destination
                && wire.getBoolean("clockVerified") && wire.getLong("errors") == 0 && facts.usbUnderruns == 0
                && wire.getLong("outputQueueDrainsWhileFeeding") == 0,
                "actual normal DSP output differs from requested 32x/1536k: " + facts.usbStats);
        return "ZISAN_STUDIO_PCM1536 sourceHz=" + sourceRate + " expectedPolicy=" + policy
                + " requestedRate=" + requested + " actualRate=" + destination + " actualBits=" + expectedBits + " filter=" + facts.appliedPreset
                + " line=" + line + " wireAudit=" + wireAudit + " silenceControl=" + silenceControl
                + " inputSha256=" + sourceSha256 + " sourceSeconds=" + seconds + " submittedRenderedFrames=" + facts.renderedOutputFrames
                + " sessions=" + facts.usbSessionStarts + " completedFrames=" + facts.usbCompletedFrames + " stageCount=" + facts.stages.size()
                + " firstUsbMs=" + (first.processingFacts.usbFirstWriteMs) + " elapsedMs=" + (SystemClock.elapsedRealtime() - begun)
                + " gain=" + facts.usbGain + " originalPeak=" + peak + " " + facts.usbStats;
    }

    private static String playExclusiveFocus(Instrumentation test, PlaybackService service, Context target,
                                             File cache) throws Exception {
        int rate = 44100, seconds = 16;
        File wav = ZiSanUsbChecks.writeQuietWav(new File(cache, "zisan-focus.wav"), seconds);
        QuietPeak peak = verifyQuietPcm(wav, rate, 16, 0.00025, true, seconds);
        Case source = new Case(wav, "ZISAN_FOCUS", "audio/wav", rate, 16, 1, 0);
        test.runOnMainSync(() -> {
            service.setUsbNativeDsd(false);
            service.setUsbExclusiveVolume(1f);
            service.setQueue(Collections.singletonList(source.track()), 0, "", 1, ListeningMode.BIT_PERFECT.options(null));
        });
        PlaybackService.State start = await(test, service, s -> s.playing && s.processingFacts.usbPcmDigitalUnity, true, 8000);
        AudioManager manager = target.getSystemService(AudioManager.class);
        android.media.AudioAttributes notification = new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        android.media.AudioFocusRequest duck = new android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(notification).setOnAudioFocusChangeListener(ignored -> {}).build();
        android.media.AudioFocusRequest transientFocus = new android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(notification).setOnAudioFocusChangeListener(ignored -> {}).build();
        long duringDuck;
        require(manager.requestAudioFocus(duck) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED, "notification focus granted");
        try {
            SystemClock.sleep(800);
            PlaybackService.State now = state(test, service);
            duringDuck = now.processingFacts.usbCompletedFrames - start.processingFacts.usbCompletedFrames;
            require(now.playing && duringDuck >= rate / 2
                    && now.processingFacts.usbSessionStarts == start.processingFacts.usbSessionStarts,
                    "notification focus kept the same session continuously delivering PCM");
        } finally {
            manager.abandonAudioFocusRequest(duck);
        }
        require(manager.requestAudioFocus(transientFocus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED, "non-duck focus granted");
        PlaybackService.State paused;
        try {
            paused = await(test, service, s -> s.paused && !s.processingFacts.usbSessionActive, true, 3500);
        } finally {
            manager.abandonAudioFocusRequest(transientFocus);
        }
        PlaybackService.State resumed = await(test, service,
                s -> s.playing && s.processingFacts.usbSessionStarts > paused.processingFacts.usbSessionStarts
                        && s.processingFacts.usbCompletedFrames > paused.processingFacts.usbCompletedFrames + rate / 10, true, 3500);
        return "ZISAN_FOCUS duckCompletedFrames=" + duringDuck + " duckSessionRetained=true transientPaused=true"
                + " resumedPositionMs=" + resumed.positionMs + " sessions=" + resumed.processingFacts.usbSessionStarts
                + " sourcePeak=" + peak;
    }

    private static String playSourceDirect(Instrumentation test, PlaybackService service, File cache) throws Exception {
        int seconds = 16, rate = 44100;
        File wav = ZiSanUsbChecks.writeQuietWav(new File(cache, "zisan-source-direct.wav"), seconds);
        QuietPeak peak = verifyQuietPcm(wav, rate, 16, 0.00025, true, seconds);
        Case input = new Case(wav, "ZISAN_INTEGER_SOURCE", "audio/wav", rate, 16, 1, 0);
        JSONObject direct = ListeningMode.BIT_PERFECT.options(null);
        long begun = SystemClock.elapsedRealtime();
        test.runOnMainSync(() -> {
            service.setUsbNativeDsd(false);
            service.setUsbExclusiveVolume(1f); // This verified private tone is safe without digital attenuation.
            service.setQueue(Collections.singletonList(input.track()), 0, "", 1, direct);
        });
        PlaybackService.State observed = await(test, service, s -> s.processingFacts.usbPcmDigitalUnity, true, 12000);
        long started = SystemClock.elapsedRealtime();
        long previousAt = started, previousFrames = observed.processingFacts.usbCompletedFrames;
        long minimum = Long.MAX_VALUE;
        while (observed.playing && SystemClock.elapsedRealtime() - started < 20000) {
            SystemClock.sleep(500);
            PlaybackService.State next = state(test, service);
            if (!next.error.isEmpty()) throw new AssertionError(next.error);
            if (!next.playing) break;
            observed = next;
            long now = SystemClock.elapsedRealtime();
            long frames = observed.processingFacts.usbCompletedFrames, delta = frames - previousFrames;
            minimum = Math.min(minimum, delta);
            Bundle update = new Bundle();
            update.putString("stream", "\nZISAN_DIRECT_WINDOW windowMs=" + (now - previousAt)
                    + " frames=" + delta + " total=" + frames + " " + observed.processingFacts.usbStats + "\n");
            test.sendStatus(0, update);
            previousAt = now;
            previousFrames = frames;
        }
        PlaybackService.ProcessingFacts facts = observed.processingFacts;
        JSONObject stats = new JSONObject(facts.usbStats);
        require(previousFrames >= (seconds - 1L) * rate && minimum > 0 && facts.usbPcmSourceDirect
                && facts.usbPcmDigitalUnity && facts.usbModifiedPcmFrames == 0 && facts.audioTrackRate == 0
                && stats.getInt("clockRate") == rate && stats.getInt("bits") == 32 && stats.getInt("alt") == 1
                && facts.sourceBits == 16 && facts.usbPcm16In32
                && stats.getLong("errors") == 0 && stats.getLong("outputQueueDrainsWhileFeeding") == 0
                && facts.usbUnderruns == 0 && facts.usbSessionStarts == 1,
                "original integer PCM stable at DAC: " + facts.usbStats);
        return "ZISAN_44100_SOURCE_DIRECT clock=44100 sourceBits=16 wireBits=32 exactPcm16Widening=true gainDb=0 originalPeak=" + peak
                + " firstUsbMs=" + (started - begun) + " minHalfSecondFrames=" + minimum
                + " lastObservedCompletedFrames=" + previousFrames + " " + facts.usbStats;
    }

    private static String pcmPayloadAudit(Instrumentation test, PlaybackService service, File cache, Bundle args)
            throws Exception {
        int bits = Integer.parseInt(args.getString("usb_pcm_payload_bits", "16"));
        int rate = Integer.parseInt(args.getString("usb_pcm_payload_rate", bits == 16 ? "44100" : "48000"));
        require(rate == 44100 || rate == 48000, "payload reference rate must be 44100 or 48000");
        require(bits == 16 || bits == 32, "select ZiSan alt3 (16) or alt1 (32-bit container, 24 active bits)");
        int seconds = 16, span = rate / 2;
        boolean cue = "1".equals(args.getString("usb_pcm_payload_cue"));
        boolean reference16 = "1".equals(args.getString("usb_pcm_payload_reference16"));
        boolean analog = reference16 || "1".equals(args.getString("usb_pcm_payload_analog"));
        int signalBits = reference16 ? 16 : bits;
        boolean forceAlt3 = "1".equals(args.getString("usb_pcm_payload_force_alt3"));
        require(!forceAlt3 || bits == 16, "original alt3 control requires a real 16-bit source");
        int expectedBits = forceAlt3 ? 16 : 32;
        int expectedAlt = forceAlt3 ? 3 : 1;
        String toneSet = args.getString("usb_pcm_payload_tones", "default");
        require(toneSet.equals("default") || toneSet.equals("alt") && analog,
                "alternate tones are reserved for the line capture");
        int leftHz = toneSet.equals("alt") ? 733 : 997, rightHz = toneSet.equals("alt") ? 1867 : 1499;
        File file = new File(cache, "zisan-payload.wav");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file.toPath())))) {
            int block = bits / 4, size = seconds * rate * block;
            ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(0x46464952).putInt(size + 36).putInt(0x45564157).putInt(0x20746d66);
            header.putInt(16).putShort((short) 1).putShort((short) 2).putInt(rate).putInt(rate * block);
            header.putShort((short) block).putShort((short) bits).putInt(0x61746164).putInt(size);
            out.write(header.array());
            for (int n = 0; n < seconds * rate; n++) {
                int l = payloadTestSample(n, rate, signalBits, false, analog, leftHz), r = payloadTestSample(n, rate, signalBits, true, analog, rightHz);
                if (bits == 16) {
                    out.writeShort(Short.reverseBytes((short) (l >> 16)));
                    out.writeShort(Short.reverseBytes((short) (r >> 16)));
                } else {
                    out.writeInt(Integer.reverseBytes(l));
                    out.writeInt(Integer.reverseBytes(r));
                }
            }
        }
        List<MusicLibrary.Track> tracks;
        if (cue) {
            ArrayList<MusicLibrary.Track> entries = new ArrayList<>();
            for (int index = 0; index < 2; index++)
                entries.add(new MusicLibrary.Track("PAYLOAD_CUE_" + index, Uri.fromFile(file), "payload cue " + index,
                        "", "", 8000, rate, bits, "audio/wav", null, "", index + 1, 0, false,
                        0, 0, file.getName(), index * 600L, (index + 1) * 600L));
            tracks = entries;
        } else {
            tracks = Collections.singletonList(new Case(file, "PAYLOAD_PCM", "audio/wav", rate, bits, 1, 0).track());
        }
        JSONObject settings = ListeningMode.BIT_PERFECT.options(null);
        long[] origin = new long[3];
        test.runOnMainSync(() -> {
            service.enableDiagnosticUsbPayload();
            if (forceAlt3) service.forceDiagnosticUsbPcm16Endpoint();
            service.setUsbNativeDsd(false);
            service.setUsbExclusiveVolume(1f);
            if (analog) {
                origin[0] = SystemClock.elapsedRealtime();
                origin[1] = System.currentTimeMillis();
                origin[2] = SystemClock.elapsedRealtime();
            }
            service.setQueue(tracks, 0, "", 1, settings);
        });
        if (analog) {
            publishAnalogOrigin(test, "pcm" + bits, origin[0], origin[1], origin[2]);
            PlaybackService.State started = await(test, service,
                    value -> value.processingFacts.usbCompletedFrames > 0, true, 12000);
            var actual = started.processingFacts;
            var first = new JSONObject(actual.usbStats);
            Bundle capture = new Bundle();
            capture.putString("stream", "\nZISAN_PAYLOAD_CLOCK rate=" + rate + " bits=" + bits
                    + " actualClock=" + first.getInt("clockRate") + " clockVerified=" + first.getBoolean("clockVerified")
                    + " alt=" + first.getInt("alt") + " actualBits=" + first.getInt("bits")
                    + " firstCompletionObservedElapsedMs=" + SystemClock.elapsedRealtime()
                    + " relativeWriterFirstMs=" + actual.usbFirstWriteMs + " completedFrames=" + actual.usbCompletedFrames
                    + " originElapsedMs=" + origin[0] + " originEpochMs=" + origin[1] + " originElapsedAfterMs=" + origin[2]
                    + " reference16=" + reference16 + " leftHz=" + leftHz + " rightHz=" + rightHz + "\n");
            test.sendStatus(0, capture);
        }
        if (cue) {
            PlaybackService.State next = await(test, service, value -> value.track != null
                    && "PAYLOAD_CUE_1".equals(value.track.id) && value.processingFacts.usbCompletedFrames >= rate * 8L,
                    true, 25000);
            require(next.processingFacts.usbSessionStarts == 1, "CUE boundary changed native USB sessions");
        }
        PlaybackService.State ended = await(test, service, value -> value.lastStreamFacts != null
                && !value.playing && !value.preparing, false, 40000);
        PlaybackService.ProcessingFacts facts = ended.lastStreamFacts;
        JSONObject stats = new JSONObject(facts.usbStats);
        require(facts.usbSessionStarts == 1 && facts.usbCompletedFrames == seconds * (long) rate &&
                facts.usbUnderruns == 0 && stats.getLong("errors") == 0 && stats.getInt("clockRate") == rate &&
                stats.getInt("alt") == expectedAlt && stats.getInt("bits") == expectedBits &&
                facts.sourceBits == bits && facts.usbPcm16In32 == (bits == 16 && !forceAlt3)
                && facts.usbPcmDigitalUnity && facts.usbModifiedPcmFrames == 0 && stats.getInt("subslotBytes") == 4 &&
                "iso_urb_submitted".equals(stats.getString("payloadTap")), "Incorrect native audit transport: " + stats);
        org.json.JSONArray windows = stats.getJSONArray("payloadWindows");
        require(windows.length() == seconds * 2, "missing complete payload windows: " + windows.length());
        for (int window = 0; window < windows.length(); ++window) {
            long hash = 0xcbf29ce484222325L;
            int[] nonzero = new int[2], negative = new int[2];
            for (int frame = 0; frame < span; ++frame) {
                for (int channel = 0; channel < 2; ++channel) {
                    int sample = payloadTestSample(window * span + frame, rate, signalBits, channel == 1, analog,
                            channel == 0 ? leftHz : rightHz);
                    if (sample != 0) nonzero[channel]++;
                    if (sample < 0) negative[channel]++;
                    for (int shift = 0; shift < 32; shift += 8)
                        hash = (hash ^ ((sample >>> shift) & 255)) * 0x100000001b3L;
                }
            }
            org.json.JSONArray actual = windows.getJSONArray(window);
            require(Long.toUnsignedString(hash).equals(actual.getString(0)) && actual.getInt(1) == span &&
                    actual.getInt(2) == nonzero[0] && actual.getInt(3) == nonzero[1] &&
                    actual.getInt(4) == negative[0] && actual.getInt(5) == negative[1] &&
                    actual.getInt(6) == 31 && actual.getInt(7) == 31,
                    "USB waveform differs in half-second window " + window + " " + actual);
        }
        return "ZISAN_ISO_PAYLOAD rate=" + rate + " bits=" + bits + " sameSourceCue=" + cue
                + " wireBits=" + expectedBits + " exactPcm16Widening=" + facts.usbPcm16In32
                + " forceAlt3=" + forceAlt3 + " reference16=" + reference16 + " signalBits=" + signalBits + " toneSet=" + toneSet
                + " leftHz=" + leftHz + " rightHz=" + rightHz + " analog=" + analog + (analog ? " sourcePeakLimitDbfs=-36 fadeInMs=1000" : "")
                + " intervals=" + windows.length() + " every100msBothChannels=true windowsWireMatch=true"
                + " submitted=" + stats.getLong("submittedFrames") + " completed=" + facts.usbCompletedFrames
                + " sessions=" + facts.usbSessionStarts + " " + stats;
    }

    private static int payloadTestSample(int frame, int rate, int width, boolean right, boolean analog, int hz) {
        double piano = Math.sin(2.0 * Math.PI * frame * hz / rate + (right ? .8 : 0.1));
        double taper = Math.min(1.0, Math.min(frame, rate * 16 - frame - 1) * 400.0 / rate);
        if (analog) {
            int fullScale = width == 16 ? 32767 : 8388607;
            int peak = (int) Math.floor(fullScale * 0.015848931924611134); // -36 dBFS
            if (right) peak = peak * 3 / 4;
            double fade = Math.min(taper, (double) frame / rate);
            return (int) Math.round(fade * piano * peak) << (width == 16 ? 16 : 8);
        }
        return width == 16 ? (int) Math.round(taper * piano * (right ? 3 : 4)) << 16
                : (int) Math.round(taper * piano * (right ? 701 : 911)) << 8;
    }

    private static void publishAnalogOrigin(Instrumentation test, String route, long elapsedBefore,
                                            long epoch, long elapsedAfter) {
        Bundle origin = new Bundle();
        origin.putString("stream", "\nZISAN_ANALOG_ORIGIN route=" + route + " epochMs=" + epoch
                + " elapsedMs=" + elapsedBefore + " elapsedAfterClockMs=" + elapsedAfter
                + " clockCaptureMs=" + (elapsedAfter - elapsedBefore) + "\n");
        test.sendStatus(0, origin);
    }

    private static String playPcmNativeDsd(Instrumentation test, PlaybackService service, UsbDevice device,
                                           File cache, Bundle args) throws Exception {
        boolean checkLongLimit = "1".equals(args.getString("usb_pcm_native_long_limit"));
        int rate = Integer.parseInt(args.getString("usb_pcm_native_rate", "44100"));
        int level = Integer.parseInt(args.getString("usb_pcm_native_level", checkLongLimit ? "1024" : "64"));
        int length = Integer.parseInt(args.getString("usb_pcm_native_seconds", checkLongLimit ? "90" : "12"));
        String backend = args.getString("usb_pcm_native_backend", "cpu");
        require((rate == 44100 || rate == 48000) && length >= 8 && length <= 300
                && (level == 64 || level == 128 || level == 256 || level == 512 || level == 1024)
                && ("cpu".equals(backend) || "adreno".equals(backend) || "auto".equals(backend)),
                "unsupported fixture parameters");
        int target = rate * level;
        require(UsbExclusive.nativeDsdRateSupported(device, target), "DAC does not support the requested native DSD rate");
        String codec = args.getString("usb_pcm_native_codec", "");
        String cue = args.getString("usb_pcm_native_cue", "");
        boolean joinedCue = "1".equals(args.getString("usb_pcm_native_cue_join"));
        require(!joinedCue || !cue.isEmpty() && level == 64 && !checkLongLimit,
                "joined CUE check requires WAV/FLAC and native DSD64");
        require(codec.isEmpty() || (codec.equals("mp3") || codec.equals("aac")) && cue.isEmpty() && rate == 44100,
                "compressed fixture requires 44.1 kHz and no CUE");
        require(cue.isEmpty() || "wav".equals(cue) || "flac".equals(cue), "choose wav or flac for the CUE diagnostic");
        require(!checkLongLimit || length >= 90 && level == 1024 && cue.isEmpty() && codec.isEmpty()
                && "cpu".equals(backend), "long-start policy check needs a fixed stereo WAV, 90s+, DSD1024 and CPU");
        File wave = ZiSanUsbChecks.writeQuietWav(new File(cache, "pcm-to-native-quiet.wav"), rate, length);
        File input = wave;
        int duration = length;
        long decodedFrames = 0;
        int decodedBits = 16;
        String expectedDecoder = "";
        final String mime = codec.equals("mp3") ? "audio/mpeg" : codec.equals("aac") ? "audio/mp4" : "audio/wav";
        Object peak;
        if (!codec.isEmpty()) {
            String suffix = codec.equals("mp3") ? "mp3" : "m4a";
            input = new File(cache, "native-quiet." + suffix);
            try (InputStream asset = test.getContext().getAssets().open("usb-native-dsd-quiet." + suffix)) {
                Files.copy(asset, input.toPath());
            }
            File decoded = File.createTempFile("native-decoded-proof-", ".wav", cache);
            PlatformPcmDecoder.Decoded proof = PlatformPcmDecoder.decode(
                    test.getTargetContext(), Uri.fromFile(input), decoded);
            try (RandomAccessFile pcm = new RandomAccessFile(decoded, "r")) {
                PcmTrackOutput.Wave source = PcmTrackOutput.Wave.readInput(pcm);
                require(source.rate == rate && source.channels == 2 && source.bits == proof.bits
                        && (source.bits == 16 || source.floating && source.bits == 32),
                        "verified decoded 44.1 kHz stereo PCM");
                decodedFrames = source.frames;
                decodedBits = source.bits;
                expectedDecoder = proof.decoder;
                duration = (int) (source.frames / rate);
                double max = 0;
                pcm.seek(source.offset);
                for (long sample = 0; sample < source.frames * 2; ++sample) {
                    double value = source.floating ? Float.intBitsToFloat(Integer.reverseBytes(pcm.readInt()))
                            : Short.reverseBytes(pcm.readShort()) / 32768.0;
                    require(Double.isFinite(value) && Math.abs(value) <= .0003, "compressed fixture must stay extremely quiet");
                    max = Math.max(max, Math.abs(value));
                }
                require(max >= .00004, "compressed fixture must have actual audio");
                peak = max;
            }
        } else if ("flac".equals(cue)) {
            require(rate == 44100, "the fixed FLAC diagnostic uses 44.1 kHz");
            input = new File(cache, "native-quiet.flac");
            try (java.io.InputStream asset = test.getContext().getAssets().open("usb-native-dsd-quiet-16.flac")) {
                Files.copy(asset, input.toPath());
            }
            wave = File.createTempFile("native-check-flac-", ".wav", cache);
            FlacPcm.decode(input, wave);
            try (RandomAccessFile file = new RandomAccessFile(wave, "r")) {
                duration = (int) (PcmTrackOutput.Wave.read(file).frames / rate);
            }
            require(duration >= 4, "FLAC fixture too short");
            peak = verifyQuietPcm(wave, rate, 16, 0.00025, false, duration);
        } else {
            peak = verifyQuietPcm(wave, rate, 16, 0.00025, true, duration);
        }
        final int playbackSeconds = cue.isEmpty() ? duration : duration - 2;
        long sourceFrames = decodedFrames > 0 ? decodedFrames : (long) rate * playbackSeconds;
        final MusicLibrary.Track sample = cue.isEmpty()
                ? new Case(input, "PCM_TO_NATIVE_DSD", mime, rate, decodedBits, 1, target).track()
                : new MusicLibrary.Track("CUE_TO_NATIVE_DSD", Uri.fromFile(input), "CUE native DSD", "", "",
                    playbackSeconds * 1000L, rate, 16, "flac".equals(cue) ? "audio/flac" : "audio/wav", null,
                    "", 1, 0, false, 0, 0, input.getName(), 75, (duration - 1) * 75L);
        List<MusicLibrary.Track> samples = Collections.singletonList(sample);
        MusicLibrary.Track joinedSecond = null;
        if (joinedCue) {
            int cut = 1 + playbackSeconds / 2;
            MusicLibrary.Track firstCue = new MusicLibrary.Track(sample.id + "-1", sample.uri, "CUE native DSD 1",
                    "", "", (cut - 1) * 1000L, rate, 16, sample.mimeType, null,
                    "", 1, 0, false, 0, 0, input.getName(), 75, cut * 75L);
            joinedSecond = new MusicLibrary.Track(sample.id + "-2", sample.uri, "CUE native DSD 2",
                    "", "", (duration - 1 - cut) * 1000L, rate, 16, sample.mimeType, null,
                    "", 2, 0, false, 0, 0, input.getName(), cut * 75L, (duration - 1) * 75L);
            samples = java.util.Arrays.asList(firstCue, joinedSecond);
        }
        final List<MusicLibrary.Track> queue = samples;
        JSONObject effects = new JSONObject().put("dsdMultiple", level).put("pcmBackend", backend)
                .put("sdmExecution", args.getString("usb_pcm_native_sdm", "auto"));
        if ("1".equals(args.getString("usb_pcm_native_bit_compare")))
            comparePcmNativeSdm(cache, rate, level);
        long start = SystemClock.elapsedRealtime();
        long startupLimit = start + (checkLongLimit ? 90000L : Math.max(15000L, playbackSeconds * (long) Math.max(2000, level * 7)));
        test.runOnMainSync(() -> {
            service.setUsbNativeDsd(true);
            if (joinedCue) {
                service.setShuffle(false);
                service.setRepeat(0);
            }
            service.setQueue(queue, 0, "", 1, effects);
        });
        PlaybackService.State first = state(test, service);
        long observedUsbSessions = 0, observedUsbWords = 0, maxGenerated = 0, maxCached = 0;
        while (!first.processingFacts.usbNativeDsdActive || first.processingFacts.usbCompletedFrames == 0) {
            observedUsbSessions = Math.max(observedUsbSessions, first.processingFacts.usbSessionStarts);
            observedUsbWords = Math.max(observedUsbWords, first.processingFacts.usbCompletedFrames);
            maxGenerated = Math.max(maxGenerated, first.processingFacts.producedDsdFrames);
            maxCached = Math.max(maxCached, first.renderedFrames);
            if (checkLongLimit && !first.error.isEmpty()) {
                require(first.error.contains("无法连续供给 USB DAC") && first.error.contains("较低倍率"),
                        "expected actionable DSD1024 throughput error, actual: " + first.error);
                require(observedUsbSessions == 0 && observedUsbWords == 0 && !first.processingFacts.usbSessionActive
                        && !first.preparing && !first.playing && first.outputDevice.isEmpty(),
                        "slow conversion left an active or previously opened USB audio session");
                long stoppedMs = SystemClock.elapsedRealtime() - start;
                require(maxCached >= target / 32L && maxCached <= 6L * target / 32,
                        "expected a measured bounded buffer, got " + maxCached + " USB words");
                String recovery = verifyPcmRecovery(test, service, cache, rate);
                return "PCM_DSD1024_LONG policy=actionable_rejection rate=" + rate
                        + " sourceSeconds=" + playbackSeconds + " wallMs=" + stoppedMs + " maxGeneratedBits=" + maxGenerated
                        + " maxBufferedWords=" + maxCached + " priorSessions=" + observedUsbSessions
                        + " priorCompletedWords=" + observedUsbWords + " error=" + first.error + "\n" + recovery;
            }
            require(first.error.isEmpty() && SystemClock.elapsedRealtime() < startupLimit,
                    first.error + " USB first frame timed out, generated=" + first.processingFacts.producedDsdFrames);
            Bundle event = new Bundle();
            event.putString("stream", "\nPCM_DSD_STARTUP ms=" + (SystemClock.elapsedRealtime() - start)
                    + " sourceAudioFrames=" + first.renderedFrames + " buffered=" + first.processingFacts.bufferedMonitorFrames
                    + " producedDsdBits=" + first.processingFacts.producedDsdFrames + " status=" + first.message + "\n");
            test.sendStatus(0, event);
            SystemClock.sleep(checkLongLimit ? 200 : 500);
            first = state(test, service);
        }
        long firstMs = SystemClock.elapsedRealtime() - start;
        PlaybackService.ProcessingFacts begun = first.processingFacts;
        require(begun.firstOutputSourcePcmFrames > 0 && begun.firstOutputSourcePcmFrames < sourceFrames,
                "first native output must be prepared before PCM EOF");
        long waitUntil = SystemClock.elapsedRealtime() + Math.max(30000L, playbackSeconds * 2500L);
        PlaybackService.State finalState = first;
        boolean switchedCue = false;
        if (joinedCue) require(first.track != null && queue.get(0).id.equals(first.track.id)
                        && first.durationMs == queue.get(0).durationMs,
                "joined CUE must start on the first track and expose its own duration");
        while (finalState.lastStreamFacts == null || finalState.playing || finalState.preparing) {
            require(finalState.error.isEmpty() && SystemClock.elapsedRealtime() < waitUntil,
                    finalState.error + " USB stream took too long");
            PlaybackService.ProcessingFacts current = finalState.processingFacts;
            if (joinedSecond != null && finalState.track != null && joinedSecond.id.equals(finalState.track.id)
                    && !switchedCue) {
                require(current.usbNativeDsdActive && current.usbSessionStarts == 1
                                && finalState.durationMs == joinedSecond.durationMs
                                && finalState.positionMs < joinedSecond.durationMs,
                        "CUE boundary did not retain the raw USB stream and reset relative progress");
                switchedCue = true;
            }
            Bundle event = new Bundle();
            event.putString("stream", "\nPCM_DSD_WINDOW ms=" + (SystemClock.elapsedRealtime() - start)
                    + " words=" + current.usbCompletedFrames + " generatedBits=" + current.producedDsdFrames
                    + " bufferUnderruns=" + current.monitorUnderruns + " usbUnderruns=" + current.usbUnderruns
                    + " " + current.usbStats + "\n");
            test.sendStatus(0, event);
            SystemClock.sleep(500);
            finalState = state(test, service);
        }
        require(!joinedCue || switchedCue, "no active second CUE track observed");
        PlaybackService.ProcessingFacts finalFacts = finalState.lastStreamFacts;
        JSONObject stats = new JSONObject(finalFacts.usbStats);
        long words = sourceFrames * level / 32;
        require(finalFacts.sourceRate == rate && finalFacts.sourceBits == decodedBits
                && (decodedBits == 16 ? "pcm16" : "float32").equals(finalFacts.inputSampleFormat)
                && (codec.isEmpty() || expectedDecoder.equals(finalFacts.sourceDecoder)) && begun.usbNativeDsdRate == target
                && finalFacts.usbCompletedFrames == words && finalFacts.audioTrackRate == 0
                && stats.getInt("clockRate") == target / 32 && stats.getInt("alt") == 4
                && stats.getInt("dsdRate") == target && "DSD_U32_BE".equals(stats.getString("format"))
                && stats.getBoolean("clockVerified") && stats.getLong("errors") == 0
                && stats.getLong("outputQueueDrainsWhileFeeding") == 0
                && finalFacts.monitorUnderruns == 0 && finalFacts.usbUnderruns == 0 && finalFacts.usbSessionStarts == 1,
                "incorrect final native USB transport: sourceRate=" + finalFacts.sourceRate + " sourceBits=" + finalFacts.sourceBits
                    + " inputSampleFormat=" + finalFacts.inputSampleFormat + " activeDsdRate=" + finalFacts.usbNativeDsdRate
                    + " completed=" + finalFacts.usbCompletedFrames + " expected=" + words
                    + " audioTrackRate=" + finalFacts.audioTrackRate + " bufferUnderruns=" + finalFacts.monitorUnderruns
                    + " usbUnderruns=" + finalFacts.usbUnderruns + " sessions=" + finalFacts.usbSessionStarts
                    + " finalStats=" + stats);
        return (checkLongLimit ? "PCM_DSD1024_LONG policy=sustained_output " : "") + "PCM_TO_NATIVE_DSD source=" + rate + " target=" + target + " cue=" + cue + " codec=" + codec + " decoder=" + finalFacts.sourceDecoder
                + " joinedCue=" + joinedCue + " switchedCue=" + switchedCue
                + " sourceFrames=" + sourceFrames + " firstUsbObservedMs=" + firstMs
                + " firstBlockMs=" + begun.firstPcmBlockMs + " firstTransportMs=" + begun.firstTransportMs
                + " sdmModulator=" + finalFacts.appliedSdmModulator
                + " sourceFirMs=" + finalFacts.pcmDsdFirMs + " modulationMs=" + finalFacts.pcmDsdModulationMs
                + " modulationThreads=" + finalFacts.pcmDsdModulationThreads
                + " firSimdOutputs=" + finalFacts.pcmDsdFirSimdOutputs
                + " overlapBlocks=" + finalFacts.pcmDsdOverlappedBlocks
                + " wallMs=" + (SystemClock.elapsedRealtime() - start)
                + " sourceFramesAtFirst=" + begun.firstOutputSourcePcmFrames + " sourcePeak=" + peak
                + " bufferUnderruns=" + finalFacts.monitorUnderruns + " usbUnderruns=" + finalFacts.usbUnderruns
                + " sessions=" + finalFacts.usbSessionStarts + " stats=" + stats;
    }

    private static String verifyPcmRecovery(Instrumentation test, PlaybackService service, File cache, int rate)
            throws Exception {
        File fixture = ZiSanUsbChecks.writeQuietWav(new File(cache, "native-raw-limit-pcm-recovery.wav"), rate, 4);
        verifyQuietPcm(fixture, rate, 16, .00025, true, 4);
        MusicLibrary.Track recovery = new Case(fixture, "DSD1024_LIMIT_RECOVERY", "audio/wav", rate, 16, 1, 0).track();
        final JSONObject effects = ListeningMode.BIT_PERFECT.options(null);
        test.runOnMainSync(() -> {
            service.setUsbNativeDsd(false);
            service.setQueue(Collections.singletonList(recovery), 0, "", 1, effects);
        });
        PlaybackService.State result = await(test, service, state -> state.track != null
                && recovery.id.equals(state.track.id) && state.processingFacts.usbCompletedFrames >= rate / 2,
                true, 12000);
        PlaybackService.ProcessingFacts facts = result.processingFacts;
        JSONObject stats = new JSONObject(facts.usbStats);
        require(facts.sourceRate == rate && facts.usbRate == rate && facts.usbSessionStarts == 1
                && facts.usbUnderruns == 0 && !facts.usbNativeDsdActive && facts.audioTrackRate == 0
                && stats.getBoolean("clockVerified") && "PCM".equals(stats.getString("format"))
                && stats.getLong("errors") == 0, "the DAC did not recover ordinary source-rate PCM: " + stats);
        return "PCM_DSD1024_RECOVERY clock=" + rate + " completed=" + facts.usbCompletedFrames + " " + stats;
    }

    private static void comparePcmNativeSdm(File cache, int rate, int level) throws Exception {
        File source = ZiSanUsbChecks.writeQuietWav(new File(cache, "native-sdm-digital-control.wav"), rate, 1);
        int sourceFrames = 4099, carrier = rate * level / 32;
        int words = sourceFrames * level / 32;
        File[] output = {File.createTempFile("native-reference-", ".raw", cache),
                File.createTempFile("native-auto-", ".raw", cache)};
        JSONObject last = null;
        try (android.os.ParcelFileDescriptor in = android.os.ParcelFileDescriptor.open(source,
                android.os.ParcelFileDescriptor.MODE_READ_ONLY)) {
            for (int mode = 0; mode < output.length; ++mode) {
                try (android.os.ParcelFileDescriptor out = android.os.ParcelFileDescriptor.open(output[mode],
                        android.os.ParcelFileDescriptor.MODE_READ_WRITE)) {
                    last = new JSONObject(NativeDsp.renderWithTypedEq(in.getFd(), out.getFd(), 0, carrier, level,
                            StudioBank.dsdPreset(new JSONObject()), 0, 0, "off", null, -1, 0, 0, "none", 0,
                            "cpu", 32, ignored -> {}, null, null, 0, 0, 0, "", "", 0, false,
                            words, 0, ignored -> {}, 0, sourceFrames, mode == 0 ? "reference" : "auto", false, null, -1));
                    require(last.getLong("generatedDsdFrames") == (long) sourceFrames * level
                            && output[mode].length() == 44 + words * 8L, "DSD comparison length");
                }
            }
            require(java.util.Arrays.equals(Files.readAllBytes(output[0].toPath()),
                    Files.readAllBytes(output[1].toPath())), "ARM fast path changed the original raw DSD bits " + last);
        }
    }

    private static String playNativeRemodulated(Instrumentation test, PlaybackService service, Context target,
                                                File cache, Bundle args) throws Exception {
        String backend = args.getString("usb_native_dsd1024_backend", "cpu");
        require("cpu".equals(backend) || "adreno".equals(backend), "choose cpu or adreno");
        int seconds = Integer.parseInt(args.getString("usb_native_dsd1024_seconds", "18"));
        require(seconds >= 10 && seconds <= 300, "use 10–300 seconds of fixed low-level tone");
        boolean line = "1".equals(args.getString("usb_analog_line"));
        File input = fixedLineSource(cache, 44100, seconds, line, "raw-dsd1024-fade");
        QuietPeak peak = verifyQuietPcm(input, 44100, 16, line ? .016 : .00025, true, seconds);
        String inputSha = line ? testSha256(input) : "";
        LocalAudio audio = new LocalAudio(target.getContentResolver(), cache);
        File dsf = new File(target.getCacheDir(), (line ? "zisan-qa-997-1499-db36-dsd64-v1-" : "zisan-qa-fixed-tone-dsd64-v2-") + seconds + ".dsf");
        File digestFile = new File(target.getCacheDir(), dsf.getName() + ".sha256");
        String hash;
        if (dsf.isFile() && digestFile.isFile()) {
            hash = testSha256(dsf);
            require(hash.equals(new String(Files.readAllBytes(digestFile.toPath()), java.nio.charset.StandardCharsets.US_ASCII)), "cached generated DSF SHA-256 mismatch");
        } else {
            LocalAudio.Rendered encoded = audio.renderDsd(Uri.fromFile(input), 64);
            Files.move(encoded.wav.toPath(), dsf.toPath(), StandardCopyOption.REPLACE_EXISTING);
            hash = testSha256(dsf);
            Files.write(digestFile.toPath(), hash.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        if ("1".equals(args.getString("usb_analog_fixture_only"))) {
            LocalAudio.DsdSource verified = audio.sourceDsd(Uri.fromFile(dsf));
            require(verified != null && verified.channels == 2 && verified.dsdRate == 2822400
                            && verified.level == 64 && Math.abs(verified.frames - 300L * verified.dsdRate) < verified.dsdRate / 10L,
                    "verified cached stereo DSD64 fixture spans 300 seconds");
            return "ZISAN_ANALOG_FIXTURE sourceSha256=" + hash + " inputPcmSha256=" + inputSha
                    + " sourceFrames=" + verified.frames + " durationMs=" + verified.frames * 1000L / verified.dsdRate
                    + " bytes=" + dsf.length() + " filename=" + dsf.getName() + " playback=false";
        }
        // Verify the audible band with a fixed short control, without first
        // generating a multi-gigabyte DSD1024 file for a five-minute stream.
        File proof = fixedLineSource(cache, 44100, 1, line, "proof-signal");
        LocalAudio.Rendered proof64 = audio.renderDsd(Uri.fromFile(proof), 64);
        LocalAudio.Rendered remodulated;
        try {
            remodulated = audio.renderDsd(Uri.fromFile(proof64.wav), 1024);
        } finally {
            Files.deleteIfExists(proof64.wav.toPath());
        }
        double peakAfter;
        try {
            File decoded = new File(cache, "remodulated-peak.wav");
            require(decoded.createNewFile(), "create private peak file");
            peakAfter = ZiSanUsbChecks.verifyDecodedPeak(remodulated.wav, decoded, line ? .035 : .001);
        } finally {
            Files.deleteIfExists(remodulated.wav.toPath());
        }
        LocalAudio.DsdSource identity = audio.sourceDsd(Uri.fromFile(dsf));
        require(identity != null && identity.channels == 2 && identity.dsdRate == 2822400 && identity.level == 64,
                "verified real stereo DSD64 source");
        long duration = identity.frames * 1000 / identity.dsdRate;
        MusicLibrary.Track source = new MusicLibrary.Track("DSF_64_TO_RAW_1024", Uri.fromFile(dsf), "DSD64 fixed quiet tone",
                "", "", duration, identity.pcmRate, 1, "audio/dsf", null, "", 0, 0, false, identity.dsdRate, identity.level);
        JSONObject settings = new JSONObject().put("dsdMultiple", 1024).put("pcmBackend", backend);
        String prerollOption = args.getString("usb_dsd_preroll_ms");
        int prerollMs = prerollOption == null ? 4200 : Integer.parseInt(prerollOption);
        require(prerollMs == 0 || prerollMs == 350 || prerollMs == 4200, "DSD diagnostics accept 0, 350 or 4200 ms");
        boolean disableAdpf = "1".equals(args.getString("usb_adpf_disable"));
        boolean requireAdpf = "1".equals(args.getString("usb_adpf_require"));
        require(!disableAdpf || !requireAdpf, "conflicting ADPF diagnostic arguments");
        long begun = SystemClock.elapsedRealtime();
        long originEpoch = System.currentTimeMillis();
        long originElapsedAfterClock = SystemClock.elapsedRealtime();
        test.runOnMainSync(() -> {
            service.setUsbNativeDsd(true);
            if (prerollOption != null) service.setDiagnosticDsdPreroll(prerollMs);
            if (disableAdpf) service.disableDiagnosticDspHints();
            service.setQueue(Collections.singletonList(source), 0, "", 1, settings);
        });
        publishAnalogOrigin(test, "dsd1024-" + backend + (line ? "-line" : ""), begun, originEpoch, originElapsedAfterClock);
        PlaybackService.State first = state(test, service);
        long startupDeadline = begun + 55000;
        while (!first.processingFacts.usbNativeDsdActive || first.processingFacts.usbCompletedFrames == 0) {
            PlaybackService.ProcessingFacts progress = first.processingFacts;
            Bundle update = new Bundle();
            update.putString("stream", String.format(java.util.Locale.ROOT,
                    "\nZISAN_RAW_STARTUP backend=%s wallMs=%d firstBlockMs=%d firstSourceFrames=%d sourceRead=%d generated=%d buffered=%d/%d rolling=%.4f cumulative=%.4f gate=%.4f gpuBlocks=%d fallback=%s status=%s adpf=%s\n",
                    backend, SystemClock.elapsedRealtime() - begun, progress.firstPcmBlockMs, progress.firstOutputSourceDsdFrames,
                    progress.dsdSourceFramesRead, progress.producedDsdFrames, progress.bufferedMonitorFrames,
                    progress.bufferCapacityFrames, progress.recentRealtimeX, progress.productionRealtimeX,
                    progress.startupConservativeX, progress.gpuDispatchBlocks, progress.streamGpuFallback, first.message,
                    progress.adpf == null ? "null" : AndroidDspHints.json(progress.adpf)));
            test.sendStatus(0, update);
            require(first.error.isEmpty() && SystemClock.elapsedRealtime() < startupDeadline,
                    "raw startup could not reach USB: " + first.error);
            SystemClock.sleep(500);
            first = state(test, service);
        }
        PlaybackService.ProcessingFacts facts = first.processingFacts;
        JSONObject wire = rawTransportEvidence(facts);
        require(facts.sourceBits == 1 && facts.sourceRate == 2822400 && facts.usbNativeDsdRate == 45158400
                && wire.getInt("alt") == 4 && wire.getInt("clockRate") == 1411200
                && "DSD_U32_BE".equals(wire.getString("format")) && wire.getInt("feedbackEndpoint") == 0x82
                && wire.getInt("errors") == 0 && facts.audioTrackRate == 0, wire.toString());
        require(facts.firstOutputSourceDsdFrames > 0 && facts.firstOutputSourceDsdFrames < identity.frames,
                "USB stream began producing before reading the complete source");
        long firstMs = SystemClock.elapsedRealtime() - begun;
        long limit = begun + Math.max(45000, seconds * 4000L);
        PlaybackService.State stopped = first;
        long before = SystemClock.elapsedRealtime();
        long words = facts.usbCompletedFrames;
        boolean notification = "1".equals(args.getString("usb_native_dsd1024_notify"));
        boolean strict = !"0".equals(args.getString("usb_native_dsd1024_strict", "1"));
        PlaybackService.ProcessingFacts lastObserved = facts;
        boolean verifiedNotification = false;
        boolean forceLiveSwitch = "1".equals(args.getString("usb_native_dsd1024_force_live_switch"));
        require(!forceLiveSwitch || "adreno".equals(backend), "forced live handoff needs actual initial GPU output");
        boolean sentCpuRequest = false;
        while (SystemClock.elapsedRealtime() < limit) {
            if (!stopped.error.isEmpty())
                throw new AssertionError(stopped.error + " lastWords=" + lastObserved.usbCompletedFrames
                        + " sessions=" + lastObserved.usbSessionStarts + " usbUnderruns=" + lastObserved.usbUnderruns
                        + " bufferUnderruns=" + lastObserved.monitorUnderruns + " lastTransport=" + lastObserved.usbStats);
            if (stopped.lastStreamFacts != null && !stopped.playing && !stopped.preparing) break;
            SystemClock.sleep(500);
            stopped = state(test, service);
            long now = SystemClock.elapsedRealtime();
            PlaybackService.ProcessingFacts progress = stopped.lastStreamFacts != null
                    ? stopped.lastStreamFacts : stopped.processingFacts;
            if (progress.usbStats != null && !progress.usbStats.isEmpty()) lastObserved = progress;
            Bundle update = new Bundle();
            update.putString("stream", "\nZISAN_RAW_WINDOW backend=" + backend + " windowMs=" + (now - before)
                    + " words=" + (progress.usbCompletedFrames - words) + " total=" + progress.usbCompletedFrames
                    + " usbClock=" + progress.usbRate + " generatedBits=" + progress.producedDsdFrames
                    + " usbUnderruns=" + progress.usbUnderruns + " ringUnderruns=" + progress.monitorUnderruns
                    + " sessions=" + progress.usbSessionStarts + " buffered=" + progress.bufferedMonitorFrames
                    + " gpuBlocks=" + progress.gpuDispatchBlocks + " cpuBlocks=" + progress.dsdCpuInterpolationBlocks
                    + " liveCpuSwitches=" + progress.dsdLiveCpuSwitches + " reason=" + progress.streamGpuFallback
                    + " " + rawTransportEvidence(progress) + "\n");
            test.sendStatus(0, update);
            words = progress.usbCompletedFrames;
            before = now;
            if (forceLiveSwitch && !sentCpuRequest && words >= 3L * 1411200
                    && progress.usbSessionActive && progress.usedGpu && progress.gpuDispatchBlocks > 0) {
                var stream = PlaybackService.class.getDeclaredField("stream");
                var request = GrowingPcm.class.getDeclaredField("rawDsdCpuPreferred");
                stream.setAccessible(true);
                request.setAccessible(true);
                test.runOnMainSync(() -> {
                    try {
                        Object active = stream.get(service);
                        require(active instanceof GrowingPcm, "there is no live playback stream to switch");
                        request.setBoolean(active, true);
                    } catch (ReflectiveOperationException inaccessible) {
                        throw new AssertionError("cannot request CPU handoff after real GPU audio began", inaccessible);
                    }
                });
                sentCpuRequest = true;
            }
            if (notification && !verifiedNotification && words > 4L * 1411200) {
                AudioManager manager = target.getSystemService(AudioManager.class);
                android.media.AudioAttributes attributes = new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
                android.media.AudioFocusRequest duck = new android.media.AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attributes)
                        .setOnAudioFocusChangeListener(ignored -> {}).build();
                require(manager.requestAudioFocus(duck) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
                        "raw notification focus granted");
                try {
                    // Leave the periodic 500ms sampling at its normal cadence.
                    SystemClock.sleep(500);
                    stopped = state(test, service);
                    PlaybackService.ProcessingFacts during = stopped.processingFacts;
                    long delta = during.usbCompletedFrames - words;
                    require(stopped.playing && delta >= 1411200 / 4 && during.usbSessionStarts == progress.usbSessionStarts,
                            "duckable notification continued the same native DSD session");
                    Bundle focus = new Bundle();
                    focus.putString("stream", "\nZISAN_RAW_DUCK windowMs="
                            + (SystemClock.elapsedRealtime() - before) + " words=" + delta + " sessions="
                            + during.usbSessionStarts + "\n");
                    test.sendStatus(0, focus);
                    words = during.usbCompletedFrames;
                    before = SystemClock.elapsedRealtime();
                    verifiedNotification = true;
                } finally {
                    manager.abandonAudioFocusRequest(duck);
                }
            }
        }
        require(stopped.lastStreamFacts != null && !stopped.playing && !stopped.preparing,
                "raw stream did not finish: " + stopped.message + " " + stopped.error);
        PlaybackService.ProcessingFacts tail = stopped.lastStreamFacts;
        long expectedBits = Math.multiplyExact(identity.frames, 16);
        require(tail.producedDsdFrames == expectedBits && tail.usbCompletedFrames == (expectedBits + 31) / 32,
                "all generated DSD bits delivered using complete 32-bit USB words");
        JSONObject finalTransport = rawTransportEvidence(tail);
        DspHintSession.Facts adpf = tail.adpf;
        require(adpf != null && !adpf.active(), "ADPF final session must be inactive");
        if (disableAdpf) require(adpf.state().equals("disabled") && adpf.opens() == 0 && adpf.reports() == 0,
                "ADPF-disabled run kept the legacy scheduling path");
        if (requireAdpf) require(adpf.supported() && adpf.closed() && adpf.reports() > 0
                        && adpf.targetNs() > 0 && adpf.actualNs() > 0 && adpf.firstTid() > 0,
                "the platform did not complete real ADPF reporting: " + finalTransport.optJSONObject("adpf"));
        long prerollPackets = prerollMs * 8L;
        long prerollFrames = finalTransport.getLong("prerollSubmittedFrames");
        long carrierRate = identity.dsdRate / 2L;
        long expectedPrerollFrames = carrierRate * prerollMs / 1000;
        require(finalTransport.getLong("prerollSubmittedPackets") == prerollPackets
                && finalTransport.getLong("prerollCompletedPackets") == prerollPackets
                && finalTransport.getLong("prerollCompletedFrames") == prerollFrames
                && finalTransport.getLong("submittedFrames") == tail.usbCompletedFrames,
                "DSD preroll must complete and must not enter the real-media counters");
        if (prerollMs != 0) require(Math.abs(prerollFrames - expectedPrerollFrames) < expectedPrerollFrames * 3 / 100
                && finalTransport.getInt("firstOutInputFrames") == 0
                && finalTransport.getInt("altToFirstMediaOutReapUs") > finalTransport.getInt("altToFirstOutReapUs"),
                "expected valid DSD silence followed by actual media");
        else require(prerollFrames == 0 && finalTransport.getInt("firstOutInputFrames") > 0,
                "negative-control media must start with no transport preroll");
        require(finalTransport.getInt("outputInitialPacketsPerUrb") == 16
                && finalTransport.getLong("firstWriteInputFrames") == Math.min((expectedBits + 31) / 32, carrierRate * 120 / 1000),
                "ZiSan raw DSD1024 should prefetch 120 ms and open with 16-microframe requests");
        if (finalTransport.getLong("firstOutputEnomemFromAltUs") < 0)
            require(finalTransport.getInt("outputQueueBudgetUs") == 104000
                    && finalTransport.getInt("peakOutputPacketsSubmittedNotReaped") == 832,
                    "the 104 ms USB queue must be submitted, beyond merely allocating requests");
        long drains = finalTransport.getLong("outputQueueDrainsWhileFeeding");
        boolean continuityVerified = tail.usbSessionStarts == 1 && tail.usbUnderruns == 0
                && tail.monitorUnderruns == 0 && finalTransport.getLong("errors") == 0 && drains == 0;
        if (strict)
            require(continuityVerified,
                    "raw playback continuity: outputQueueDrainsWhileFeeding=" + drains + " sessions=" + tail.usbSessionStarts + " usbUnderruns=" + tail.usbUnderruns
                            + " bufferUnderruns=" + tail.monitorUnderruns + " completedWords=" + tail.usbCompletedFrames
                            + " finalTransport=" + finalTransport);
        boolean fallback = "adreno".equals(backend) && !tail.usedGpu && !tail.streamGpuFallback.isEmpty();
        boolean requireGpu = "1".equals(args.getString("usb_native_dsd1024_require_gpu"));
        require(("adreno".equals(backend) == tail.usedGpu || fallback && !requireGpu)
                && (!fallback || tail.gpuDispatchBlocks == 0), "requested backend, actual dispatch, or fallback did not agree: "
                + tail.streamGpuFallback + " gpuBlocks=" + tail.gpuDispatchBlocks);
        if (forceLiveSwitch)
            require(sentCpuRequest && tail.dsdLiveCpuSwitches == 1, "forced live handoff was never exercised");
        if (tail.dsdLiveCpuSwitches > 0)
            require(tail.usedGpu && tail.dsdLiveCpuSwitches == 1 && tail.dsdCpuInterpolationBlocks > 0,
                    "live switch lacks actual GPU and CPU FIR blocks");
        return "ZISAN_SERVICE_DSD64_TO_RAW_DSD1024 source=2822400 output=45158400 backend=" + backend
                + " actualBackend=" + (tail.dsdLiveCpuSwitches > 0 ? "adreno_then_cpu" : tail.usedGpu ? "adreno" : "cpu") + " fallback=" + tail.streamGpuFallback
                + " prerollMs=" + prerollMs + " prerollFrames=" + prerollFrames
                + " firstUsbMs=" + firstMs + " elapsedMs=" + (SystemClock.elapsedRealtime() - begun)
                + " line=" + line + " inputPcmSha256=" + inputSha + " sourceSha256=" + hash + " sourceFrames=" + identity.frames + " producedBitsPerChannel=" + tail.producedDsdFrames
                + " completedWords=" + tail.usbCompletedFrames + " gpuBlocks=" + tail.gpuDispatchBlocks
                + " bufferUnderruns=" + tail.monitorUnderruns + " usbUnderruns=" + tail.usbUnderruns
                + " sessions=" + tail.usbSessionStarts + " overlapBlocks=" + tail.pcmDsdOverlappedBlocks
                 + " cpuInterpolationBlocks=" + tail.dsdCpuInterpolationBlocks + " liveCpuSwitches=" + tail.dsdLiveCpuSwitches
                + " forcedSwitchRequested=" + sentCpuRequest
                + " notificationContinuity=" + verifiedNotification
                + " originalPeak=" + peak + " remodulatedPeak=" + peakAfter
                + " continuityVerified=" + continuityVerified + " outputQueueDrainsWhileFeeding=" + drains
                + " firstTransport=" + wire + " finalTransport=" + finalTransport;
    }

    private static JSONObject rawTransportEvidence(PlaybackService.ProcessingFacts facts) throws Exception {
        JSONObject detail = new JSONObject(facts.usbStats == null || facts.usbStats.isEmpty() ? "{}" : facts.usbStats);
        if (facts.adpf != null) detail.put("adpf", AndroidDspHints.json(facts.adpf));
        return detail;
    }

    private static File fixedLineSource(File directory, int rate, int seconds, boolean line, String name)
            throws Exception {
        return fixedLineSource(directory, rate, seconds, line, name, false);
    }

    private static File fixedLineSource(File directory, int rate, int seconds, boolean line, String name,
                                        boolean silence) throws Exception {
        if (!line) return ZiSanUsbChecks.writeQuietWav(new File(directory, name + ".wav"), rate, seconds);
        File wav = new File(directory, name + (silence ? "-silence-" : "-line997-1499-") + seconds + ".wav");
        int count = Math.multiplyExact(rate, seconds);
        try (var out = new BufferedOutputStream(Files.newOutputStream(wav.toPath()))) {
            ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(0x46464952).putInt(36 + count * 4).putInt(0x45564157).putInt(0x20746d66)
                    .putInt(16).putShort((short) 1).putShort((short) 2).putInt(rate).putInt(rate * 4)
                    .putShort((short) 4).putShort((short) 16).putInt(0x61746164).putInt(count * 4);
            out.write(header.array());
            ByteBuffer block = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int base = 0; base < count;) {
                block.clear();
                int end = Math.min(count, base + 4096);
                for (int frame = base; frame < end; frame++) {
                    double fade = silence ? 0 : Math.min(1.0, Math.min(frame, count - frame - 1) / (double) rate);
                    outToneSample(block, frame, rate, fade, 997, 519, .1);
                    outToneSample(block, frame, rate, fade, 1499, 389, .8);
                }
                out.write(block.array(), 0, block.position());
                base = end;
            }
        }
        return wav;
    }

    private static void outToneSample(ByteBuffer output, int frame, int rate, double fade, int hz, int peak, double phase) {
        output.putShort((short) Math.round(fade * peak * Math.sin(2 * Math.PI * hz * frame / rate + phase)));
    }

    private static String testSha256(File path) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        byte[] block = new byte[65536];
        try (InputStream input = Files.newInputStream(path.toPath())) {
            for (int read; (read = input.read(block)) >= 0; )
                digest.update(block, 0, read);
        }
        StringBuilder text = new StringBuilder(64);
        for (byte value : digest.digest()) text.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return text.toString();
    }

    private static final class QuietPeak {
        double peak, startPeak, middlePeak, endPeak;
        long frame;
        int channel;

        @Override public String toString() {
            return peak + "@frame=" + frame + "/channel=" + channel + "/first100ms=" + startPeak
                    + "/interior=" + middlePeak + "/last100ms=" + endPeak;
        }
    }

    private static QuietPeak verifyQuietPcm(File file, int rate, int bits, double limit, boolean edges) throws Exception {
        return verifyQuietPcm(file, rate, bits, limit, edges, 10);
    }

    static QuietPeak verifyQuietPcm(File file, int rate, int bits, double limit, boolean edges,
                                               int seconds) throws Exception {
        return verifyQuietPcm(file, rate, bits, limit, edges, seconds, false);
    }

    private static QuietPeak verifyQuietPcm(File file, int rate, int bits, double limit, boolean edges,
                                          int seconds, boolean expectSilence) throws Exception {
        try (java.io.RandomAccessFile raw = new java.io.RandomAccessFile(file, "r")) {
            PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.read(raw);
            require(wave.rate == rate && wave.bits == bits && wave.channels == 2
                    && wave.frames >= (long)seconds * rate && wave.frames < (seconds + 1L) * rate, "固定试音 PCM 格式");
            raw.seek(wave.offset);
            QuietPeak peak = new QuietPeak();
            int width = bits / 8;
            ByteBuffer block = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN);
            for (long position = 0; position < wave.frames * 2;) {
                int count = (int) Math.min(block.capacity() / width, wave.frames * 2 - position);
                raw.readFully(block.array(), 0, count * width);
                block.clear();
                for (int i = 0; i < count; i++, position++) {
                    int value = width == 2 ? block.getShort() : block.getInt();
                    if (edges && (position < 2 || position >= wave.frames * 2 - 2))
                        require(value == 0, "原创试音零起音和零收尾");
                    double level = Math.abs(Math.scalb((double) value, 1 - bits));
                    long frame = position / wave.channels;
                    if (level > peak.peak) {
                        peak.peak = level;
                        peak.frame = frame;
                        peak.channel = (int) (position % wave.channels) + 1;
                    }
                    if (frame < rate / 10) peak.startPeak = Math.max(peak.startPeak, level);
                    else if (frame >= wave.frames - rate / 10) peak.endPeak = Math.max(peak.endPeak, level);
                    else peak.middlePeak = Math.max(peak.middlePeak, level);
                }
            }
            require((expectSilence ? peak.peak == 0 : peak.middlePeak > 0.0001) && peak.peak <= limit, "固定试音幅度经实际样本检验：" + peak
                    + " limit=" + limit);
            return peak;
        }
    }

    private static String verifiedFormat(Instrumentation test, PlaybackService service, File cache) throws Exception {
        File source = wav(new File(cache, "verified-format.wav"), 44100, 16, 2, 5);
        Case sample = new Case(source, "verified-format", "audio/wav", 44100, 16, 1, 0);
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(sample.track()), 0, "", 1, new JSONObject()));
        await(test, service, s -> s.playing && s.processingFacts.usbCompletedFrames > 0, true, 10000);
        test.runOnMainSync(service::stop);
        test.runOnMainSync(() -> require(service.diagnosticCompletedFormat() == null, "手工中断不能登记规格"));
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(sample.track()), 0, "", 1, new JSONObject()));
        await(test, service, s -> s.playing && s.processingFacts.usbCompletedFrames > 0, true, 10000);
        await(test, service, s -> !s.playing && !s.preparing && !s.paused, true, 12000);
        AtomicReference<VerifiedOutputFormats.Format> recorded = new AtomicReference<>();
        test.runOnMainSync(() -> recorded.set(service.diagnosticCompletedFormat()));
        VerifiedOutputFormats.Format format = recorded.get();
        require(format != null && format.route == VerifiedOutputFormats.Route.USB_NATIVE && format.rate == 44100
                && format.bits >= 16 && !format.dsd && format.channels == 2, "完整 USB 回读与自然结束才应接受");
        return "USB_VERIFIED_FORMAT_PASS / " + format.label() + " / 未写用户档案";
    }

    private static String play(Instrumentation test, PlaybackService service, Case source) throws Exception {
        JSONObject options = new JSONObject();
        long start = SystemClock.elapsedRealtime();
        String preset = source.multiplier == 1 ? "" : PRESET;
        test.runOnMainSync(() -> service.setQueue(Collections.singletonList(source.track()), 0, preset, source.multiplier, options));
        PlaybackService.State first = await(test, service, s -> s.track != null && s.track.id.equals(source.label)
                && s.processingFacts.usbCompletedFrames > 0, true, 25000);
        long firstMs = SystemClock.elapsedRealtime() - start;
        PlaybackService.State played = await(test, service, s -> s.track != null && s.track.id.equals(source.label)
                && s.processingFacts.usbCompletedFrames >= s.processingFacts.usbRate / 3
                && s.processingFacts.engineVerified, true, 12000);
        PlaybackService.ProcessingFacts f = played.processingFacts;
        JSONObject stats = new JSONObject(f.usbStats);
        require(f.usbExclusive && f.usbSessionActive && f.audioTrackRate == 0 && played.presentedFrames == 0
                        && stats.getInt("clockRate") == f.usbRate && stats.getLong("completedPackets") > 0
                        && stats.getLong("errors") == 0 && played.targetRate == source.rate * source.multiplier,
                source.label + " actual clock, PCM writes, no AudioTrack: " + stats);
        if (source.dsdRate > 0) require(f.sourceBits == 1 && f.sourceRate == source.dsdRate && f.engineBits != 1,
                source.label + " distinct DSD source and PCM USB payload");
        if (source.sourceBits > 0) require(f.sourceBits == source.sourceBits || source.dsdRate > 0, "source precision facts");
        return "USB_CASE " + source.label + " source=" + f.sourceFormat + "/" + f.sourceRate + "/" + f.sourceBits
                + " engine=" + f.targetRate + "/" + f.engineBits + " usb=" + f.usbRate + "/" + f.usbBits
                + " written=" + played.writtenFrames + " completed=" + f.usbCompletedFrames + " clock=" + stats.getInt("clockRate")
                + " feedback=" + stats.optLong("feedbackPackets") + " errors=" + stats.getLong("errors")
                + " firstCompletionMs=" + firstMs + " pumpFirstMs=" + first.processingFacts.usbFirstWriteMs
                + " producerRealtimeX=" + (f.productionRealtimeX > 0 ? Double.toString(f.productionRealtimeX) : "unmeasured")
                + " sourceAndRenderElapsedMs=" + f.sourceRenderElapsedMs
                + " sourceAndRenderRealtimeX=" + (f.sourceRenderElapsedMs > 0
                        ? Double.toString(played.renderedMs / (double) f.sourceRenderElapsedMs) : "in_progress")
                + " underruns=" + f.usbUnderruns + " fallbackToAudioTrack=false";
    }

    private static Case asset(Instrumentation test, File directory, String name, String label, String mime, int rate, int bits)
            throws Exception {
        File file = new File(directory, name);
        try (InputStream input = test.getContext().getAssets().open(name)) {
            Files.copy(input, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return new Case(file, label, mime, rate, bits, 1, 0);
    }

    private static PlaybackService.State state(Instrumentation test, PlaybackService service) {
        AtomicReference<PlaybackService.State> result = new AtomicReference<>();
        test.runOnMainSync(() -> result.set(service.state()));
        return result.get();
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService service, Predicate<PlaybackService.State> ready,
                                               boolean failOnError, long timeout) {
        long end = SystemClock.elapsedRealtime() + timeout;
        PlaybackService.State last;
        do {
            last = state(test, service);
            if (ready.test(last)) return last;
            if (failOnError && !last.error.isEmpty()) throw new AssertionError(last.error);
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError("USB state timed out: " + last.message + " " + last.error);
    }

    private static File wav(File path, int rate, int bits, int channels, int seconds) throws Exception {
        return wav(path, rate, bits, channels, seconds, false);
    }

    private static File wav(File path, int rate, int bits, int channels, int seconds, boolean quietFade) throws Exception {
        int stride = channels * bits / 8;
        ByteBuffer pcm = ByteBuffer.allocate(rate * stride).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < rate; i++) for (int channel = 0; channel < channels; channel++) {
            double amplitude = Math.scalb(1.0, bits - (quietFade ? 13 : 9));
            if (quietFade) amplitude *= Math.min(1.0, Math.min(i, rate - 1 - i) * 5.0 / rate);
            int value = (int) (Math.sin(2 * Math.PI * (423 + 100 * channel) * i / rate) * amplitude);
            for (int b = 0; b < bits / 8; b++) pcm.put((byte) (value >> (8 * b)));
        }
        ByteBuffer head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        int bytes = seconds * pcm.capacity();
        head.put(new byte[]{'R','I','F','F'}).putInt(36 + bytes)
                .put(new byte[]{'W','A','V','E','f','m','t',' '}).putInt(16).putShort((short) 1)
                .putShort((short) channels).putInt(rate).putInt(rate * stride).putShort((short) stride).putShort((short) bits)
                .put(new byte[]{'d','a','t','a'}).putInt(bytes);
        try (BufferedOutputStream output = new BufferedOutputStream(Files.newOutputStream(path.toPath()))) {
            output.write(head.array());
            for (int second = 0; second < seconds; second++) output.write(pcm.array());
        }
        return path;
    }

    private static File dff(File path) throws Exception {
        int rate = 3072000;
        ByteArrayOutputStream props = new ByteArrayOutputStream();
        try (DataOutputStream property = new DataOutputStream(props)) {
            property.writeBytes("SND ");
            chunk(property, "FS  ", ByteBuffer.allocate(4).putInt(rate).array());
            chunk(property, "CHNL", new byte[]{0,2,'S','L','F','T','S','R','G','T'});
            chunk(property, "CMPR", new byte[]{'D','S','D',' ',0,0});
        }
        int length = rate * 3 * 2 / 8;
        try (DataOutputStream output = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path.toPath())))) {
            output.writeBytes("FRM8");
            output.writeLong(4 + 12L + props.size() + 12L + length);
            output.writeBytes("DSD ");
            chunk(output, "PROP", props.toByteArray());
            output.writeBytes("DSD ");
            output.writeLong(length);
            byte[] block = new byte[8192];
            for (int i = 0; i < block.length; i++) block[i] = (byte) ((i / 2 & 1) == 0 ? 0x69 : 0x96);
            for (int offset = 0; offset < length; offset += block.length) output.write(block, 0, Math.min(block.length, length - offset));
        }
        return path;
    }

    private static void chunk(DataOutputStream output, String name, byte[] body) throws Exception {
        output.writeBytes(name);
        output.writeLong(body.length);
        output.write(body);
        if ((body.length & 1) != 0) output.writeByte(0);
    }

    private static final class Case {
        final File source;
        final String label, mime;
        final int rate, sourceBits, multiplier, dsdRate;
        Case(File source, String label, String mime, int rate, int sourceBits, int multiplier, int dsdRate) {
            this.source = source;
            this.label = label;
            this.mime = mime;
            this.rate = rate;
            this.sourceBits = sourceBits;
            this.multiplier = multiplier;
            this.dsdRate = dsdRate;
        }
        MusicLibrary.Track track() {
            return new MusicLibrary.Track(label, Uri.fromFile(source), label, "", "", 0, rate, sourceBits, mime, null);
        }
    }

    private static void require(boolean condition, String reason) { if (!condition) throw new AssertionError(reason); }
}

