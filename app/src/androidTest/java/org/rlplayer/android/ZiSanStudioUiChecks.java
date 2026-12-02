package org.rlplayer.android;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class ZiSanStudioUiChecks {
    static String run(Instrumentation test, Bundle args) throws Exception {
        String route = args.getString("zisan_ui_route", "pcm");
        boolean dsdSource = "raw".equals(route), pcmRaw = "pcm-raw".equals(route);
        boolean raw = dsdSource || pcmRaw;
        String codec = args.getString("zisan_ui_codec", "");
        require(codec.isEmpty() || pcmRaw && (codec.equals("mp3") || codec.equals("aac")),
                "压缩试音只支持 pcm-raw 路线的原创 MP3 或 AAC");
        require(raw || "pcm".equals(route), "zisan_ui_route 须为 raw、pcm-raw 或 pcm");
        require(!dsdSource || "1".equals(args.getString("zisan_ui_confirm_low")), "原生 DSD64 试听前请确认 DAC 实体音量低");
        Context context = test.getTargetContext();
        UsbManager usb = context.getSystemService(UsbManager.class);
        UsbDevice device = null;
        for (UsbDevice item : usb.getDeviceList().values()) {
            if (item.getVendorId() != 0x152a || item.getProductId() != 0x8807 || !usb.hasPermission(item)) continue;
            require(device == null, "只连接一台已授权 ZiSan");
            device = item;
        }
        require(device != null, "需要已授权的 ZiSan 152a:8807");
        UsbDevice selected = device;
        SharedPreferences studio = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        SharedPreferences listening = context.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        SharedPreferences usbPrefs = context.getSharedPreferences("rlplayer_usb_output", Context.MODE_PRIVATE);
        Map<String, ?> studioBefore = studio.getAll(), listeningBefore = listening.getAll(), usbBefore = usbPrefs.getAll();
        File pcm = File.createTempFile("zisan-studio-ui-", ".wav", context.getCacheDir());
        File source = pcm;
        String id = UUID.randomUUID().toString(), title = "ZiSan UI validation " + id.substring(0, 8);
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service());
                ready.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { service.set(null); }
        };
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        MainActivity launched = null;
        boolean bound = false, isolated = false, seeded = false;
        try {
            int inputRate = raw ? 44100 : 48000, sourceRate = dsdSource ? 2822400 : inputRate;
            int seconds = pcmRaw ? 12 : 4;
            ZiSanUsbChecks.writeQuietWav(pcm, inputRate, seconds);
            if (pcmRaw && codec.isEmpty()) UsbPlaybackChecks.verifyQuietPcm(pcm, inputRate, 16, 0.00025, true, seconds);
            long duration = 1000L * seconds;
            if (!codec.isEmpty()) {
                String suffix = codec.equals("mp3") ? ".mp3" : ".m4a";
                source = File.createTempFile("zisan-studio-compressed-", suffix, context.getCacheDir());
                try (java.io.InputStream asset = test.getContext().getAssets().open("usb-native-dsd-quiet" + suffix)) {
                    Files.copy(asset, source.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                File proof = File.createTempFile("zisan-studio-decode-", ".wav", context.getCacheDir());
                try {
                    PlatformPcmDecoder.decode(context, Uri.fromFile(source), proof);
                    try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(proof, "r")) {
                        PcmTrackOutput.Wave format = PcmTrackOutput.Wave.readInput(input);
                        require(format.rate == inputRate && format.channels == 2
                                && (format.bits == 16 || format.floating && format.bits == 32), "原始试音解码格式");
                        require(format.durationMs() >= 7200, "原始试音解码长度");
                        duration = format.durationMs();
                        input.seek(format.offset);
                        double peak = 0;
                        for (long i = 0; i < 2 * format.frames; ++i) {
                            double value = format.floating ? Float.intBitsToFloat(Integer.reverseBytes(input.readInt()))
                                    : Short.reverseBytes(input.readShort()) / 32768.0;
                            require(Double.isFinite(value) && Math.abs(value) <= .0003, "原创压缩试音峰值校验");
                            peak = Math.max(peak, Math.abs(value));
                        }
                        require(peak >= .00004, "原创压缩试音有可测信号");
                    }
                } finally {
                    Files.deleteIfExists(proof.toPath());
                }
            } else if (dsdSource) {
                LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
                source = audio.renderDsd(Uri.fromFile(pcm), 64).wav;
                LocalAudio.DsdSource input = audio.sourceDsd(Uri.fromFile(source));
                require(input != null && input.channels == 2 && input.dsdRate == sourceRate, "实际源为双声道 DSD64");
                duration = input.frames * 1000 / input.dsdRate;
            }
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && ready.await(8, TimeUnit.SECONDS), "连接播放服务");
            PlaybackService player = service.get();
            PlaybackService.State old = StudioListenChecks.read(test, player);
            require(!old.playing && !old.preparing, "请在原会话暂停或停止时运行");
            isolation.begin(test, player);
            isolated = true;
            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                player.setUsbExclusive(selected);
                player.setUsbExclusiveVolume((float) Math.pow(10, -42.0 / 20));
                player.setUsbNativeDsd(raw);
            });
            seed(context, source, id, title, inputRate, dsdSource, duration, codec);
            seeded = true;
            require(studio.edit().putInt("bank", 0)
                    .remove("studio_name_0").remove("studio_name_1").remove("studio_name_2").remove("studio_name_3").commit(),
                    "准备独立测试参数组");
            for (int slot = 0; slot < 4; slot++) {
                StudioBank cfg = new StudioBank(raw ? 1 : 32, "poly-sinc-short-2s",
                        new JSONObject().put("pcmBackend", "cpu").put("outputBits", 32));
                cfg.withDsd(raw, dsdSource ? 1024 : 64).save(studio, slot);
            }
            require(listening.edit().putString("mode", "bit_perfect").commit(), "准备测试聆听入口");
            launched = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity activity = launched;
            await(() -> StudioListenChecks.activityIsBound(test, activity), 8000, "页面已连接服务");
            StudioListenChecks.press(test, activity, UiStrings.t("设置"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("聆听模式"));
            ExperienceUiChecks.selectSheetOption(test, "音乐台模式");
            await(() -> ListeningMode.current(context) == ListeningMode.CUSTOM
                    && ExperienceUiChecks.contains(test, "高级音频设置"), 5000, "主页选音乐台模式");
            for (String bank : new String[]{"B", "C", "A", "D"}) {
                int slot = bank.charAt(0) - 'A';
                StudioListenChecks.press(test, activity, "参数组");
                ExperienceUiChecks.selectSheetOption(test, activity.bankLabel(slot));
                require(studio.getInt("bank", -1) == slot, "参数组实际生效 " + bank);
            }
            StudioListenChecks.press(test, activity, "高级音频设置");
            ExperienceUiChecks.selectSheetOption(test, "滤波加速");
            await(() -> ExperienceUiChecks.contains(test, "由图形处理器协助适用的滤波级"), 10000, "GPU 后端能力已实际检测");
            ExperienceUiChecks.selectSheetOption(test, "CPU + GPU");
            await(() -> "adreno".equals(StudioBank.load(studio, 3).effects.optString("pcmBackend")),
                    5000, "D 组通过真实按钮保存 adreno");
            test.runOnMainSync(() -> {
                android.view.View nav = activity.getWindow().getDecorView().findViewWithTag("navigation-1");
                require(nav != null && nav.performClick(), "返回正常曲库");
            });
            StudioListenChecks.press(test, activity, "搜索音乐");
            await(() -> enterSearch(test, id.substring(0, 8)), 5000, "打开曲库搜索并填写夹具名称");
            ExperienceUiChecks.selectSheetOption(test, title);
            int targetRate = dsdSource ? 45158400 : pcmRaw ? inputRate * 64 : 1536000;
            int carrier = raw ? targetRate / 32 : targetRate;
            AtomicReference<PlaybackService.State> latest = new AtomicReference<>();
            try {
                await(() -> {
                    PlaybackService.State state = StudioListenChecks.read(test, player);
                    latest.set(state);
                    require(state.error.isEmpty(), state.error);
                    return state.track != null && id.equals(state.track.id) && state.targetRate == targetRate
                            && state.processingFacts.usbSessionActive && state.processingFacts.usbCompletedFrames >= carrier / 4;
                }, 35000, "正常播放未送出目标 USB 帧");
            } catch (AssertionError failed) {
                PlaybackService.State state = latest.get();
                if (state == null) throw failed;
                PlaybackService.ProcessingFacts facts = state.processingFacts;
                throw new AssertionError(failed.getMessage() + " | fixtureSelected=" + (state.track != null && id.equals(state.track.id))
                        + " playing=" + state.playing + " preparing=" + state.preparing + " buffering=" + state.buffering
                        + " targetHz=" + state.targetRate + " monitorHz=" + state.monitorRate
                        + " usbActive=" + facts.usbSessionActive + " usbFrames=" + facts.usbCompletedFrames
                        + " written=" + state.writtenFrames + " backend=" + facts.requestedBackend, failed);
            }
            PlaybackService.ProcessingFacts facts = latest.get().processingFacts;
            JSONObject stats = new JSONObject(facts.usbStats);
            require(facts.sourceRate == sourceRate && facts.audioTrackRate == 0 && stats.getBoolean("clockVerified")
                    && stats.getInt("clockRate") == carrier && stats.getInt("alt") == (raw ? 4 : 1)
                    && stats.getInt("errors") == 0 && "adreno".equals(facts.requestedBackend)
                    && (raw ? facts.usbNativeDsdActive && facts.usbNativeDsdRate == targetRate
                            && "DSD_U32_BE".equals(stats.getString("format"))
                            : !facts.usbNativeDsdActive && facts.usbBits == 32 && facts.usbRate == carrier),
                    "USB 时钟、规格或后端请求不符 " + facts.usbStats);
            test.runOnMainSync(() -> activity.navigate(MainActivity.STUDIO));
            StudioListenChecks.press(test, activity, "信号链");
            Dialog signal = SignalChainChecks.dialog(activity);
            await(() -> ExperienceUiChecks.contains(test, raw ? "原生 DSD" : "USB 独占")
                    && ExperienceUiChecks.contains(test, raw ? MainActivity.dsdRate(targetRate) : MainActivity.rate(targetRate)),
                    5000, "真实信号链未展示 USB 输出");
            test.runOnMainSync(signal::dismiss);
            if (pcmRaw) {
                require((codec.isEmpty() ? facts.sourceBits == 16 : facts.sourceBits == 16 || facts.sourceBits == 32)
                        && (codec.isEmpty() || !facts.sourceDecoder.isEmpty() && !"RLPlayer".equals(facts.sourceDecoder))
                        && facts.firstOutputSourcePcmFrames > 0
                        && facts.firstOutputSourcePcmFrames < inputRate * (long) seconds, "确认实际 PCM 分块输入与解码器");
                test.runOnMainSync(() -> player.seekTo(5000));
                await(() -> {
                    PlaybackService.State progress = StudioListenChecks.read(test, player);
                    require(progress.error.isEmpty(), progress.error);
                    return progress.positionMs >= 5120 && progress.processingFacts.usbNativeDsdActive;
                }, 15000, "定位后原生 DSD 已继续推进");
                test.runOnMainSync(player::playPause);
                await(() -> StudioListenChecks.read(test, player).paused, 5000, "播放器已暂停");
            }
            return "ZISAN_STUDIO_UI_PASS route=" + route + " codec=" + codec + " decoder=" + facts.sourceDecoder
                    + " seekPause=" + pcmRaw + " selectedBank=D persisted=adreno dispatched=" + facts.usedGpu
                    + " gpuBlocks=" + facts.gpuDispatchBlocks + " target=" + targetRate + " clock=" + carrier
                    + " frames=" + facts.usbCompletedFrames + " " + facts.usbStats;
        } finally {
            try {
                if (launched != null) { MainActivity activity = launched; test.runOnMainSync(activity::finish); }
                if (isolated) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                if (bound) context.unbindService(connection);
                test.waitForIdleSync();
                try {
                    if (isolated) isolation.saveAndVerify();
                    require(usbBefore.equals(usbPrefs.getAll()), "USB 偏好未被诊断覆盖");
                } finally {
                    try {
                        if (seeded) clear(context, source, id);
                        if (source != pcm) Files.deleteIfExists(source.toPath());
                        Files.deleteIfExists(pcm.toPath());
                    } finally {
                        StudioListenChecks.restorePrefs(studio, studioBefore);
                        StudioListenChecks.restorePrefs(listening, listeningBefore);
                    }
                }
            }
        }
    }

    private static boolean enterSearch(Instrumentation test, String title) {
        return enterSearch(test.getUiAutomation().getRootInActiveWindow(), title);
    }

    private static boolean enterSearch(AccessibilityNodeInfo item, String title) {
        if (item == null) return false;
        if (item.isVisibleToUser() && item.isEditable() && "搜索音乐".contentEquals(item.getContentDescription() == null ? "" : item.getContentDescription())) {
            Bundle value = new Bundle();
            value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, title);
            return item.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value);
        }
        for (int i = 0; i < item.getChildCount(); i++) if (enterSearch(item.getChild(i), title)) return true;
        return false;
    }

    private static void seed(Context context, File source, String id, String title, int rate, boolean raw, long duration, String codec) {
        String uri = Uri.fromFile(source).toString();
        try (SQLiteDatabase db = openLibrary(context)) {
            db.beginTransaction();
            try {
                db.execSQL("INSERT INTO sources(uri,kind) VALUES(?,0)", new Object[]{uri});
                db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified,dsd_rate,dsd_level,source_name,wav_meta_version)"
                                + " VALUES(?,?,?,'','',?,?,?,?, '',?,?,?,?,?,1)",
                        new Object[]{id, uri, title, duration, raw ? 176400 : rate, raw ? 1 : 16,
                                raw ? "audio/dsf" : codec.equals("mp3") ? "audio/mpeg" : codec.equals("aac") ? "audio/mp4" : "audio/wav", source.length(), source.lastModified(),
                                raw ? 2822400 : 0, raw ? 64 : 0, source.getName()});
                db.execSQL("INSERT INTO source_tracks(source,track,scan,uri) VALUES(?,?,'zisan-ui',?)", new Object[]{uri, id, uri});
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
    }

    private static void clear(Context context, File source, String id) {
        try (SQLiteDatabase db = openLibrary(context)) {
            db.execSQL("DELETE FROM source_tracks WHERE track=?", new Object[]{id});
            db.execSQL("DELETE FROM tracks WHERE id=?", new Object[]{id});
            db.execSQL("DELETE FROM sources WHERE uri=?", new Object[]{Uri.fromFile(source).toString()});
        }
    }

    private static SQLiteDatabase openLibrary(Context context) {
        return SQLiteDatabase.openDatabase(context.getDatabasePath("music-library.db").getPath(), null, SQLiteDatabase.OPEN_READWRITE);
    }

    private static void await(BooleanSupplier condition, long timeout, String message) {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        do {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(40);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
