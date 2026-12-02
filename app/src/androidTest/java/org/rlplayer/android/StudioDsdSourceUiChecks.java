package org.rlplayer.android;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.hardware.usb.UsbDevice;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class StudioDsdSourceUiChecks {
    private static final String TITLE = "原 TF · 双声道低电平试音 DSD64";

    static String run(Instrumentation test, Bundle args) throws Exception {
        long timeout = Long.parseLong(args.getString("studio_dsd_source_timeout_seconds", "480"));
        require(timeout >= 10 && timeout <= 900, "试听的测试超时必须在 10–900 秒之间");
        Context context = test.getTargetContext();
        boolean requireUsb = "1".equals(args.getString("studio_usb"));
        UsbDevice dac = requireUsb ? DsdSource1024Checks.authorizedDcElite(context) : null;
        float testGain = (float) Math.pow(10, -42.0 / 20);
        String backend = args.getString("studio_backend", args.getString("dsd_stream_backend", "cpu"));
        require("cpu".equals(backend) || "adreno".equals(backend) || "auto".equals(backend), "未知音乐台验收后端");
        Uri source = DsdStreamingChecks.fixture(context, args);
        LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        LocalAudio.DsdSource identity = audio.sourceDsd(source);
        require(identity != null && identity.level == 64 && (identity.dsdRate == 2_822_400 || identity.dsdRate == 3_072_000)
                && identity.channels == 2 && "DSF".equalsIgnoreCase(identity.format), "TF 已授权原文件为双声道 DSD64 DSF");
        int target = Math.multiplyExact(identity.dsdRate, 16);
        String targetText = MainActivity.dsdRate(target);
        String name = source.getLastPathSegment();
        String title = name == null ? TITLE : name.substring(name.lastIndexOf('/') + 1);
        long length = 1000L * identity.frames / identity.dsdRate;
        require(length >= 9000, "原始 TF 测试片段至少 9 秒，实际 " + length + " 毫秒");
        MusicLibrary.Track track = new MusicLibrary.Track("studio-ui-tf-dsd-reference", source, title, "",
                "", length, identity.pcmRate, 1, "audio/dsf", null,
                "", 0, 0, false, identity.dsdRate, identity.level);
        List<String> dbBefore = sourceTracks(context);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        SharedPreferences preferences = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        Map<String, ?> previous = preferences.getAll();
        SharedPreferences usb = context.getSharedPreferences("rlplayer_usb_output", Context.MODE_PRIVATE);
        Map<String, ?> usbBefore = usb.getAll();
        SharedPreferences listening = context.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        String oldMode = listening.getString("mode", null);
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
        int orientation = 0;
        try {
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(8, TimeUnit.SECONDS), "连接播放服务");
            PlaybackService player = service.get();
            PlaybackService.State original = StudioListenChecks.read(test, player);
            require(!original.playing && !original.preparing, "请在暂停或停止会话时运行");
            isolation.begin(test, player);
            diagnostic = true;
            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                if (requireUsb) {
                    player.setUsbExclusive(dac);
                    player.setUsbExclusiveVolume(testGain);
                }
            });
            require(preferences.edit().putInt("bank", 0).commit(), "准备测试参数组");
            JSONObject recipe = new JSONObject().put("pcmBackend", backend);
            new StudioBank(1, "poly-sinc-short-lp", recipe).withDsd(false, 64).save(preferences, 0);
            launched = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity activity = launched;
            orientation = activity.getRequestedOrientation();
            SignalChainChecks.orient(test, activity, true);
            await(() -> StudioListenChecks.activityIsBound(test, activity), 8000, "Activity 绑定普通 PlaybackService");
            Field currentSource = MainActivity.class.getDeclaredField("pcmStudioSource");
            currentSource.setAccessible(true);
            test.runOnMainSync(() -> {
                try { currentSource.set(activity, track); }
                catch (IllegalAccessException inaccessible) { throw new AssertionError(inaccessible); }
                View studio = activity.getWindow().getDecorView().findViewWithTag("navigation-2");
                require(studio != null && studio.performClick(), "打开真实数字音乐台");
            });
            if (ListeningMode.current(activity) != ListeningMode.CUSTOM) {
                StudioListenChecks.press(test, activity, UiStrings.t("选择聆听模式"));
                ExperienceUiChecks.selectSheetOption(test, UiStrings.t("音乐台模式"));
            }
            StudioListenChecks.press(test, activity, "DSD 升频");
            await(() -> ExperienceUiChecks.contains(test, "DSD 转换使用专用滤波"), 5000, "显示专用滤波");
            StudioListenChecks.press(test, activity, "选择升频倍率");
            for (int level : new int[]{128, 256, 512, 1024})
                await(() -> ExperienceUiChecks.has(test, "DSD" + level), 5000, "倍率列表 DSD" + level);
            ExperienceUiChecks.selectSheetOption(test, "DSD1024");
            await(() -> ExperienceUiChecks.contains(test, targetText), 5000, "选中真实 DSD1024 " + targetText);
            require(!ExperienceUiChecks.has(test, "输出设备"), "DSD 音乐台不重复列出输出设备入口");
            StudioBank selected = StudioBank.load(preferences, 0);
            require(selected.dsdMode && selected.dsdMultiple == 1024, "仅由音乐台交互选择 DSD1024");
            require(backend.equals(selected.effects.optString("pcmBackend", "cpu")), "切换倍率保留已设置的后端");

            long start = SystemClock.elapsedRealtime();
            // This fixture may be registered only in the test session. The
            // ZiSanStudioUiChecks test separately goes through a real library row.
            test.runOnMainSync(() -> {
                ListeningMode.useStudio(activity);
                activity.play(java.util.Collections.singletonList(track), 0);
            });
            await(() -> {
                PlaybackService.State state = StudioListenChecks.read(test, player);
                if (!state.error.isEmpty()) throw new AssertionError(state.error);
                return (state.preparing || state.playing) && state.targetRate == target
                        && state.processingFacts.streamingDsd;
            }, 8000, "真实播放按钮触发 DSD1024 生成");
            AtomicReference<PlaybackService.State> first = new AtomicReference<>();
            AtomicReference<GrowingPcm> producer = new AtomicReference<>();
            Field streamField = PlaybackService.class.getDeclaredField("stream");
            streamField.setAccessible(true);
            DsdStreamingChecks.FirstMusic firstMusic = new DsdStreamingChecks.FirstMusic();
            long firstMs = -1, onsetMs = -1, musicMs = -1;
            long deadline = start + timeout * 1000;
            while (SystemClock.elapsedRealtime() < deadline) {
                PlaybackService.State state = StudioListenChecks.read(test, player);
                if (!state.error.isEmpty()) throw new AssertionError(state.error);
                boolean delivered = requireUsb ? state.processingFacts.usbSessionActive
                        && state.processingFacts.usbCompletedFrames > 0
                        : state.writtenFrames > 0 && state.presentedFrames > 0;
                long observed = SystemClock.elapsedRealtime() - start;
                if (producer.get() == null && state.processingFacts.streamingDsd) test.runOnMainSync(() -> {
                    try { producer.set((GrowingPcm) streamField.get(player)); }
                    catch (IllegalAccessException inaccessible) { throw new AssertionError(inaccessible); }
                });
                GrowingPcm stream = producer.get();
                if (stream != null && firstMusic.needsProbe(state.renderedFrames))
                    firstMusic.probe(stream, observed);
                if (state.playing && delivered) {
                    if (first.get() == null) {
                        first.set(state);
                        firstMs = observed;
                    }
                    long head = requireUsb ? state.processingFacts.usbCompletedFrames : state.presentedFrames;
                    if (onsetMs < 0 && firstMusic.startFrame >= 0 && head > firstMusic.startFrame) onsetMs = observed;
                    if (firstMusic.frame >= 0 && head > firstMusic.frame) {
                        if (musicMs < 0) musicMs = observed;
                        if (firstMusic.hasExcerpt()) break;
                    }
                }
                SystemClock.sleep(25);
            }
            require(first.get() != null && musicMs >= 0 && firstMusic.hasExcerpt(),
                    requireUsb ? "USB 真传输及首 −70 dBFS 音乐窗口未出现" : "AudioTrack 真呈现及首 −70 dBFS 音乐窗口未出现");
            PlaybackService.State state = first.get();
            PlaybackService.ProcessingFacts facts = state.processingFacts;
            require(state.track != null && track.id.equals(state.track.id) && state.targetRate == target
                    && state.dsdMultiple == 1024 && facts.engineVerified
                    && facts.sourceRate == identity.dsdRate && facts.sourceBits == 1
                    && facts.streamingDsd && facts.sourcePcmRate == identity.pcmRate && facts.sourcePcmBits == 64
                    && state.monitorRate > 0 && "PC DSD Narrow FIR / Kaiser".equals(facts.appliedPreset),
                    "播放事实分别确认原始 1 位 DSD64、浮点中间、DSD1024 和 PCM 监听");
            long wholeDsd = Math.multiplyExact(identity.frames, 16);
            require(!state.renderComplete && facts.producedDsdFrames > 0 && facts.producedDsdFrames < wholeDsd
                    && facts.firstOutputSourceDsdFrames > 0 && facts.firstOutputSourceDsdFrames < identity.frames,
                    "首个真实输出早于读完整首及生成全量目标位流");
            JSONObject streamFacts = producer.get().reportedFacts();
            require(streamFacts != null && backend.equals(streamFacts.optString("requestedBackend")),
                    "实际 native 请求使用指定后端");
            if ("cpu".equals(backend)) require(!facts.usedGpu && facts.gpuDispatchBlocks == 0, "CPU 对照没有 GPU 派发");
            if ("1".equals(args.getString("studio_require_auto_gpu")))
                require("auto".equals(backend) && !requireUsb && streamFacts.optLong("gpuInterpolationBlocks") > 0,
                        "音乐台自动档已在本机监听上实际派发 GPU 插值块");
            int usbClock = 0;
            if (requireUsb) {
                JSONObject transport = new JSONObject(facts.usbStats);
                usbClock = transport.optInt("clockRate");
                require(facts.usbExclusive && facts.usbSessionActive && facts.audioTrackRate == 0
                        && facts.usbCompletedFrames > 0 && transport.optBoolean("clockVerified")
                        && usbClock == state.monitorRate && facts.usbRate == state.monitorRate
                        && facts.usbBits == state.monitorBits && Math.abs(facts.usbGain - testGain) < .00001f,
                        "DC-Elite 已完成真实 PCM 独占传输、读回时钟与位深、采用 −42 dB 且未创建 AudioTrack");
            } else {
                require(!facts.usbExclusive && !facts.usbSessionActive && facts.usbCompletedFrames == 0
                        && facts.audioTrackRate == state.monitorRate,
                        "Android 接收 PCM，未校验 DAC 硬件时钟");
            }
            require("digital".equals(facts.usbVolumeMode), "测试入队不能启用任何 USB 硬件音量模式");
            StudioListenChecks.press(test, activity, "信号链");
            Dialog signal = SignalChainChecks.dialog(activity);
            await(() -> ExperienceUiChecks.contains(test, targetText), 4000, "信号链显示真实 DSD1024 时钟");
            if (!requireUsb) await(() -> ExperienceUiChecks.contains(test, "Android PCM 接收"), 4000,
                    "系统信号链明确标记 Android PCM 接收");
            String screenshot = SignalChainChecks.capture(test, activity, signal, true);
            test.runOnMainSync(signal::dismiss);
            return "STUDIO_DSD_SOURCE_UI_PASS source=authorized-TF lengthMs=" + length + " requestedBackend=" + backend
                    + " firstTransportMs=" + firstMs + " firstMusicOnsetTransportMs=" + onsetMs + " firstMusicTransportMs=" + musicMs
                    + " musicThresholdDbfsBeforeGain=-70 musicWindowMs=10 firstMusicThresholdFrame=" + firstMusic.frame
                    + " firstMusicPcmGeneratedMs=" + firstMusic.producedAt
                    + " firstMusicWindowStartFrame=" + firstMusic.startFrame + " " + firstMusic.evidence()
                    + " sourceBitsReadAtFirstPcm=" + facts.firstOutputSourceDsdFrames
                    + " nativeInitialGeneratedDsdBits=" + streamFacts.optLong("generatedDsdFrames")
                    + " producedDsdTimelineBitsAtFirst=" + facts.producedDsdFrames + "/" + wholeDsd
                    + " " + DsdStreamingChecks.stages(streamFacts, "initial")
                    + " targetHz=" + state.targetRate + " pcmMonitorHz=" + state.monitorRate + " pcmBits=" + state.monitorBits
                    + " transport=" + (requireUsb ? "DC-Elite USB PCM" : "Android PCM")
                    + (requireUsb ? " usbClockHz=" + usbClock + " usbCompletedFrames=" + facts.usbCompletedFrames
                            + " usbStats=" + facts.usbStats : " audioTrackFrames=" + state.presentedFrames)
                    + " screenshot=" + screenshot;
        } finally {
            try {
                if (diagnostic && service.get() != null) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                try {
                    if (launched != null) {
                        MainActivity activity = launched;
                        int restoreOrientation = orientation;
                        test.runOnMainSync(() -> { activity.setRequestedOrientation(restoreOrientation); activity.finish(); });
                    }
                    if (bound) context.unbindService(connection);
                    test.waitForIdleSync();
                    if (diagnostic) isolation.saveAndVerify();
                    require(dbBefore.equals(sourceTracks(context)), "TF 试听未写入用户音源关联");
                    require(usbBefore.equals(usb.getAll()), "试听入队未改变任一 DAC 的设置");
                } finally {
                    StudioListenChecks.restorePrefs(preferences, previous);
                    SharedPreferences.Editor editor = listening.edit();
                    if (oldMode == null) editor.remove("mode");
                    else editor.putString("mode", oldMode);
                    require(editor.commit() && Objects.equals(oldMode, listening.getString("mode", null)), "恢复聆听模式");
                }
            }
        }
    }

    private static List<String> sourceTracks(Context context) {
        List<String> rows = new ArrayList<>();
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(context.getDatabasePath("music-library.db").getPath(),
                null, SQLiteDatabase.OPEN_READONLY);
             Cursor cursor = db.rawQuery("SELECT source, track, scan, uri FROM source_tracks ORDER BY source, track, uri", null)) {
            while (cursor.moveToNext()) {
                StringBuilder item = new StringBuilder();
                for (int index = 0; index < cursor.getColumnCount(); index++) {
                    String value = cursor.getString(index);
                    item.append(value.length()).append(':').append(value);
                }
                rows.add(item.toString());
            }
        }
        return rows;
    }

    private static void await(BooleanSupplier condition, long millis, String message) {
        long deadline = SystemClock.elapsedRealtime() + millis;
        do {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(35);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
