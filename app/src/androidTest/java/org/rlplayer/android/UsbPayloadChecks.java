package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

final class UsbPayloadChecks {
    private static final int RATE = 44100, REPEATS = 64, CHANNELS = 2;

    static String run(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        File work = Files.createTempDirectory(target.getCacheDir().toPath(), "usb-payload-check-").toFile();
        try {
            LocalAudio local = new LocalAudio(target.getContentResolver(), work);
            StringBuilder report = new StringBuilder("USB_PAYLOAD_0DB signed little-endian packed PCM, interleaved L/R");
            for (int bits : new int[]{16, 24, 32}) {
                File wave = new File(work, "source-" + bits + ".wav");
                writeWav(wave, bits);
                validateSource(local, wave, "WAV", bits, report);
                if (bits < 32) {
                    File flac = new File(work, "source-" + bits + ".flac");
                    try (InputStream asset = test.getContext().getAssets().open("usb-extrema" + bits + ".flac")) {
                        Files.copy(asset, flac.toPath());
                    }
                    validateSource(local, flac, "FLAC", bits, report);
                }
            }
            try {
                PcmTrackOutput.prepareUsbPayload(new byte[12], 11, CHANNELS, 24, 1f);
                throw new AssertionError("USB payload accepted a partial stereo frame");
            } catch (IllegalArgumentException expected) {
                report.append("\nUSB_PAYLOAD_EDGE partialFrameRejected=true");
            }
            return report.append("\nBoundary: bytes at USB transport input. DAC hardware is unverified.").toString();
        } finally {
            File[] files = work.listFiles();
            if (files != null) for (File file : files) file.delete();
            work.delete();
        }
    }

    private static void validateSource(LocalAudio decoder, File file, String kind, int inputBits, StringBuilder report) throws Exception {
        for (int outputBits : new int[]{16, 24, 32}) {
            if (outputBits < inputBits) continue;
            JSONObject options = new JSONObject().put("dither", "none").put("noiseShaping", "none");
            LocalAudio.Rendered monitor = decoder.renderStreaming(Uri.fromFile(file), 0, "", options, 0, ignored -> { }, 0,
                    (rate, channels, preferredBits, sourceRate, dsd) -> {
                        require(rate == RATE && sourceRate == RATE && channels == CHANNELS && preferredBits == inputBits && dsd == 0,
                                "real source clock and precision negotiation");
                        return new int[]{rate, outputBits};
                    });
            try {
                require(monitor.facts.getInt("targetRate") == RATE && monitor.facts.getInt("monitorRate") == RATE
                        && monitor.facts.getInt("engineBits") == inputBits && monitor.facts.getInt("monitorBits") == outputBits
                        && monitor.facts.getInt("validBits") == inputBits && monitor.facts.getInt("eqBands") == 0
                        && "none".equals(monitor.facts.getString("dither")) && "none".equals(monitor.facts.getString("noiseShaping"))
                        && !monitor.facts.getBoolean("monitorAntiAliased")
                        && monitor.facts.getBoolean("monitorZeroPadded") == (outputBits > inputBits),
                        "native monitor is source-rate PCM with no EQ or dither and reports exact padding");
                byte[] expected = expected(inputBits, outputBits), payload = new byte[expected.length];
                try (RandomAccessFile reader = new RandomAccessFile(monitor.wav, "r")) {
                    PcmTrackOutput.Wave format = PcmTrackOutput.Wave.read(reader);
                    require(format.rate == RATE && format.channels == CHANNELS && format.bits == outputBits
                            && format.frames * format.frameBytes == expected.length, "actual monitor format");
                    reader.seek(format.offset);
                    reader.readFully(payload);
                }
                byte[] raw = payload.clone();
                PcmTrackOutput.prepareUsbPayload(payload, payload.length, CHANNELS, outputBits, 1f);
                require(Arrays.equals(raw, payload), "0 dB output worker leaves all bytes unchanged");
                require(Arrays.equals(expected, payload), kind + " " + inputBits + "→" + outputBits
                        + " channel order and signed extrema differ");
                PcmTrackOutput.prepareUsbPayload(raw, raw.length, CHANNELS, outputBits, .5f);
                int width = outputBits / 8;
                require(signed(raw, 0, width) == -(1L << (outputBits - 2))
                        && signed(raw, width, width) == Math.round(signed(payload, width, width) / 2.0)
                        && signed(raw, 2 * width, width) == 0, "gain path sign extension of both channels and zero");
                report.append("\nUSB_PAYLOAD_CASE ").append(kind).append(' ').append(inputBits).append("→").append(outputBits)
                        .append(" exactSamples=").append(payload.length / width)
                        .append(" sha256=").append(sha(payload));
            } finally {
                monitor.wav.delete();
            }
        }
    }

    private static byte[] expected(int from, int to) {
        int width = to / 8;
        long lowest = -(1L << (from - 1)), highest = (1L << (from - 1)) - 1;
        long[] interleaved = {lowest, highest, 0, -1, 1, 0, highest, lowest,
                lowest + 1, highest - 1, highest / 7, -(highest / 11)};
        byte[] packed = new byte[REPEATS * interleaved.length * width];
        int at = 0;
        for (int block = 0; block < REPEATS; block++) for (long sample : interleaved) {
            long aligned = sample * (1L << (to - from));
            for (int i = 0; i < width; i++) packed[at++] = (byte) (aligned >>> (8 * i));
        }
        return packed;
    }

    private static long signed(byte[] data, int offset, int width) {
        long raw = 0;
        for (int i = 0; i < width; i++) raw |= (long) (data[offset + i] & 255) << (8 * i);
        int shift = 64 - 8 * width;
        return raw << shift >> shift;
    }

    private static void writeWav(File wave, int bits) throws Exception {
        byte[] data = expected(bits, bits);
        int frameBytes = CHANNELS * bits / 8;
        ByteBuffer bytes = ByteBuffer.allocate(44 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(new byte[]{'R','I','F','F'}).putInt(36 + data.length)
                .put(new byte[]{'W','A','V','E','f','m','t',' '}).putInt(16).putShort((short) 1)
                .putShort((short) CHANNELS).putInt(RATE).putInt(RATE * frameBytes)
                .putShort((short) frameBytes).putShort((short) bits)
                .put(new byte[]{'d','a','t','a'}).putInt(data.length).put(data);
        Files.write(wave.toPath(), bytes.array());
    }

    private static String sha(byte[] payload) throws Exception {
        StringBuilder text = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(payload)) {
            text.append(String.format(Locale.ROOT, "%02x", Byte.toUnsignedInt(value)));
        }
        return text.toString();
    }

    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
}

