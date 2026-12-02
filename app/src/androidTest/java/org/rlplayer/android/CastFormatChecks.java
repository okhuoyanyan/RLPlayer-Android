package org.rlplayer.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import org.json.JSONObject;
import org.rlplayer.android.cast.CastActivity;
import org.rlplayer.android.cast.CastSession;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class CastFormatChecks {
    private static final int SOURCE_RATE = 44_100;
    private static final int SECONDS = 5;
    private static final String RUN = "CAST_FORMAT";

    static String destinationUi(Instrumentation test, String expectedAddress, boolean portrait) throws Exception {
        Context target = test.getTargetContext();
        CastSession session = CastSession.get(target);
        require(!session.active() && session.mediaFormat().isEmpty(), "需要空闲投放会话");
        java.net.URL url = new java.net.URL(expectedAddress);
        require(url.getProtocol().equals("http") && url.getPath().equals("/device.xml")
                && java.net.InetAddress.getByName(url.getHost()).isSiteLocalAddress(), "需要隔离局域网接收器");
        String testReceiver = "RLP Studio（" + url.getAuthority() + "）";
        Uri source = DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, FixtureDocuments.CAST_WAV);
        String grant = "am start -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity";
        try (InputStream dispatch = new ParcelFileDescriptor.AutoCloseInputStream(test.getUiAutomation().executeShellCommand(grant))) {
            while (dispatch.read() != -1) { /* The test provider grants the synthetic file. */ }
        }
        await(test, () -> target.checkUriPermission(source, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED, "fixture read grant");
        String digest;
        try (InputStream input = target.getContentResolver().openInputStream(source)) { digest = sha(input); }
        MainActivity host = PcLibraryHandoffChecks.launchForeground(test, target);
        Instrumentation.ActivityMonitor monitor = test.addMonitor(CastActivity.class.getName(), null, false);
        Activity cast = null;
        try {
            test.runOnMainSync(() -> host.startActivity(new Intent(host, CastActivity.class)
                    .putExtra(CastActivity.MEDIA_URI, source.toString())));
            cast = test.waitForMonitorWithTimeout(monitor, 8000);
            require(cast instanceof CastActivity, "未打开 UPnP 页面");
            await(test, () -> call(session, "devices", new Class<?>[0]).toString().contains(testReceiver), "自动发现隔离设备");
            ExperienceUiChecks.selectSheetOption(test, testReceiver);
            await(test, () -> testReceiver.equals(String.valueOf(call(session, "selection", new Class<?>[0])))
                    && session.receiverFormats().contains("WAV") && session.mediaFormat().contains("WAV"), "选中指定设备与测试 WAV");
            PcLibraryHandoffChecks.screenshot(test, target, "upnp", portrait);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("开始投放"));
            await(test, () -> session.status().equals(UiStrings.f("%1$s 正在播放手机音频。", testReceiver)), "接收端实际播放原文件");
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("停止投放"));
            await(test, () -> !session.active() && session.status().contains(UiStrings.t("投放已停止，取流链接已收回。")), "释放取流链接");
            return "UPNP_DESTINATION_UI discovered=true selected=true playing=true stopped=true format=WAV sha256=" + digest;
        } finally {
            test.removeMonitor(monitor);
            Activity opened = cast;
            test.runOnMainSync(() -> { if (session.active()) session.stop(); if (opened != null) opened.finish(); host.finish(); });
        }
    }

    static String run(Instrumentation test, String address) throws Exception {
        Context target = test.getTargetContext();
        CastSession session = CastSession.get(target);
        require(!session.active() && session.mediaFormat().isEmpty(), "已有投放会话；先结束或放弃准备");
        File ignored = File.createTempFile("outside-cast-", ".wav", target.getCacheDir());
        File directory = session.renderCacheDir();
        StringBuilder evidence = new StringBuilder();
        Activity activity = null;
        File renderedWav = null;
        File renderedDsf = null;
        Object previousReceiver = call(session, "selection", new Class<?>[0]);
        try {
            writeSource(ignored);
            boolean[] accepted = {true};
            test.runOnMainSync(() -> accepted[0] = session.loadRendered(ignored, "Outside", false, SOURCE_RATE));
            require(!accepted[0] && ignored.isFile() && session.status().contains("专用缓存"),
                    "owned cache boundary reports the actual reason immediately");
            await(test, () -> session.status().contains("读取音频失败"), "invalid cache reported");
            File privateWave = File.createTempFile("cast-", ".wav", directory);
            try {
                writeSource(privateWave);
                test.runOnMainSync(() -> accepted[0] = session.loadRendered(privateWave, "Bad rate", false, 48000));
                require(!accepted[0] && privateWave.isFile() && session.status().contains("速率"),
                        "wrong WAV rate rejected with exact reason and ownership retained by caller");
                loadOwned(test, session, privateWave, false, SOURCE_RATE);
                test.runOnMainSync(session::stop);
                await(test, () -> !privateWave.exists(), "valid app-cache WAV accepted and cleanup owns file");
            } finally {
                privateWave.delete();
            }
            evidence.append(RUN).append(" CACHE_OUTSIDE preserved=true");
            checkNegotiation(ignored);
            evidence.append("\n").append(RUN).append(" NEGOTIATION wavAlias=true unsupportedDsf=true");
            if (address == null || address.trim().isEmpty()) return evidence.toString();

            Uri source = DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, FixtureDocuments.CAST_WAV);
            try (InputStream dispatch = new ParcelFileDescriptor.AutoCloseInputStream(test.getUiAutomation().executeShellCommand(
                    "am start -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity"))) {
                while (dispatch.read() != -1) { /* Wait for the fixture owner to launch. */ }
            }
            await(test, () -> target.checkUriPermission(source, android.os.Process.myPid(), android.os.Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED,
                    "managed fixture URI access");
            activity = test.startActivitySync(new Intent(target, CastActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            test.runOnMainSync(() -> call(session, "add", new Class<?>[]{String.class}, address));
            await(test, () -> session.status().contains("已识别") && !session.receiverFormats().isEmpty(), "LAN device and protocol info");
            require(session.receiverFormats().contains("WAV") && session.receiverFormats().contains("DSF"),
                    "test receiver does not declare WAV and DSF: " + session.receiverFormats());
            evidence.append("\n").append(RUN).append(" RECEIVER formats=").append(session.receiverFormats());

            String original;
            try (InputStream input = target.getContentResolver().openInputStream(source)) { original = sha(input); }
            test.runOnMainSync(() -> call(session, "load", new Class<?>[]{Uri.class}, source));
            await(test, () -> session.mediaFormat().equals("原文件 WAV"), "original WAV loaded");
            playToEnd(test, session);
            evidence.append("\n").append(RUN).append(" ORIGINAL_WAV sha256=").append(original);

            LocalAudio audio = new LocalAudio(target.getContentResolver(), target.getCacheDir());
            LocalAudio.Rendered wav = audio.render(source, SOURCE_RATE * 2, "poly-sinc-short-lp", new JSONObject());
            renderedWav = putInCastCache(wav.wav, directory, ".wav");
            String processed;
            try (InputStream input = Files.newInputStream(renderedWav.toPath())) { processed = sha(input); }
            require(!processed.equals(original) && wav.facts.getInt("outputRate") == SOURCE_RATE * 2, "actual WAV filter output");
            loadOwned(test, session, renderedWav, false, SOURCE_RATE * 2);
            playToEnd(test, session);
            File sentWav = renderedWav;
            await(test, () -> !sentWav.exists(), "WAV released after playback");
            evidence.append("\n").append(RUN).append(" PROCESSED_WAV rate=88200 released=true sha256=").append(processed);

            LocalAudio.Rendered dsf = audio.renderDsd(source, 64);
            renderedDsf = putInCastCache(dsf.wav, directory, ".dsf");
            String dsdHash;
            try (InputStream input = Files.newInputStream(renderedDsf.toPath())) { dsdHash = sha(input); }
            loadOwned(test, session, renderedDsf, true, SOURCE_RATE * 64);
            playToEnd(test, session);
            File sentDsf = renderedDsf;
            await(test, () -> !sentDsf.exists(), "DSF released after playback");
            evidence.append("\n").append(RUN).append(" PROCESSED_DSF rate=2822400 released=true sha256=").append(dsdHash);

            test.runOnMainSync(() -> call(session, "load", new Class<?>[]{Uri.class}, source));
            await(test, () -> session.mediaFormat().equals("原文件 WAV"), "prepare prior file for stale-selection check");
            test.runOnMainSync(() -> call(session, "load", new Class<?>[]{Uri.class}, Uri.parse("file:///not-a-content-uri")));
            await(test, () -> session.mediaFormat().isEmpty() && session.status().contains("读取音频失败"), "invalid selection retired original");
            test.runOnMainSync(() -> call(session, "start", new Class<?>[0]));
            require(!session.active(), "failed selection cannot start a previous file");
            evidence.append("\n").append(RUN).append(" INVALID_SELECTION blockedOldMedia=true");
            return evidence.toString();
        } finally {
            Activity visible = activity;
            test.runOnMainSync(() -> {
                session.stop();
                try {
                    Class<?> renderer = Class.forName("org.rlplayer.android.cast.UpnpRenderer");
                    call(session, "select", new Class<?>[]{renderer}, previousReceiver);
                } catch (ClassNotFoundException error) { throw new AssertionError(error); }
                if (visible != null) visible.finish();
            });
            ignored.delete();
            if (renderedWav != null) renderedWav.delete();
            if (renderedDsf != null) renderedDsf.delete();
        }
    }

    static String runOriginalFormats(Instrumentation test, String address) throws Exception {
        Context target = test.getTargetContext();
        CastSession session = CastSession.get(target);
        require(!session.active() && session.mediaFormat().isEmpty(), "请先结束现有投放");
        boolean lan = address != null && !address.trim().isEmpty();
        Object originalSelection = call(session, "selection", new Class<?>[0]);
        try (InputStream grant = new ParcelFileDescriptor.AutoCloseInputStream(test.getUiAutomation().executeShellCommand(
                "am start -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity --ez cast_original_only true"))) {
            while (grant.read() != -1) { /* Wait for the provider to grant the test URIs. */ }
        }
        String[] ids = FixtureDocuments.CAST_ORIGINAL_IDS;
        Uri[] inputs = new Uri[ids.length];
        for (int i = 0; i < ids.length; i++) {
            Uri uri = DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, ids[i]);
            inputs[i] = uri;
            await(test, () -> target.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED, ids[i]);
        }
        Activity screen = test.startActivitySync(new Intent(target, CastActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        StringBuilder receipt = new StringBuilder("CAST_ORIGINAL");
        try {
            if (lan) {
                test.runOnMainSync(() -> call(session, "add", new Class<?>[]{String.class}, address));
                await(test, () -> session.status().contains("已识别") && !session.receiverFormats().isEmpty(),
                        "PC 接收器发现和协议");
                require(session.receiverFormats().contains("MP3") && session.receiverFormats().contains("AAC")
                        && session.receiverFormats().contains("M4A"), "接收端没有声明三种原文件格式：" + session.receiverFormats());
            }
            for (int index = 4; index < inputs.length; index++) {
                Uri input = inputs[index];
                test.runOnMainSync(() -> call(session, "load", new Class<?>[]{Uri.class}, input));
                await(test, () -> session.mediaFormat().isEmpty() && session.status().contains("读取音频失败"),
                        "不能投放: " + ids[index]);
                if (index == 4) require(session.status().contains("视频轨道"), session.status());
                require(!session.active(), "拒绝源不能启动播放");
            }
            receipt.append(" rejectedVideo=true rejectedBadId3=true rejectedOti=true rejectedDescriptorLength=true");
            String[] formats = {"MP3","AAC","M4A","M4A"};
            for (int index = 0; index < formats.length; index++) {
                Uri input = inputs[index];
                String format = formats[index];
                String fingerprint;
                try (InputStream bytes = target.getContentResolver().openInputStream(input)) { fingerprint = sha(bytes); }
                test.runOnMainSync(() -> call(session, "load", new Class<?>[]{Uri.class}, input));
                await(test, () -> session.mediaFormat().equals("原文件 " + format)
                        || session.status().contains("读取音频失败"), ids[index]);
                require(session.mediaFormat().equals("原文件 " + format), ids[index] + " · " + session.status());
                if (lan) playToEnd(test, session);
                receipt.append("\n").append(ids[index]).append(" format=").append(format)
                        .append(" sha256=").append(fingerprint).append(" lanPlayback=").append(lan);
            }
            return receipt.toString();
        } finally {
            test.runOnMainSync(() -> {
                session.stop();
                try {
                    Class<?> renderer = Class.forName("org.rlplayer.android.cast.UpnpRenderer");
                    call(session, "select", new Class<?>[]{renderer}, originalSelection);
                } catch (ClassNotFoundException error) { throw new AssertionError(error); }
                screen.finish();
            });
        }
    }

    private static void checkNegotiation(File outside) throws Exception {
        Class<?> media = Class.forName("org.rlplayer.android.cast.CastStream$Media");
        Class<?> formats = Class.forName("org.rlplayer.android.cast.UpnpRenderer$Formats");
        Method parse = formats.getDeclaredMethod("parse", String.class);
        parse.setAccessible(true);
        Object wavOnly = parse.invoke(null, "http-get:*:audio/x-wav:*,rtsp-rtp-udp:*:audio/x-dsf:*");
        Method rendered = media.getDeclaredMethod("rendered", File.class, String.class, boolean.class, int.class);
        rendered.setAccessible(true);
        Object wav = rendered.invoke(null, outside, "WAV", false, SOURCE_RATE);
        require("audio/x-wav".equals(call(wavOnly, "mime", new Class<?>[]{media}, wav)), "receiver MIME alias used for WAV");
        Method supported = formats.getDeclaredMethod("supportedMime", String.class);
        supported.setAccessible(true);
        require("".equals(supported.invoke(wavOnly, ".dsf")), "non-HTTP DSF declaration rejected");
        Object withDsf = parse.invoke(null, "http-get:*:audio/dsf:*");
        require("audio/dsf".equals(supported.invoke(withDsf, ".dsf")), "standard HTTP DSF alias recognized");
    }

    private static File putInCastCache(File rendered, File directory, String suffix) throws IOException {
        File owned = File.createTempFile("cast-", suffix, directory);
        try {
            Files.copy(rendered.toPath(), owned.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return owned;
        } catch (IOException failure) {
            owned.delete();
            throw failure;
        } finally {
            rendered.delete();
        }
    }

    private static void loadOwned(Instrumentation test, CastSession session, File file, boolean dsf, int rate) {
        boolean[] accepted = {false};
        test.runOnMainSync(() -> accepted[0] = session.loadRendered(file, file.getName(), dsf, rate));
        require(accepted[0], "processed audio handoff: " + session.status());
        await(test, () -> session.mediaFormat().contains((dsf ? "DSF" : "WAV") + " · " + rate), "processed audio loaded");
    }

    static void playToEnd(Instrumentation test, CastSession session) {
        test.runOnMainSync(() -> call(session, "start", new Class<?>[0]));
        await(test, () -> session.status().contains("正在播放手机音频") || !session.active(), "receiver real PLAYING state");
        require(session.status().contains("正在播放手机音频"), "receiver did not report PLAYING: " + session.status());
        await(test, () -> !session.active(), "receiver natural completion");
        require(session.status().contains("已结束"), "receiver did not finish naturally: " + session.status());
    }

    static void await(Instrumentation test, BooleanSupplier until, String name) {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        AtomicReference<Boolean> success = new AtomicReference<>(false);
        do {
            test.runOnMainSync(() -> success.set(until.getAsBoolean()));
            if (success.get()) return;
            SystemClock.sleep(75);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(name);
    }

    static Object call(Object object, String name, Class<?>[] types, Object... parameters) {
        try {
            Method method = object.getClass().getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(object, parameters);
        } catch (InvocationTargetException failure) {
            throw new AssertionError(name, failure.getCause());
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(name, failure);
        }
    }

    static void writeSource(File file) throws IOException {
        int frameCount = SOURCE_RATE * SECONDS;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R','I','F','F'}).putInt(36 + frameCount * 4)
                .put(new byte[]{'W','A','V','E','f','m','t',' '}).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(SOURCE_RATE).putInt(SOURCE_RATE * 4).putShort((short) 4).putShort((short) 16)
                .put(new byte[]{'d','a','t','a'}).putInt(frameCount * 4);
        ByteBuffer period = ByteBuffer.allocate(SOURCE_RATE * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < SOURCE_RATE; i++) {
            period.putShort((short) Math.round(100 * Math.sin(2 * Math.PI * 431 * i / SOURCE_RATE)));
            period.putShort((short) Math.round(160 * Math.sin(2 * Math.PI * 617 * i / SOURCE_RATE)));
        }
        try (BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(file))) {
            output.write(header.array());
            for (int repeat = 0; repeat < SECONDS; repeat++) output.write(period.array());
        }
    }

    static String sha(InputStream input) throws Exception {
        require(input != null, "read fixture for digest");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] block = new byte[8192];
        for (int read; (read = input.read(block)) != -1;) digest.update(block, 0, read);
        StringBuilder result = new StringBuilder();
        for (byte value : digest.digest()) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }

    private static void require(boolean rule, String message) {
        if (!rule) throw new AssertionError(message);
    }
}

