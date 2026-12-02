package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class StudioListenChecks {
    private static final int RATE = 44100, FRAMES = 2 * RATE;
    private static final String[] PREFS = {"bank", "applied_bank", "studio_0", "studio_active"};

    private StudioListenChecks() {}

    static String run(Instrumentation test, boolean quick64) throws Exception {
        Context target = test.getTargetContext();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        SharedPreferences preferences = target.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        Map<String, ?> previous = preferences.getAll();
        SharedPreferences listening = target.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        String previousMode = listening.getString("mode", null);
        File path = File.createTempFile("studio-audition-", ".wav", target.getCacheDir());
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
        MainActivity launched = null;
        int originalOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        try {
            writeFixture(path);
            StudioBank initial = new StudioBank(1, "poly-sinc-short-lp", new JSONObject()).withDsd(false, quick64 ? 512 : 128);
            preferences.edit().putInt("bank", 0).commit();
            initial.save(preferences, 0);
            require(target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE), "连接真实播放服务");
            bound = true;
            require(connected.await(8, TimeUnit.SECONDS), "播放服务未连接");
            PlaybackService playback = service.get();
            isolation.begin(test, playback);
            diagnostic = true;
            List<MusicLibrary.Track> tracks = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                tracks.add(new MusicLibrary.Track("studio-audition-" + UUID.randomUUID(), Uri.fromFile(path),
                        "DSD 界面试听夹具 " + (i + 1), "Instrumentation", "Studio check", 2000,
                        RATE, 16, "audio/wav", null));
            }
            MusicLibrary.Track source = tracks.get(0);
            test.runOnMainSync(() -> {
                playback.setQueue(java.util.Collections.emptyList(), 0, "", 1, new JSONObject());
                playback.setRepeat(PlaybackService.REPEAT_OFF);
                playback.setShuffle(false);
                for (MusicLibrary.Track track : tracks) playback.enqueue(track);
                playback.setShuffle(true);
            });
            PlaybackService.State staged = read(test, playback);
            require(staged.track != null && staged.track.id.equals(source.id) && staged.paused && !staged.playing,
                    "已有队列首曲已就绪且没有发声");
            List<Integer> shuffleBefore = shuffleOrder(test, playback);

            launched = (MainActivity) test.startActivitySync(new Intent(target, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity activity = launched;
            originalOrientation = activity.getRequestedOrientation();
            test.runOnMainSync(() -> activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
            long orientationDeadline = SystemClock.elapsedRealtime() + 7000;
            while (activity.getResources().getConfiguration().orientation != Configuration.ORIENTATION_LANDSCAPE
                    && SystemClock.elapsedRealtime() < orientationDeadline) SystemClock.sleep(50);
            require(activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE, "真实横屏");
            await(test, playback, state -> activityIsBound(test, activity), "Activity 已接入真实播放服务");
            test.runOnMainSync(activity::openStudioListeningSettings);
            ExperienceUiChecks.selectSheetOption(test, "音乐台模式");
            press(test, activity, "DSD 升频");
            if (quick64) {
                StudioBank selected = StudioBank.load(preferences, 0);
                require(selected.dsdMode && selected.dsdMultiple == 512, "切换模式保留 A 组 DSD512");
            }
            press(test, activity, "选择升频倍率");
            ExperienceUiChecks.selectSheetOption(test, "DSD64");
            require(!ExperienceUiChecks.has(test, "播放试听") && !ExperienceUiChecks.has(test, "应用至播放"),
                    "专用试听与手动应用入口已隐藏");
            press(test, activity, "播放");
            require(StudioBank.load(preferences, 0).dsdMode && StudioBank.load(preferences, 0).dsdMultiple == 64,
                    "DSD64 来自实际 UI 操作");
            PlaybackService.State first = await(test, playback, state -> state.playing && state.track != null
                    && source.id.equals(state.track.id) && state.dsdMultiple == 64 && state.targetRate == 2822400
                    && state.monitorRate > 0 && state.writtenFrames > 0 && state.presentedFrames > 0,
                    "生成实际 2.8224 MHz DSD64 并交给 AudioTrack PCM 监听");
            PlaybackService.State advanced = await(test, playback, state -> state.playing && state.track != null
                    && source.id.equals(state.track.id) && state.targetRate == 2822400
                    && state.presentedFrames > first.presentedFrames && state.positionMs > first.positionMs
                    && state.renderComplete && state.processingEvidence.contains("真实 DSD64"),
                    "AudioTrack 真实读头继续前进");
            require(advanced.shuffle && advanced.queue.size() == tracks.size()
                    && shuffleBefore.equals(shuffleOrder(test, playback)), "已有队列的随机序列完整保留");
            return "STUDIO_LISTEN_PASS landscape " + (quick64 ? "DSD512→DSD64/播放" : "PCM → DSD/DSD64/播放")
                    + " target=" + advanced.targetRate + "Hz monitor=" + advanced.monitorRate
                    + "Hz rendered=" + advanced.renderedFrames + " written=" + advanced.writtenFrames + " head=" + first.presentedFrames
                    + "→" + advanced.presentedFrames + " shuffleOrder=unchanged";
        } finally {
            try {
                if (diagnostic && service.get() != null) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                try {
                    if (bound) target.unbindService(connection);
                    if (launched != null) {
                        MainActivity activity = launched;
                        int restore = originalOrientation;
                        test.runOnMainSync(() -> { activity.setRequestedOrientation(restore); activity.finish(); });
                    }
                    test.waitForIdleSync();
                    if (diagnostic) isolation.saveAndVerify();
                } finally {
                    try {
                        restorePrefs(preferences, previous);
                        SharedPreferences.Editor originalListening = listening.edit();
                        if (previousMode == null) originalListening.remove("mode");
                        else originalListening.putString("mode", previousMode);
                        require(originalListening.commit() && java.util.Objects.equals(previousMode, listening.getString("mode", null)),
                                "恢复用户原有聆听模式");
                    }
                    finally { Files.deleteIfExists(path.toPath()); }
                }
            }
        }
    }

    static boolean activityIsBound(Instrumentation test, MainActivity activity) {
        AtomicReference<PlaybackService.State> value = new AtomicReference<>();
        test.runOnMainSync(() -> value.set(activity.playback()));
        return value.get() != null;
    }

    static void press(Instrumentation test, MainActivity activity, String label) {
        long deadline = SystemClock.elapsedRealtime() + 8500;
        while (SystemClock.elapsedRealtime() < deadline) {
            test.waitForIdleSync();
            AtomicReference<Boolean> clicked = new AtomicReference<>(false);
            test.runOnMainSync(() -> {
                View control = find(activity.getWindow().getDecorView(), label);
                if (control == null || !control.isEnabled() || !control.isShown()) return;
                while (!control.isClickable() && control.getParent() instanceof View parent) control = parent;
                if (!control.isClickable() || !control.isEnabled()) return;
                control.requestRectangleOnScreen(new Rect(0, 0, control.getWidth(), control.getHeight()), true);
                Rect visible = new Rect();
                if (control.getGlobalVisibleRect(visible) && visible.width() > 0 && visible.height() > 0) {
                    clicked.set(control.performClick());
                }
            });
            if (clicked.get()) return;
            SystemClock.sleep(35);
        }
        throw new AssertionError("真实可访问控件不可点击：" + label);
    }

    private static View find(View view, String label) {
        if ((view.getContentDescription() != null && label.contentEquals(view.getContentDescription()))
                || (view instanceof TextView && label.contentEquals(((TextView) view).getText()))) return view;
        if (view instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) view;
            for (int i = 0; i < parent.getChildCount(); i++) {
                View found = find(parent.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    static PlaybackService.State read(Instrumentation test, PlaybackService service) {
        AtomicReference<PlaybackService.State> result = new AtomicReference<>();
        test.runOnMainSync(() -> result.set(service.state()));
        return result.get();
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService service,
                                               Predicate<PlaybackService.State> accepted, String action) {
        long deadline = SystemClock.elapsedRealtime() + 30000;
        PlaybackService.State state = read(test, service);
        while (SystemClock.elapsedRealtime() < deadline) {
            if (accepted.test(state)) return state;
            if (state.error != null && !state.error.isEmpty()) break;
            SystemClock.sleep(25);
            state = read(test, service);
        }
        throw new AssertionError(action + ": target=" + state.targetRate + " monitor=" + state.monitorRate
                + " rendered=" + state.renderedFrames + " written=" + state.writtenFrames
                + " head=" + state.presentedFrames + " message=" + state.message + " error=" + state.error);
    }

    private static List<Integer> shuffleOrder(Instrumentation test, PlaybackService service) throws Exception {
        Field field = PlaybackService.class.getDeclaredField("shuffled");
        field.setAccessible(true);
        AtomicReference<List<Integer>> out = new AtomicReference<>();
        test.runOnMainSync(() -> {
            List<Integer> order = new ArrayList<>();
            try {
                for (Object index : (List<?>) field.get(service)) order.add((Integer) index);
            } catch (IllegalAccessException error) { throw new AssertionError(error); }
            out.set(order);
        });
        return out.get();
    }

    static void restorePrefs(SharedPreferences preferences, Map<String, ?> before) {
        SharedPreferences.Editor editor = preferences.edit();
        for (String key : PREFS) {
            Object value = before.get(key);
            if (value instanceof String) editor.putString(key, (String) value);
            else if (value instanceof Integer) editor.putInt(key, (Integer) value);
            else editor.remove(key);
        }
        require(editor.commit(), "恢复原 A–D 和活动组偏好");
        Map<String, ?> after = preferences.getAll();
        for (String key : PREFS) require(Objects.equals(before.get(key), after.get(key)), "偏好恢复：" + key);
    }

    private static void writeFixture(File path) throws Exception {
        int bytes = FRAMES * 4;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(RATE).putInt(RATE * 4).putShort((short) 4)
                .putShort((short) 16).putInt(0x61746164).putInt(bytes);
        byte[] pcm = new byte[bytes];
        ByteBuffer samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int frame = 0; frame < FRAMES; frame++) {
            double fade = Math.min(1, Math.min(frame, FRAMES - 1 - frame) / 2200.0);
            samples.putShort((short) Math.round(48 * fade * Math.sin(2 * Math.PI * 331 * frame / RATE)));
            samples.putShort((short) Math.round(48 * fade * Math.sin(2 * Math.PI * 443 * frame / RATE)));
        }
        try (RandomAccessFile file = new RandomAccessFile(path, "rw")) {
            file.write(header.array());
            file.write(pcm);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
