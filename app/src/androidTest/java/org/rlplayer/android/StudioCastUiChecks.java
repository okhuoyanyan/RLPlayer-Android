package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.View;

import org.json.JSONObject;
import org.rlplayer.android.cast.CastActivity;
import org.rlplayer.android.cast.CastSession;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

final class StudioCastUiChecks {
    static String run(Instrumentation test, String receiverAddress, String kind) throws Exception {
        Context context = test.getTargetContext();
        boolean originalAudio = "original".equals(kind), dsd = "dsd".equals(kind);
        require(originalAudio || dsd || "pcm".equals(kind), "原音、PCM 或 DSD 投放测试");
        CastSession session = CastSession.get(context);
        Object initialReceiver = CastFormatChecks.call(session, "selection", new Class<?>[0]);
        Field busyField = CastSession.class.getDeclaredField("busy");
        busyField.setAccessible(true);
        Field statusField = CastSession.class.getDeclaredField("status");
        statusField.setAccessible(true);
        Field mediaField = CastSession.class.getDeclaredField("media");
        mediaField.setAccessible(true);
        AtomicReference<Supplier<?>> initialStatus = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                if (!session.active() && !busyField.getBoolean(session) && mediaField.get(session) == null)
                    initialStatus.set((Supplier<?>)statusField.get(session));
            } catch (IllegalAccessException error) { throw new AssertionError(error); }
        });
        if (initialStatus.get() == null) return "STUDIO_CAST_UI_SKIPPED existing cast activity or selected media preserved";

        SharedPreferences preferences = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        SharedPreferences listening = context.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        Map<String, ?> previous = preferences.getAll(), previousListening = listening.getAll();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        ServiceConnection binding = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service()); ready.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { service.set(null); }
        };
        File cache = session.renderCacheDir();
        Set<String> before = names(cache);
        File input = File.createTempFile("studio-cast-ui-", ".wav", context.getCacheDir());
        MainActivity main = null;
        CastActivity cast = null;
        Instrumentation.ActivityMonitor monitor = test.addMonitor(CastActivity.class.getName(), null, false);
        boolean bound = false, diagnostic = false, castRequested = false;
        try {
            if (!originalAudio) Files.write(input.toPath(), fixture());
            Uri sourceUri = originalAudio ? originalWav(test, context) : Uri.fromFile(input);
            bound = context.bindService(PlaybackService.intent(context), binding, Context.BIND_AUTO_CREATE);
            require(bound && ready.await(8, TimeUnit.SECONDS), "播放服务连接");
            PlaybackService player = service.get();
            AtomicReference<PlaybackService.State> original = new AtomicReference<>();
            test.runOnMainSync(() -> original.set(player.state()));
            if (original.get().playing || original.get().preparing || original.get().buffering) {
                return "STUDIO_CAST_UI_SKIPPED existing local playback preserved";
            }
            isolation.begin(test, player);
            diagnostic = true;
            require(preferences.edit().putInt("bank", 0).commit(), "测试隔离设置");
            StudioBank config = new StudioBank(2, "poly-sinc-short-lp", new JSONObject()).withDsd(dsd, 64);
            (originalAudio ? config.withBypass() : config).save(preferences, 0);
            ListeningMode.useStudio(context);
            String title = "音乐台投放回归 · 44.1 kHz";
            MusicLibrary.Track source = new MusicLibrary.Track("studio-cast-" + UUID.randomUUID(), sourceUri,
                    title, "测试夹具", "", originalAudio ? 5000 : 2600, 44100, 16, "audio/wav", null);
            test.runOnMainSync(() -> {
                player.setQueue(Collections.emptyList(), 0, "", 1, new JSONObject());
                player.enqueue(source);
            });
            main = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity activity = main;
            long deadline = SystemClock.uptimeMillis() + 9000;
            boolean pressed = false;
            while (!pressed && SystemClock.uptimeMillis() < deadline) {
                AtomicReference<Boolean> didClick = new AtomicReference<>(false);
                test.runOnMainSync(() -> {
                    if (activity.playback() == null || activity.current() == null
                            || !activity.current().id.equals(source.id)) return;
                    View nav = activity.getWindow().getDecorView().findViewWithTag("navigation-" + MainActivity.STUDIO);
                    if (nav != null) nav.performClick();
                    didClick.set(ExperienceUiChecks.clickMain(activity, UiStrings.t("设置")));
                });
                pressed = didClick.get();
                if (!pressed) SystemClock.sleep(70);
            }
            require(pressed, "音乐台打开真实齿轮设置");
            castRequested = true;
            String upnp = UiStrings.t("UPnP 投放");
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("输出与设备"));
            StudioListenChecks.press(test, activity, upnp);
            cast = (CastActivity) test.waitForMonitorWithTimeout(monitor, 24000);
            require(cast != null, "未打开 CastActivity，导出=" + activity.exportEvidence() + "，投放=" + session.status());
            int expectedRate = originalAudio ? 44100 : dsd ? 2822400 : 88200;
            String expectedFormat = originalAudio ? "原文件 WAV" : String.valueOf(expectedRate) + " Hz";
            deadline = SystemClock.uptimeMillis() + 7000;
            while ((!session.mediaFormat().contains(expectedFormat) || !ExperienceUiChecks.has(test, upnp))
                    && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(90);
            }
            require(ExperienceUiChecks.has(test, upnp) && session.mediaFormat().contains(expectedFormat),
                    "投放页面未显示 " + expectedFormat + "，实际格式=" + session.mediaFormat() + "，状态=" + session.status());
            Set<String> generated = names(cache);
            generated.removeAll(before);
            require(generated.size() == (originalAudio ? 0 : 1), "原音使用原文件，处理模式生成唯一独立缓存");
            File rendered = originalAudio ? null : new File(cache, generated.iterator().next());
            LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
            Uri payload = originalAudio ? sourceUri : Uri.fromFile(rendered);
            require(originalAudio ? sourceUri.toString().equals(cast.getIntent().getStringExtra(CastActivity.MEDIA_URI))
                    : cast.getIntent().getStringExtra(CastActivity.MEDIA_URI) == null, "投放使用对应路径");
            long expectedFrames = originalAudio ? expectedRate * 5L : expectedRate * 26L / 10;
            long bytes;
            String sha;
            if (dsd) {
                LocalAudio.DsdSource sourceDsd = audio.sourceDsd(payload);
                require(sourceDsd != null && sourceDsd.level == 64 && sourceDsd.dsdRate == expectedRate
                        && sourceDsd.channels == 2 && sourceDsd.frames >= expectedFrames
                        && sourceDsd.frames <= expectedFrames + expectedRate * 3L / 10, "真实 DSF 文件头、位率和滤波尾部样本数");
                expectedFrames = sourceDsd.frames;
            } else {
                LocalAudio.PcmSource wav = audio.sourcePcm(payload);
                long maximumFrames = originalAudio ? expectedFrames : expectedFrames + expectedRate * 3L / 10;
                require(wav != null && wav.rate == expectedRate && wav.channels == 2
                                && wav.frames >= expectedFrames && wav.frames <= maximumFrames,
                        "真实 WAV 文件头、采样率和帧数");
                expectedFrames = wav.frames;
            }
            try (android.content.res.AssetFileDescriptor asset = context.getContentResolver().openAssetFileDescriptor(payload, "r");
                 java.io.InputStream result = asset.createInputStream()) {
                bytes = asset.getLength();
                require(bytes > 0, "投放文件长度已确认");
                sha = CastFormatChecks.sha(result);
            }
            String evidence = " mode=" + kind + " rate=" + expectedRate + " frames=" + expectedFrames + " bytes=" + bytes + " sha256=" + sha;
            if (receiverAddress == null || receiverAddress.isEmpty()) {
                return "STUDIO_CAST_UI_PASS prepared" + evidence;
            }
            java.net.URI receiver = java.net.URI.create(receiverAddress);
            require("http".equals(receiver.getScheme()) && "/device.xml".equals(receiver.getPath()) && receiver.getPort() > 0
                    && java.net.InetAddress.getByName(receiver.getHost()).isSiteLocalAddress(), "仅连接显式指定的隔离局域网接收端");
            CastFormatChecks.await(test, () -> !(Boolean) CastFormatChecks.call(session, "busy", new Class<?>[0]),
                    "等待初次自动发现结束");
            test.runOnMainSync(() -> CastFormatChecks.call(session, "add", new Class<?>[]{String.class}, receiverAddress));
            CastFormatChecks.await(test, () -> session.status().contains("已识别") && session.receiverFormats().contains(dsd ? "DSF" : "WAV"),
                    "指定接收端声明支持源格式");
            CastFormatChecks.playToEnd(test, session);
            return "STUDIO_CAST_UI_PASS receiver finished" + evidence;
        } finally {
            test.removeMonitor(monitor);
            try {
                if (diagnostic && service.get() != null) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                CastActivity downstream = cast;
                MainActivity upstream = main;
                try {
                    boolean retire = castRequested;
                    test.runOnMainSync(() -> {
                        if (downstream != null) downstream.finish();
                        if (upstream != null) upstream.finish();
                        if (retire) session.stop();
                    });
                    if (bound) context.unbindService(binding);
                    test.waitForIdleSync();
                    if (castRequested) {
                        long deadline = SystemClock.uptimeMillis() + 5000;
                        while (!names(cache).equals(before) && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50);
                        require(names(cache).equals(before), "已回收本次专用投放文件");
                        test.runOnMainSync(() -> {
                            try {
                                Object selected = mediaField.get(session);
                                if (originalAudio && selected != null) {
                                    Field uri = selected.getClass().getDeclaredField("uri");
                                    uri.setAccessible(true);
                                    require(fixtureUri().equals(uri.get(selected)), "只移除本次原音投放音源");
                                    mediaField.set(session, null);
                                    selected = null;
                                }
                                require(selected == null, "已回收本次投放音源");
                                if (receiverAddress != null && !receiverAddress.isEmpty()) {
                                    Field receiver = CastSession.class.getDeclaredField("selected");
                                    receiver.setAccessible(true);
                                    receiver.set(session, initialReceiver);
                                }
                                statusField.set(session, initialStatus.get());
                                require(statusField.get(session) == initialStatus.get() && mediaField.get(session) == null,
                                        "已恢复原投放状态提供者和空闲选择");
                            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
                        });
                    }
                } finally {
                    try {
                        if (diagnostic) {
                            ExperienceUiChecks.restore(preferences, previous, "bank", "applied_bank", "studio_0", "studio_active");
                            ExperienceUiChecks.restore(listening, previousListening, "mode");
                            isolation.saveAndVerify();
                        }
                    } finally { Files.deleteIfExists(input.toPath()); }
                }
            }
        }
    }

    private static Uri fixtureUri() {
        return android.provider.DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, FixtureDocuments.CAST_WAV);
    }

    private static Uri originalWav(Instrumentation test, Context context) throws Exception {
        String grant = "am start -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity";
        try (java.io.InputStream dispatch = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                test.getUiAutomation().executeShellCommand(grant))) {
            while (dispatch.read() != -1) { /* Wait for the fixture provider to grant this file. */ }
        }
        Uri uri = fixtureUri();
        CastFormatChecks.await(test, () -> context.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED, "读取原音测试文件");
        return uri;
    }

    private static Set<String> names(File folder) {
        String[] files = folder.list();
        return files == null ? new HashSet<>() : new HashSet<>(Arrays.asList(files));
    }

    private static byte[] fixture() {
        int rate = 44100, frames = rate * 26 / 10, size = frames * 4;
        ByteBuffer buffer = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(0x46464952).putInt(36 + size).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(rate).putInt(rate * 4).putShort((short) 4).putShort((short) 16)
                .putInt(0x61746164).putInt(size);
        for (int i = 0; i < frames; i++) {
            short sample = (short) (240 * Math.sin(2 * Math.PI * 257 * i / rate));
            buffer.putShort(sample).putShort(sample);
        }
        return buffer.array();
    }

    private static void require(boolean check, String label) { if (!check) throw new AssertionError(label); }
}
