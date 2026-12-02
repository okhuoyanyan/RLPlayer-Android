package org.rlplayer.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;

import org.rlplayer.android.cast.CastActivity;
import org.rlplayer.android.cast.CastSession;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.function.BooleanSupplier;

final class CueCastChecks {
    private static final int RATE = 44100;
    private static final int START75 = 151, END75 = 451;
    private static final int START = START75 * RATE / 75, END = END75 * RATE / 75;

    static String run(Instrumentation test, String address) throws Exception {
        if (address == null || address.isBlank()) throw new IllegalArgumentException("需要隔离接收器描述地址");
        Context context = test.getTargetContext();
        CastSession session = CastSession.get(context);
        require(!session.active() && session.mediaFormat().isEmpty(), "需要空闲投放会话");
        Object previous = invoke(session, "selection", new Class<?>[0]);
        File source = File.createTempFile("cue-cast-proof-", ".wav", context.getCacheDir());
        Activity activity = null;
        try {
            Files.write(source.toPath(), wave(0, 8 * RATE));
            String expected = sha256(wave(START, END));
            MusicLibrary.Track track = new MusicLibrary.Track("cue-cast-independent", Uri.fromFile(source),
                    "CUE CAST QA 151-451", "", "", 4000, RATE, 16, "audio/wav", null, "", 2, 1,
                    false, 0, 0, source.getName(), START75, END75);
            activity = test.startActivitySync(new Intent(context, CastActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            test.runOnMainSync(() -> invoke(session, "add", new Class<?>[]{String.class}, address));
            await(test, session, () -> session.status().contains("已识别") && session.receiverFormats().contains("WAV"),
                    "隔离接收器声明 WAV");
            test.runOnMainSync(() -> invoke(session, "loadTrack", new Class<?>[]{MusicLibrary.Track.class}, track));
            await(test, session, () -> session.mediaFormat().equals("CUE 分轨 WAV · 44100 Hz"), "正常入口生成单轨");
            test.runOnMainSync(() -> invoke(session, "start", new Class<?>[0]));
            await(test, session, () -> session.status().contains("正在播放手机音频"), "PC AVTransport 确认 PLAYING");
            await(test, session, () -> !session.active() && session.status().contains("已结束"), "PC 自然完成");
            return "CUE_CAST start75=" + START75 + " end75=" + END75 + " frames=" + (END - START)
                    + " bytes=" + (44 + (END - START) * 4) + " expectedSha256=" + expected
                    + " receiverPlaying=true receiverNaturalEnd=true";
        } finally {
            Activity launched = activity;
            Class<?> renderer = Class.forName("org.rlplayer.android.cast.UpnpRenderer");
            test.runOnMainSync(() -> {
                session.stop();
                invoke(session, "select", new Class<?>[]{renderer}, previous);
                if (launched != null) launched.finish();
            });
            Files.deleteIfExists(source.toPath());
        }
    }

    private static byte[] wave(int start, int end) {
        int bytes = (end - start) * 4;
        ByteBuffer out = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66).putInt(16);
        out.putShort((short) 1).putShort((short) 2).putInt(RATE).putInt(RATE * 4)
                .putShort((short) 4).putShort((short) 16).putInt(0x61746164).putInt(bytes);
        for (int frame = start; frame < end; frame++) {
            out.putShort((short) (frame % 257 - 128)).putShort((short) (96 - frame % 193));
        }
        return out.array();
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
        return hex.toString();
    }

    private static Object invoke(CastSession session, String name, Class<?>[] types, Object... args) {
        try {
            Method method = CastSession.class.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(session, args);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void await(Instrumentation test, CastSession session, BooleanSupplier done, String label) {
        long deadline = SystemClock.elapsedRealtime() + 15000;
        boolean[] ready = {false};
        String[] status = {""};
        do {
            test.runOnMainSync(() -> {
                ready[0] = done.getAsBoolean();
                status[0] = session.status();
            });
            if (ready[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(label + " · " + status[0]);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
