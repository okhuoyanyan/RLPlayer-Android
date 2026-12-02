package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import org.rlplayer.android.cast.CastSession;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

final class CuePresentationChecks {
    private static final int RATE = 44100;

    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        File source = File.createTempFile("cue-ui-proof-", ".wav", context.getCacheDir());
        CastSession session = CastSession.get(context);
        require(!session.active() && session.mediaFormat().isEmpty(), "投放会话须空闲");
        File castFile = null;
        try {
            byte[] input = fixture();
            Files.write(source.toPath(), input);
            MusicLibrary.Track quiet = track(source, 1, 0, 75), tone = track(source, 2, 75, -1);
            LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
            float[] blank = PlaybackWaveform.extract(quiet, context, audio, context.getCacheDir());
            float[] waves = PlaybackWaveform.extract(tone, context, audio, context.getCacheDir());
            require(blank.length == 132 && waves.length == 132, "每段独立波形");
            for (float level : blank) require(level == 0, "静音段未借用相邻曲波形");
            for (float level : waves) require(level > .9f, "音乐段实际峰值");
            require("00:01.000 – 文件末尾".equals(MainActivity.cueRange(tone)), "分轨起点及末轨显示");

            Method load = session.getClass().getDeclaredMethod("loadTrack", MusicLibrary.Track.class);
            load.setAccessible(true);
            test.runOnMainSync(() -> {
                try { load.invoke(session, tone); }
                catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
            });
            Field mediaField = CastSession.class.getDeclaredField("media");
            mediaField.setAccessible(true);
            AtomicReference<Object> chosen = new AtomicReference<>();
            long deadline = SystemClock.elapsedRealtime() + 5000;
            do {
                test.runOnMainSync(() -> {
                    try { chosen.set(mediaField.get(session)); }
                    catch (IllegalAccessException failure) { throw new AssertionError(failure); }
                });
                if (chosen.get() != null) break;
                SystemClock.sleep(25);
            } while (SystemClock.elapsedRealtime() < deadline);
            Object media = chosen.get();
            require(media != null && session.mediaFormat().equals("CUE 分轨 WAV · 44100 Hz"), "投放源显示实际分轨 " + session.status());
            Field owned = media.getClass().getDeclaredField("ownedFile"); owned.setAccessible(true);
            castFile = (File) owned.get(media);
            byte[] payload = Files.readAllBytes(castFile.toPath());
            require(payload.length == 44 + RATE * 4 && Arrays.equals(Arrays.copyOfRange(payload, 44, payload.length),
                    Arrays.copyOfRange(input, 44 + RATE * 4, input.length)), "实际供流文件逐字节仅含所选末轨");
            test.runOnMainSync(session::stop);
            require(!castFile.exists(), "投放停止释放自己的缓存");
            return "CUE_PRESENTATION perTrackWaveforms=132 rangeLabel=true castRateHz=44100 castFrames=" + RATE
                    + " selectedPcmBytes=" + (RATE * 4) + " equal=true earlierTrackExcluded=true";
        } finally {
            test.runOnMainSync(session::stop);
            Files.deleteIfExists(source.toPath());
        }
    }

    private static MusicLibrary.Track track(File source, int number, long start, long end) {
        return new MusicLibrary.Track("cue-present-" + number, Uri.fromFile(source), "分轨 " + number, "", "分轨验收",
                1000, RATE, 16, "audio/wav", null, "", number, 1, false, 0, 0, source.getName(), start, end);
    }

    private static byte[] fixture() {
        int frames = 2 * RATE;
        ByteBuffer out = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + frames * 4);
        out.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short)1).putShort((short)2);
        out.putInt(RATE).putInt(RATE * 4).putShort((short)4).putShort((short)16);
        out.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(frames * 4);
        for (int frame = 0; frame < frames; frame++) {
            short sample = frame < RATE ? 0 : (short)Math.round(256 * Math.sin(2 * Math.PI * frame * 997 / RATE));
            out.putShort(sample).putShort(sample);
        }
        return out.array();
    }

    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
