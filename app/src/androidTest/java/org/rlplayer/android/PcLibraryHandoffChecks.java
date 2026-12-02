package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;

final class PcLibraryHandoffChecks {
    static String match() throws Exception {
        MusicLibrary.Track track = new MusicLibrary.Track("fixture", Uri.parse("file:///Album.wav"), "Movement", "Artist", "Album",
                30_000, 44100, 16, "audio/wav", null, "", 2, 0, false, 0, 0, "Album.wav", 750, 3000);
        PcLibraryHandoff.Source source = new PcLibraryHandoff.Source(track, 843000, 30_000);
        JSONObject exact = new JSONObject().put("id", "file-1").put("title", "Movement").put("artist", "Artist")
                .put("album", "Album").put("sourceName", "Album.wav").put("sampleRate", 44100).put("bytes", "843000")
                .put("duration", 30).put("cueStart", 10).put("cueEnd", 40);
        require(PcLibraryHandoff.match(source, exact).exact, "CUE 分轨与原音源各字段一致");
        JSONObject other = new JSONObject(exact.toString()).put("artist", "Different Artist").put("bytes", 844000);
        PcLibraryHandoff.Candidate uncertain = PcLibraryHandoff.match(source, other);
        require(uncertain != null && !uncertain.exact, "同名不同标签和文件大小不能作为精确命中");
        require(PcLibraryHandoff.match(source, new JSONObject(exact.toString()).put("sampleRate", 48000)) == null,
                "同名但异采样率版本不参与匹配");
        require(PcLibraryHandoff.match(source, new JSONObject(exact.toString()).put("cueStart", 10.0133)) == null,
                "CUE 相差一格也不当成同一分轨");
        require(PcLibraryHandoff.match(source, new JSONObject(exact.toString()).put("cueEnd", -1)) == null,
                "明确截止与末轨 EOF 不混用");
        require(PcLibraryHandoff.match(source, new JSONObject(exact.toString()).put("duration", 31)) == null,
                "同名异时长版本不参与匹配");
        require(PcLibraryHandoff.validPosition(15, 7, false, 8300), "慢响应允许该请求正常推进");
        require(!PcLibraryHandoff.validPosition(15, 7, false, 2500)
                        && !PcLibraryHandoff.validPosition(7.5, 7, true, 8300),
                "意外超前或暂停进度漂移拒绝");
        return "PC_LIBRARY_HANDOFF_MATCH_PASS strict CUE, timing, metadata, file size, sample rate and delayed receipt window";
    }

    static String callbackRace(Instrumentation test) throws Exception {
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        java.util.concurrent.atomic.AtomicInteger remote = new java.util.concurrent.atomic.AtomicInteger(1);
        java.util.concurrent.atomic.AtomicInteger deliveries = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch invalidated = new java.util.concurrent.CountDownLatch(1);
        PcLibraryHandoff.Watch watch = new PcLibraryHandoff.Watch(main, 1500, () -> remote.get() == 1, () -> {
            deliveries.incrementAndGet();
            invalidated.countDown();
        }, () -> deliveries.addAndGet(100));
        test.runOnMainSync(watch::start);
        remote.incrementAndGet();
        require(invalidated.await(1, java.util.concurrent.TimeUnit.SECONDS), "远端会话改变，即使原请求永不回调也恢复界面");
        java.util.concurrent.CountDownLatch timeout = new java.util.concurrent.CountDownLatch(1);
        PcLibraryHandoff.Watch silent = new PcLibraryHandoff.Watch(main, 140, () -> true,
                () -> deliveries.addAndGet(100), timeout::countDown);
        test.runOnMainSync(silent::start);
        require(timeout.await(1, java.util.concurrent.TimeUnit.SECONDS), "静默连接受独立超时限制");
        PcLibraryHandoff.Watch closed = new PcLibraryHandoff.Watch(main, 80, () -> false,
                () -> deliveries.addAndGet(100), () -> deliveries.addAndGet(100));
        test.runOnMainSync(() -> { closed.start(); closed.close(); });
        SystemClock.sleep(250);
        require(deliveries.get() == 1, "已关闭验收与过期回调不重复更新界面");
        return "PC_LIBRARY_HANDOFF_CALLBACK_PASS invalidated epoch, silent timeout, destruction cleanup";
    }

    static MainActivity launchForeground(Instrumentation test, Context context) throws Exception {
        Instrumentation.ActivityMonitor monitor = test.addMonitor(MainActivity.class.getName(), null, false);
        try {
            String component = context.getPackageName() + "/" + MainActivity.class.getName();
            String command = "am start --user current -f 0x18000000 -n " + component;
            // HyperOS can veto the target process's own background launch, even in instrumentation.
            try (var result = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                    test.getUiAutomation().executeShellCommand(command))) {
                String response = new String(result.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                require(!response.contains("Error:"), "系统未能从前台启动测试播放器");
            }
            android.app.Activity activity = test.waitForMonitorWithTimeout(monitor, 8000);
            require(activity instanceof MainActivity, "八秒内未收到播放器 Activity，检查屏幕是否解锁");
            return (MainActivity) activity;
        } finally {
            test.removeMonitor(monitor);
        }
    }

    static void screenshot(Instrumentation test, Context context, String part, boolean portrait) throws Exception {
        try { test.getUiAutomation().waitForIdle(220, 1700); }
        catch (java.util.concurrent.TimeoutException ignored) { }
        SystemClock.sleep(260);
        android.graphics.Bitmap image = test.getUiAutomation().takeScreenshot();
        require(image != null, "无法截取接续屏幕");
        if (portrait && image.getWidth() >= image.getHeight()) {
            image.recycle();
            throw new AssertionError("实际接续截图仍未旋转到竖屏");
        }
        File file = File.createTempFile("handoff-ui-" + part + "-", ".png", context.getCacheDir());
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            require(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out), "无法写入接续截图");
        } finally { image.recycle(); }
        Bundle status = new Bundle();
        status.putString("stream", "\nHANDOFF_UI_CAPTURE_" + part.toUpperCase(java.util.Locale.ROOT) + "=" + file.getAbsolutePath() + "\n");
        test.sendStatus(0, status);
    }

    private static void require(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
