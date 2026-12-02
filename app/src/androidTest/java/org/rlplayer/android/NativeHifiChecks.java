package org.rlplayer.android;

import android.net.Uri;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

final class NativeHifiChecks {
    private NativeHifiChecks() {}

    static void run(File directory, LocalAudio engine) throws Exception {
        File wav = new File(directory, "check-16.wav");
        Uri source = Uri.fromFile(wav);

        JSONObject volume = new JSONObject().put("volumeDb", -6).put("headroomDb", 3);
        LocalAudio.Rendered gain = engine.render(source, 0, "", volume);
        LocalAudio.Rendered explicitGain = engine.render(source, 44100, "", volume);
        LocalAudio.Rendered explicitTransparent = engine.render(source, 44100, "");
        require(Arrays.equals(Files.readAllBytes(gain.wav.toPath()), Files.readAllBytes(explicitGain.wav.toPath())) &&
                Arrays.equals(Files.readAllBytes(wav.toPath()), Files.readAllBytes(explicitTransparent.wav.toPath())),
                "explicit source rate equals zero-rate gain and raw bypass");
        require(gain.facts.getDouble("appliedVolumeDb") == -9 &&
                gain.facts.getBoolean("clippingMeasured") && gain.facts.getDouble("peakLinear") > 0,
                "gain and headroom through JNI");
        require(!Arrays.equals(Files.readAllBytes(wav.toPath()), Files.readAllBytes(gain.wav.toPath())),
                "processed WAV differs from source");

        JSONArray eq = new JSONArray();
        for (int i = 0; i < 20; i++) {
            eq.put(new JSONObject().put("hz", 100 + i * 550).put("db", 1.5).put("q", 1.2));
        }
        LocalAudio.Rendered twenty = engine.render(source, 0, "", new JSONObject().put("eq", eq));
        require(twenty.facts.getInt("eqBands") == 20, "20 PEQ bands through JSON and JNI");
        eq.put(new JSONObject().put("hz", 1500).put("db", 1).put("q", 1));
        try {
            engine.render(source, 0, "", new JSONObject().put("eq", eq));
            throw new AssertionError("21 bands should fail");
        } catch (IOException expected) {
            require(expected.getMessage().contains("20"), "21 band rejection");
        }

        double[] phase = NativeDsp.supportedPhaseMixValues(44100, 176400, "poly-sinc-long-ip");
        require(Arrays.stream(phase).anyMatch(v -> v == .8), "available .8 phase");
        require(Arrays.stream(phase).noneMatch(v -> v == .2), "unverified .2 phase blocked");
        LocalAudio.Rendered custom = engine.render(source, 176400, "poly-sinc-long-ip",
                new JSONObject().put("phaseMix", .8));
        require(custom.facts.getDouble("phaseMix") == .8, "phase value applied by native engine");

        File high = new File(directory, "labelled-high-rate.wav");
        Files.write(high.toPath(), rewriteRate(Files.readAllBytes(wav.toPath()), 88200));
        require(NativeDsp.supportedPresetNamesForRates(88200, 176400).length == 79,
                "high-source catalog");
        LocalAudio.Rendered up = engine.render(Uri.fromFile(high), 176400, "poly-sinc-tight-lp");
        require(up.facts.getInt("inputRate") == 88200 && up.facts.getInt("outputRate") == 176400,
                "high-source PCM rate pair applied");

        JSONObject precision = new JSONObject().put("outputBits", 24).put("validBits", 12)
                .put("shaper", "auto");
        LocalAudio.Rendered quantized = engine.render(source, 0, "", precision);
        require(quantized.facts.getInt("bits") == 24 && quantized.facts.getInt("validBits") == 12 &&
                quantized.facts.getString("shaper").equals("TPDF"), "automatic low-depth shaper");
        require(!Arrays.asList(NativeDsp.supportedPcmShapers(12)).contains("NS9"),
                "unavailable precision/mode pair");
        byte[] quantizedWav = Files.readAllBytes(quantized.wav.toPath());
        int payloadBytes = ByteBuffer.wrap(quantizedWav).order(ByteOrder.LITTLE_ENDIAN).getInt(40);
        for (int pos = 44; pos < 44 + payloadBytes; pos += 3) {
            require(quantizedWav[pos] == 0 && (quantizedWav[pos + 1] & 0x0F) == 0,
                    "all low 12 bits clear in 24-bit container");
        }

        for (int bits : new int[]{16, 24}) {
            File dsdSource = new File(directory, "check-" + bits + ".wav");
            File dsdFlac = new File(directory, "check-" + bits + ".flac");
            LocalAudio.Rendered dsfWav = engine.renderDsf(Uri.fromFile(dsdSource));
            LocalAudio.Rendered dsfFlac = engine.renderDsf(Uri.fromFile(dsdFlac));
            require(dsfFlac.flacBits == bits && dsfWav.facts.getString("format").equals("DSF") &&
                    dsfWav.facts.getInt("effectiveOrder") == 5 && dsfWav.facts.getInt("overloadCount") == 0,
                    "PCM WAV/FLAC to DSF through public entry point");
            byte[] dsf = Files.readAllBytes(dsfWav.wav.toPath());
            require(dsf[0] == 'D' && dsf[1] == 'S' && dsf[2] == 'D' &&
                    Arrays.equals(dsf, Files.readAllBytes(dsfFlac.wav.toPath())),
                    "same PCM produces the same DSF byte stream on the device");
            File saved = new File(directory, "saved-" + bits + ".dsf");
            engine.export(dsfWav.wav, Uri.fromFile(saved));
            require(Arrays.equals(dsf, Files.readAllBytes(saved.toPath())), "DSF saved byte-for-byte");
            Uri dsfUri = Uri.fromFile(saved);
            LocalAudio.DsdSource dsd = engine.sourceDsd(dsfUri);
            require(dsd != null && dsd.level == 64 && dsd.format.equals("DSF") &&
                    dsd.pcmRate == dsd.dsdRate / 16 && engine.sourceRate(dsfUri) == dsd.pcmRate,
                    "DSF original MHz and base PCM rate are distinct");
            LocalAudio.Rendered decodedDsd = engine.render(dsfUri, 0, "");
            require(decodedDsd.facts.getInt("bits") == 32 &&
                    decodedDsd.facts.getInt("outputRate") == dsd.pcmRate &&
                    decodedDsd.facts.getInt("sourceDsdRate") == dsd.dsdRate &&
                    decodedDsd.facts.getString("sourceFormat").equals("DSF"), "native DSF→PCM WAV");
            try {
                engine.renderDsf(dsfUri);
                throw new AssertionError("DSF should not pass the PCM-to-DSF entry");
            } catch (IOException expected) {
                require(expected.getMessage().contains("PCM"), "DSF-to-DSF request explicitly rejected");
            }
        }

        File cancelled = new File(directory, "cancelled.wav");
        Files.createFile(cancelled.toPath());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try (ParcelFileDescriptor in = ParcelFileDescriptor.open(wav, ParcelFileDescriptor.MODE_READ_ONLY);
                 ParcelFileDescriptor out = ParcelFileDescriptor.open(cancelled, ParcelFileDescriptor.MODE_READ_WRITE)) {
                Thread.currentThread().interrupt();
                try {
                    NativeDsp.renderWav(in.getFd(), out.getFd(), 176400, "poly-sinc-tight-lp");
                    throw new AssertionError("interrupted JNI render completed");
                } catch (InterruptedIOException expected) {
                    require(Thread.currentThread().isInterrupted(), "JNI preserves interrupt flag");
                }
            } catch (Throwable ex) {
                failure.set(ex);
            }
        }, "DSP-JNI-interruption-check");
        worker.start();
        worker.join(10_000);
        require(!worker.isAlive() && failure.get() == null && cancelled.length() == 0,
                "interrupted JNI render writes no data, " + failure.get());
    }

    private static byte[] rewriteRate(byte[] wav, int rate) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        for (int index = 12; index + 16 <= wav.length; ) {
            int size = buffer.getInt(index + 4);
            if (size < 0 || size > wav.length - index - 8) break;
            if (buffer.getInt(index) == 0x20746d66 && size >= 16) {
                buffer.putInt(index + 12, rate);
                buffer.putInt(index + 16, rate * Short.toUnsignedInt(buffer.getShort(index + 20)));
                return wav;
            }
            index += 8 + size + (size & 1);
        }
        throw new IOException("Fixture has no valid format chunk");
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
