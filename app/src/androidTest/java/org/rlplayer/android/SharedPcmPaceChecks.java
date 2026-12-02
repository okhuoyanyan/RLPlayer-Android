package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.media.AudioDeviceInfo;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class SharedPcmPaceChecks {
    static String run(Instrumentation test) throws Exception {
        return run(test, "speaker");
    }

    static String run(Instrumentation test, String mode) throws Exception {
        boolean synthetic = "synthetic".equals(mode), usb = "usb".equals(mode);
        require(synthetic || usb || "speaker".equals(mode), "验收模式仅支持 synthetic、usb 或 speaker");
        verifyDecision();
        Context context = test.getTargetContext();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        File file = File.createTempFile("shared-pace-", ".wav", context.getCacheDir());
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service()); connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { service.set(null); }
        };
        boolean bound = false, isolated = false;
        try {
            Files.write(file.toPath(), CuePlaybackChecks.fixture());
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(8, TimeUnit.SECONDS), "连接实际播放服务");
            PlaybackService player = service.get();
            PlaybackService.State before = state(test, player);
            require(!before.playing && !before.preparing, "从暂停或停止的会话开始");
            isolation.begin(test, player);
            isolated = true;
            test.runOnMainSync(() -> { player.setRepeat(PlaybackService.REPEAT_OFF); player.setShuffle(false); });
            if (synthetic) return simulate(test, player, file);
            return measure(test, player, file, 1, usb) + "\n" + measure(test, player, file, 4, usb);
        } finally {
            try {
                if (isolated && service.get() != null) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                if (bound) context.unbindService(connection);
                try {
                    if (isolated) { test.waitForIdleSync(); isolation.saveAndVerify(); }
                } finally { Files.deleteIfExists(file.toPath()); }
            }
        }
    }

    private static String measure(Instrumentation test, PlaybackService player, File file, int factor, boolean usb) throws Exception {
        MusicLibrary.Track clip = new MusicLibrary.Track("shared-pace-" + factor, Uri.fromFile(file),
                "共享输出速度试音", "", "", 6000, 44100, 16, "audio/wav", null);
        test.runOnMainSync(() -> player.setQueue(Collections.singletonList(clip), 0,
                factor == 1 ? "" : "poly-sinc-short-lp", factor, new JSONObject()));
        Field output = PlaybackService.class.getDeclaredField("pcm");
        output.setAccessible(true);
        PcmTrackOutput sink = null;
        SharedOutputClock.Snapshot evidence = null;
        long launch = SystemClock.elapsedRealtime(), firstAt = -1, firstFrame = 0, rendered = 0;
        int monitor = 0, routeType = AudioDeviceInfo.TYPE_UNKNOWN, underruns = 0;
        boolean ended = false;
        while (SystemClock.elapsedRealtime() - launch < 30000) {
            PlaybackService.State current = state(test, player);
            require(current.error.isEmpty(), current.error);
            long now = SystemClock.elapsedRealtime();
            if (current.playing && current.presentedFrames > 0) {
                if (firstAt < 0) {
                    firstAt = now;
                    firstFrame = current.presentedFrames;
                    AtomicReference<PcmTrackOutput> active = new AtomicReference<>();
                    test.runOnMainSync(() -> {
                        try { active.set((PcmTrackOutput) output.get(player)); }
                        catch (IllegalAccessException failure) { throw new AssertionError(failure); }
                    });
                    sink = active.get();
                }
                if (current.processingFacts.audioTrackRate > 0) monitor = current.processingFacts.audioTrackRate;
                require(!current.processingFacts.usbExclusive && current.targetRate == 44100 * factor,
                        "实测必须是本机共享监听");
                int observed = current.processingFacts.androidRouteType;
                if (observed != AudioDeviceInfo.TYPE_UNKNOWN) {
                    require(usb ? FloatDecodePolicy.USB.equals(FloatDecodePolicy.category(observed))
                                    : observed == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || observed == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
                            "实测 Android 路由与所选验收模式不一致，类型 " + observed);
                    routeType = observed;
                }
                if (current.renderComplete) rendered = current.renderedFrames;
                SharedOutputClock.Snapshot sample = current.sharedOutputClock;
                if (sample != null) {
                    underruns = Math.max(underruns, sample.underruns);
                    if (Double.isFinite(sample.observedRate)) evidence = sample;
                }
            } else if (firstAt >= 0 && !current.playing && !current.preparing && !current.paused) {
                ended = true;
                break;
            }
            SystemClock.sleep(20);
        }
        require(ended && firstAt >= 0 && sink != null && rendered > 0 && monitor > 0
                        && routeType != AudioDeviceInfo.TYPE_UNKNOWN,
                "必须实测当前共享路径完整的自然结束，倍率 " + factor);
        long elapsed = SystemClock.elapsedRealtime() - firstAt;
        long finalFrames = sink.presentedFrames();
        require(finalFrames == rendered && finalFrames > firstFrame,
                "真实最终 AudioTrack 呈现帧应和渲染帧相同 " + finalFrames + "/" + rendered);
        return String.format(Locale.ROOT,
                "SHARED_%s_PACE factor=%d targetHz=%d audioTrackHz=%d routeType=%d finalFrames=%d wallMs=%d elapsedRatio=%.4f headHz=%s timestampHz=%s underruns=%d",
                usb ? "USB" : "SPEAKER", factor, 44100 * factor, monitor, routeType, finalFrames, elapsed,
                1000.0 * (finalFrames - firstFrame) / Math.max(1, elapsed) / monitor,
                evidence == null ? "unavailable" : Double.toString(evidence.observedRate),
                evidence == null || !Double.isFinite(evidence.timestampRate) ? "unavailable" : Double.toString(evidence.timestampRate),
                underruns);
    }

    private static void verifyDecision() {
        SharedOutputClock clock = new SharedOutputClock(176400);
        SharedOutputClock.Snapshot result = null;
        for (long interval = 0; interval <= 4; interval++) {
            long time = interval * 1000;
            result = clock.sample(time, interval * 74970, 14120, 9, 0,
                    interval * 74970, 1000000000L + time * 1000000, false);
        }
        require(SharedClockRecovery.verified(result, 9) && !SharedClockRecovery.verified(result, 10)
                && SharedClockRecovery.baseRate(44100, 176400) == 44100
                && SharedClockRecovery.baseRate(48000, 192000) == 48000
                && SharedClockRecovery.baseRate(44100, 44100) == 0, "持续 .425×、一致时间戳与同一路由可降档");
        require(!SharedClockRecovery.verified(new SharedOutputClock.Snapshot(SharedOutputClock.Status.SLOW,
                        176400, 9, 1, 74970, 74970, 14120, 4000), 9)
                        && !SharedClockRecovery.verified(new SharedOutputClock.Snapshot(SharedOutputClock.Status.SLOW,
                        176400, 9, 0, 74970, 176400, 14120, 4000), 9)
                        && !SharedClockRecovery.verified(new SharedOutputClock.Snapshot(SharedOutputClock.Status.SLOW,
                        176400, 9, 0, 74970, Double.NaN, 14120, 4000), 9), "欠载、时钟冲突与无可靠时间戳不降档");
    }

    private static String simulate(Instrumentation test, PlaybackService player, File file) throws Exception {
        MusicLibrary.Track clip = new MusicLibrary.Track("shared-recovery", Uri.fromFile(file), "听感恢复试音",
                "", "", 6000, 44100, 16, "audio/wav", null);
        test.runOnMainSync(() -> {
            player.setDiagnosticSlowSharedClock();
            player.setQueue(Collections.singletonList(clip), 0, "poly-sinc-short-lp", 4, new JSONObject());
        });
        long until = SystemClock.elapsedRealtime() + 18000;
        long lastHighAt = -1, resumedAt = -1, accepted = 0, tail = 0;
        boolean corrected = false, ended = false;
        while (SystemClock.elapsedRealtime() < until) {
            PlaybackService.State now = state(test, player);
            require(now.error.isEmpty(), now.error);
            if (now.playing && now.presentedFrames > 0) {
                require(!now.processingFacts.usbExclusive && now.targetRate == 176400,
                        "DSP仍为 176.4 kHz，实际输出继续走 Android 共享");
                if (now.monitorRate == 176400) lastHighAt = now.positionMs;
                if (now.monitorRate == 44100) {
                    if (resumedAt < 0) resumedAt = now.positionMs;
                    tail = now.positionMs;
                    accepted = now.presentedFrames;
                    corrected |= now.sharedClockRecovery.contains("播放时钟已恢复");
                }
            } else if (corrected && !now.playing && !now.preparing && !now.paused) {
                ended = true;
                break;
            }
            SystemClock.sleep(20);
        }
        require(lastHighAt >= 400 && resumedAt >= 650 && Math.abs(resumedAt - lastHighAt) < 300
                && corrected && ended && tail > 5750 && accepted > 180000,
                "注入 .425× 后应重开基础率，接近原位置并自然结束。首次=" + lastHighAt
                        + " 恢复=" + resumedAt + " 末尾=" + tail + " 已正常=" + corrected + " 已结束=" + ended);
        return "SHARED_CLOCK_RECOVERY_PASS injected=.425x engine=176400 sharedMonitor=44100 actualSourcePosition="
                + lastHighAt + "→" + resumedAt + "→" + tail + "ms actualHead=" + accepted;
    }

    private static PlaybackService.State state(Instrumentation test, PlaybackService player) {
        AtomicReference<PlaybackService.State> value = new AtomicReference<>();
        test.runOnMainSync(() -> value.set(player.state()));
        return value.get();
    }

    private static void require(boolean condition, String reason) { if (!condition) throw new AssertionError(reason); }
}
