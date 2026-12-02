package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;

final class FloatWaveChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        File source = File.createTempFile("ieee-input-", ".wav", context.getCacheDir());
        try {
            double threshold = .5 + 0x1.0p-16;
            fixture(source, true, 64, 1, false, threshold - 0x1.0p-36, threshold + 0x1.0p-36);
            LocalAudio.Rendered narrow = audio.renderStreaming(Uri.fromFile(source), 0, "", new JSONObject(), 0,
                    ignored -> {}, 0, (rate, channels, bits, sourceRate, dsd) -> new int[]{44100, 16});
            try (RandomAccessFile pcm = new RandomAccessFile(narrow.wav, "r")) {
                PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.read(pcm);
                pcm.seek(wave.offset);
                require(wave.bits == 16 && wave.frames == 2 && Short.reverseBytes(pcm.readShort()) == 16384
                        && Short.reverseBytes(pcm.readShort()) == 16385, "float64 流式到 int16 只量化一次");
                facts(narrow.facts, "ieee_float64");
            } finally { Files.deleteIfExists(narrow.wav.toPath()); }

            fixture(source, false, 32, 1, false, 1.5, -1.5, 0x1.0p-30);
            LocalAudio.Rendered attenuated = audio.renderStreaming(Uri.fromFile(source), 0, "",
                    new JSONObject().put("headroomDb", 6.020599913279624), 0,
                    ignored -> {}, 0, (rate, channels, bits, sourceRate, dsd) -> new int[]{44100, 32});
            try (RandomAccessFile pcm = new RandomAccessFile(attenuated.wav, "r")) {
                PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.read(pcm);
                pcm.seek(wave.offset);
                require(Integer.reverseBytes(pcm.readInt()) == 1610612736 &&
                        Integer.reverseBytes(pcm.readInt()) == -1610612736 &&
                        Integer.reverseBytes(pcm.readInt()) == 1, "float32 超幅和低电平到整数出口前保留");
                facts(attenuated.facts, "ieee_float32");
            } finally { Files.deleteIfExists(attenuated.wav.toPath()); }

            fixture(source, true, 64, 1, true, .5);
            reject(audio, source);
            fixture(source, false, 64, 3, false, 0, 0, 0);
            reject(audio, source);
            return "FLOAT_WAVE_EXTENSIBLE FP64→16-bit [16384,16385]; FP32 ±1.5→±0.75; "
                    + "32-bit output retains -180.6 dBFS after attenuation; bad GUID/multichannel rejected";
        } finally { Files.deleteIfExists(source.toPath()); }
    }

    private static void reject(LocalAudio audio, File source) throws Exception {
        LocalAudio.Rendered invalid = null;
        try {
            invalid = audio.render(Uri.fromFile(source), 0, "", new JSONObject());
        } catch (IOException | IllegalArgumentException expected) {
            return;
        } finally {
            if (invalid != null) Files.deleteIfExists(invalid.wav.toPath());
        }
        throw new AssertionError("无效浮点 WAV 不应输出 PCM");
    }

    private static void facts(JSONObject facts, String format) {
        require(format.equals(facts.optString("inputSampleFormat")) &&
                "float64".equals(facts.optString("dspSampleFormat")) &&
                facts.optInt("integerQuantizationStages", -1) == 1, "原生浮点信号链事实");
    }

    private static void fixture(File file, boolean extensible, int bits, int channels, boolean invalidGuid,
                                double... samples) throws IOException {
        int formatBytes = extensible ? 40 : 16;
        int stride = channels * bits / 8;
        int payload = samples.length * bits / 8;
        ByteBuffer bytes = ByteBuffer.allocate(12 + 8 + formatBytes + 8 + payload).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(new byte[]{'R','I','F','F'}).putInt(bytes.capacity() - 8).put(new byte[]{'W','A','V','E'});
        bytes.put(new byte[]{'f','m','t',' '}).putInt(formatBytes).putShort((short) (extensible ? 0xfffe : 3))
                .putShort((short) channels).putInt(44100).putInt(44100 * stride)
                .putShort((short) stride).putShort((short) bits);
        if (extensible) {
            bytes.putShort((short) 22).putShort((short) bits).putInt(0);
            bytes.put(new byte[]{3, 0, 0, 0, 0, 0, 0x10, 0, (byte) 0x80, 0, 0, (byte) 0xaa, 0, 0x38,
                    (byte) 0x9b, (byte) (invalidGuid ? 0x70 : 0x71)});
        }
        bytes.put(new byte[]{'d','a','t','a'}).putInt(payload);
        for (double sample : samples) {
            if (bits == 64) bytes.putDouble(sample);
            else bytes.putFloat((float) sample);
        }
        Files.write(file.toPath(), bytes.array());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private FloatWaveChecks() {}
}
