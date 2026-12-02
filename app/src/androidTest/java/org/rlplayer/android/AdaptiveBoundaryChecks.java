package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.DataOutputStream;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class AdaptiveBoundaryChecks {
    static String run(Instrumentation test) throws Exception {
        scoring();
        Context context = test.getTargetContext();
        require(ListeningMode.current(context) != ListeningMode.REMOTE, "从本机聆听模式运行曲间淡化验收");
        android.content.SharedPreferences settings = QueueTransitionPolicy.preferences(context);
        boolean hadSetting = settings.contains(QueueTransitionPolicy.ADAPTIVE), before = QueueTransitionPolicy.adaptive(context);
        File first = File.createTempFile("adaptive-left-", ".wav", context.getCacheDir());
        File second = File.createTempFile("adaptive-right-", ".wav", context.getCacheDir());
        File silent = File.createTempFile("adaptive-silent-", ".wav", context.getCacheDir());
        File flac = File.createTempFile("adaptive-edge-", ".flac", context.getCacheDir());
        File regular = File.createTempFile("adaptive-beat-", ".wav", context.getCacheDir());
        File regularNext = File.createTempFile("adaptive-beat-next-", ".wav", context.getCacheDir());
        File irregular = File.createTempFile("adaptive-unsteady-", ".wav", context.getCacheDir());
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> reference = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                reference.set(((PlaybackService.LocalBinder) binder).service());
                ready.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { reference.set(null); }
        };
        boolean bound = false, isolated = false;
        MainActivity activity = null;
        try {
            fixture(first, 16, false); fixture(second, 24, false); fixture(silent, 24, true);
            MusicLibrary.Track a = track(first, "a", "一张唱片", 16), b = track(second, "b", "另一张唱片", 24);
            MusicLibrary.Track quiet = track(silent, "quiet", "另一张唱片", 24);
            LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
            rhythmFixture(regular, true);
            java.nio.file.Files.copy(regular.toPath(), regularNext.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            rhythmFixture(irregular, false);
            MusicLibrary.Track beatA = track(regular, "beat-a", "节拍唱片一", 16, 4500);
            MusicLibrary.Track beatB = track(regularNext, "beat-b", "节拍唱片二", 16, 4500);
            MusicLibrary.Track unsteady = track(irregular, "unsteady", "变量唱片", 16, 4500);
            AdaptiveBoundary beat = AdaptiveBoundary.inspect(context, audio, beatA, beatB);
            AdaptiveBoundary fallback = AdaptiveBoundary.inspect(context, audio, unsteady, unsteady);
            require(beat != null && beat.outPulse != null && beat.inPulse != null
                            && beat.outPulse.periodMs() == 500 && beat.inPulse.periodMs() == 500
                            && beat.outMs > 64 && beat.inMs > 64 && fallback != null
                            && fallback.outPulse == null && fallback.inPulse == null
                            && fallback.outMs == 14 && fallback.inMs == 14,
                    "真实同底音 WAV 的周期冲击应选拍长，等量非周期冲击应回落原电平");
            AdaptiveBoundary measured = AdaptiveBoundary.inspect(context, audio, a, b);
            AdaptiveBoundary edgeSilence = AdaptiveBoundary.inspect(context, audio, a, quiet);
            require(measured != null && measured.outMs > 0 && measured.inMs > 0 && edgeSilence != null
                    && edgeSilence.inMs == 0, "实际16/24位数字边缘选择有声淡化与静音保留");
            try (java.io.InputStream input = test.getContext().getAssets().open("cold-seek-24.flac")) {
                java.nio.file.Files.copy(input, flac.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            MusicLibrary.Track lossless = new MusicLibrary.Track("adaptive-flac", Uri.fromFile(flac), "FLAC 边缘",
                    "RLPlayer QA", "无损过渡夹具", 5000, 44100, 24, "audio/flac", null);
            AdaptiveBoundary flacEdge = AdaptiveBoundary.inspect(context, audio, lossless, b);
            require(flacEdge != null && flacEdge.inMs > 0, "真实24位 FLAC 曲尾能独立读取，不需要完整解码");
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && ready.await(6, TimeUnit.SECONDS), "连接真实播放服务");
            PlaybackService player = reference.get();
            isolation.begin(test, player); isolated = true;
            activity = (MainActivity) test.startActivitySync(new android.content.Intent(context, MainActivity.class)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            chooseAdaptive(test, activity, true);
            test.runOnMainSync(() -> {
                player.setShuffle(false); player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setQueue(Arrays.asList(a, b), 0, "", 1, new JSONObject());
            });
            PlaybackService.State transitioned = await(test, player, s -> s.index == 1 && s.playing
                    && s.presentedFrames > 500, "跨专辑顺序自动衔接");
            require(transitioned.adaptiveTransition.contains("淡出 " + measured.outMs)
                    && transitioned.adaptiveTransition.contains("淡入 " + measured.inMs)
                    && fadeActuallyWritten(test, player), "正常 AudioTrack 产出有包络的淡入块");
            test.runOnMainSync(() -> player.setQueue(Arrays.asList(beatA, beatB), 0, "", 1, new JSONObject()));
            PlaybackService.State rhythmic = await(test, player, s -> s.index == 1 && s.playing
                    && s.presentedFrames > 500, "两份同节拍的跨专辑自然衔接");
            require(rhythmic.adaptiveTransition.contains("按节拍")
                            && rhythmic.adaptiveTransition.contains("淡出 83 ms")
                            && rhythmic.adaptiveTransition.contains("淡入 83 ms")
                            && fadeActuallyWritten(test, player),
                    "实际共享 AudioTrack 首批数据使用已测得的节拍包络");
            bypass(test, player, a, b, new JSONObject(), true, "手动下一首");
            test.runOnMainSync(() -> player.setQueue(Arrays.asList(a, b), 0, "", 1, new JSONObject()));
            await(test, player, s -> s.index == 0 && s.playing && s.presentedFrames > 500, "seek前共享音轨已推进");
            test.runOnMainSync(() -> player.seekTo(1100));
            PlaybackService.State afterSeek = await(test, player, s -> s.index == 1 && s.playing && s.presentedFrames > 500,
                    "手动定位后仍自然进入正确下一首");
            require(afterSeek.adaptiveTransition.isEmpty() && !fadeActuallyWritten(test, player), "手动seek撤销已分析的淡化");
            bypass(test, player, a, track(second, "same", a.album, 24), new JSONObject(), false, "同专辑原边界");
            bypass(test, player, a, b, new JSONObject().put("playbackMode", "bit_perfect"), false, "位完美原边界");
            chooseAdaptive(test, activity, false);
            bypass(test, player, a, b, new JSONObject(), false, "通过公开设置关闭后保留原边界");
            return "ADAPTIVE_BOUNDARY_PASS public preference on/off · 16/24bit WAV · " + measured.outMs + "/" + measured.inMs
                    + "ms · FLAC24实际边缘 · 静音保留 · 正常自然衔接 · 手跳/同专辑/位完美无淡化"
                    + " · beat=" + beat.outPulse.periodMs() + "ms / " + beat.outMs + "/" + beat.inMs
                    + "ms · aperiodic=" + fallback.outMs + "/" + fallback.inMs + "ms";
        } finally {
            try {
                if (isolated) isolation.restoreBeforeUnbind(test, reference.get());
            } finally {
                if (activity != null) {
                    MainActivity done = activity;
                    test.runOnMainSync(done::finish);
                    test.waitForIdleSync();
                }
                android.content.SharedPreferences.Editor restore = settings.edit();
                if (hadSetting) restore.putBoolean(QueueTransitionPolicy.ADAPTIVE, before);
                else restore.remove(QueueTransitionPolicy.ADAPTIVE);
                require(restore.commit(), "还原曲间淡化原用户设置");
                if (bound) context.unbindService(connection);
                if (isolated) isolation.saveAndVerify();
                first.delete(); second.delete(); silent.delete(); flac.delete(); regular.delete(); regularNext.delete(); irregular.delete();
            }
        }
    }

    private static void chooseAdaptive(Instrumentation test, MainActivity activity, boolean enabled) throws Exception {
        StudioListenChecks.press(test, activity, UiStrings.t("音乐台"));
        StudioListenChecks.press(test, activity, UiStrings.t("设置"));
        ExperienceUiChecks.selectSheetOption(test, "曲间衔接");
        ExperienceUiChecks.selectSheetOption(test, "自适应曲间淡化");
        ExperienceUiChecks.selectSheetOption(test, enabled ? "按曲首和曲尾淡化" : "保留原曲边界");
        require(QueueTransitionPolicy.adaptive(activity) == enabled, "公开菜单实际保存曲间淡化偏好");
        long deadline = SystemClock.elapsedRealtime() + 5000;
        while (!ExperienceUiChecks.has(test, "仅同一专辑") && SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(60);
        require(ExperienceUiChecks.has(test, "仅同一专辑"), "选择后显示真实曲间衔接菜单");
        ExperienceUiChecks.selectSheetOption(test, "关闭");
        StudioListenChecks.press(test, activity, UiStrings.t("聆听"));
        test.waitForIdleSync();
        require(!activity.isFinishing() && !activity.isDestroyed(), "仅关闭曲间衔接菜单，保留本机聆听页面");
    }

    private static void bypass(Instrumentation test, PlaybackService player, MusicLibrary.Track a, MusicLibrary.Track b,
                               JSONObject effects, boolean manual, String why) throws Exception {
        test.runOnMainSync(() -> player.setQueue(Arrays.asList(a, b), 0, "", 1, effects));
        await(test, player, s -> s.index == 0 && s.playing && s.presentedFrames > 500, why + " · 首曲已开声");
        if (manual) test.runOnMainSync(player::next);
        PlaybackService.State state = await(test, player, s -> s.index == 1 && s.playing && s.presentedFrames > 500, why);
        require(state.adaptiveTransition.isEmpty() && !fadeActuallyWritten(test, player), why + "需要保留原始边界");
    }

    private static boolean fadeActuallyWritten(Instrumentation test, PlaybackService player) throws Exception {
        java.lang.reflect.Field field = PlaybackService.class.getDeclaredField("pcm");
        field.setAccessible(true);
        AtomicReference<Boolean> result = new AtomicReference<>(false);
        test.runOnMainSync(() -> {
            try {
                PcmTrackOutput pump = (PcmTrackOutput) field.get(player);
                if (pump != null) result.set(pump.fadeInWritten());
            } catch (IllegalAccessException failure) { throw new AssertionError(failure); }
        });
        return result.get();
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService player,
                                               Predicate<PlaybackService.State> condition, String label) {
        long deadline = SystemClock.elapsedRealtime() + 10000;
        while (SystemClock.elapsedRealtime() < deadline) {
            PlaybackService.State state = StudioListenChecks.read(test, player);
            require(state.error.isEmpty(), label + " " + state.error);
            if (condition.test(state)) return state;
            SystemClock.sleep(45);
        }
        throw new AssertionError(label);
    }

    private static MusicLibrary.Track track(File file, String id, String album, int bits) {
        return track(file, id, album, bits, 1800);
    }

    private static MusicLibrary.Track track(File file, String id, String album, int bits, int ms) {
        return new MusicLibrary.Track("adaptive-" + id, Uri.fromFile(file), "过渡夹具 " + id,
                "RLPlayer QA", album, ms, 44100, bits, "audio/wav", null);
    }

    static void scoring() {
        require(AdaptiveBoundary.milliseconds(0, .2) == 0 && AdaptiveBoundary.milliseconds(.01, .2) == 14
                && AdaptiveBoundary.milliseconds(.2, .18) == 36 && AdaptiveBoundary.milliseconds(.2, .01) == 64,
                "以各边实测电平选择 0/14/36/64 ms");
        byte[] pcm = {0, 0x40, 0, 0x40, 0, 0x40, 0, 0x40, 0, 0x40};
        require(AdaptiveBoundary.apply(pcm, 5, 1, 2, 0, 5, 2, 2)
                && pcm[1] == 0 && pcm[3] == 0x20 && pcm[5] == 0x40 && pcm[7] == 0x20 && pcm[9] == 0,
                "包络只衰减两侧且不改变中间样本或长度");
    }

    static void rhythmFixture(File path, boolean regular) throws Exception {
        int[] hits = regular ? new int[]{110, 610, 1110, 1610, 2110, 2610, 3110, 3610, 4110}
                : new int[]{110, 470, 1150, 1450, 2200, 2580, 3150, 3710, 4110};
        fixture(path, 16, false, 4500, hits);
    }

    private static void fixture(File path, int bits, boolean silent) throws Exception {
        fixture(path, bits, silent, 1800, new int[0]);
    }

    private static void fixture(File path, int bits, boolean silent, int durationMs, int[] hits) throws Exception {
        try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(path)))) {
            int frames = 44100 * durationMs / 1000, bytes = bits / 8, stride = 2 * bytes;
            out.writeBytes("RIFF"); out.writeInt(Integer.reverseBytes(36 + frames * stride)); out.writeBytes("WAVEfmt ");
            out.writeInt(Integer.reverseBytes(16)); out.writeShort(0x0100); out.writeShort(0x0200);
            out.writeInt(Integer.reverseBytes(44100)); out.writeInt(Integer.reverseBytes(44100 * stride));
            out.writeShort(stride << 8); out.writeShort(bits << 8);
            out.writeBytes("data"); out.writeInt(Integer.reverseBytes(frames * stride));
            int hit = 0;
            for (int index = 0; index < frames; ++index) {
                int timeMs = index * 1000 / 44100;
                while (hit < hits.length && timeMs >= hits[hit] + 40) ++hit;
                int amplitude = hit < hits.length && timeMs >= hits[hit] ? 680 : 190;
                for (int channel = 0; channel < 2; ++channel) {
                    int value = silent ? 0 : ((int) (amplitude * Math.cos(2 * Math.PI * (997 + channel * 502) * index / 44100))) << (bits - 16);
                    for (int b = 0; b < bytes; ++b) out.writeByte(value >> (b * 8));
                }
            }
        }
    }

    private static void require(boolean ok, String failure) { if (!ok) throw new AssertionError(failure); }
}
