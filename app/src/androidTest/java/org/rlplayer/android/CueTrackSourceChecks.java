package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;

final class CueTrackSourceChecks {
    static String dsf(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        File scratch = Files.createTempDirectory(app.getCacheDir().toPath(), "cue-dsf-check-").toFile();
        LocalAudio audio = new LocalAudio(app.getContentResolver(), app.getCacheDir());
        final int rate = 44100, multiple = 64, blockBytes = 4096;
        final int segmentFrames = 36 * rate / 75;
        LocalAudio.Rendered fromCue = null, reference = null;
        try {
            File original = new File(scratch, "album.wav");
            File independent = new File(scratch, "second-track.wav");
            writeToneWave(original, rate, segmentFrames, new int[]{313, 997, 2339});
            writeToneWave(independent, rate, segmentFrames, new int[]{997});
            File clip = File.createTempFile("cue-dsf-segment-", ".wav", scratch);
            // Same slice, offline render, and file-copy operations as the Studio export.
            require(CueTrackSource.writeWave(app, track(original, 36, 72), clip) == rate,
                    "CUE slice retains 44.1 kHz");
            org.json.JSONObject effects = new org.json.JSONObject();
            fromCue = audio.renderDsd(Uri.fromFile(clip), multiple, effects);
            reference = audio.renderDsd(Uri.fromFile(independent), multiple, effects);
            org.json.JSONObject facts = fromCue.facts;
            long samples = facts.getLong("outputFrames");
            long firTail = samples - (long) segmentFrames * multiple;
            require(facts.getBoolean("ok") && "DSF".equals(facts.getString("format"))
                            && facts.getInt("dsdLevel") == multiple && facts.getInt("dsdRate") == rate * multiple
                            && facts.getInt("inputBits") == 16 && facts.getInt("channels") == 2
                            && facts.getInt("inputRate") == rate && facts.getLong("inputFrames") == segmentFrames
                            && facts.getInt("overloadCount") == 0 && facts.getDouble("peakLinear") > 0
                            && firTail >= 0 && firTail < (long) segmentFrames * multiple,
                    "DSD64 report includes only the selected input frames and FIR tail: " + facts);
            File saved = new File(scratch, "saved.dsf");
            audio.export(fromCue.wav, Uri.fromFile(saved));
            try (RandomAccessFile file = new RandomAccessFile(saved, "r")) {
                require(file.readInt() == 0x44534420 && le64(file) == 28 && le64(file) == file.length()
                                && le64(file) == 0 && file.readInt() == 0x666d7420 && le64(file) == 52,
                        "DSF header, declared file size, metadata offset and format chunk");
                require(le32(file) == 1 && le32(file) == 0 && le32(file) == 2 && le32(file) == 2
                                && le32(file) == rate * multiple && le32(file) == 1 && le64(file) == samples
                                && le32(file) == blockBytes && le32(file) == 0 && file.readInt() == 0x64617461,
                        "DSF stereo bit order, sample rate, per-channel valid bit count and data tag");
                long blocks = (samples + blockBytes * 8L - 1) / (blockBytes * 8L);
                long payload = blocks * blockBytes * 2;
                require(le64(file) == 12 + payload && file.length() == 92 + payload
                                && facts.getLong("fileBytes") == file.length(),
                        "DSF data chunk has exactly the required planar blocks");
                int usedBits = (int) (samples % (blockBytes * 8L));
                if (usedBits != 0) {
                    for (int channel = 0; channel < 2; channel++) {
                        long start = 92 + ((blocks - 1) * 2 + channel) * blockBytes;
                        file.seek(start + usedBits / 8);
                        if ((usedBits & 7) != 0)
                            require((file.readUnsignedByte() >>> (usedBits & 7)) == 0, "unused final sample bits are zero");
                        while (file.getFilePointer() < start + blockBytes)
                            require(file.readUnsignedByte() == 0, "DSF block padding is zero");
                    }
                }
            }
            require(Arrays.equals(Files.readAllBytes(saved.toPath()), Files.readAllBytes(reference.wav.toPath())),
                    "complete exported DSF header and bits equal the standalone middle track");
            return "CUE_DSF_PASS inputFrames=" + segmentFrames + " dsdRate=" + rate * multiple
                    + " validBitsPerChannel=" + samples + " firTailBits=" + firTail
                    + " fileBytes=" + saved.length() + " standaloneByteExact=true";
        } finally {
            if (fromCue != null) fromCue.wav.delete();
            if (reference != null) reference.wav.delete();
            File[] files = scratch.listFiles();
            if (files != null) for (File file : files) file.delete();
            scratch.delete();
        }
    }

    private static int le32(RandomAccessFile file) throws IOException {
        return Integer.reverseBytes(file.readInt());
    }

    private static long le64(RandomAccessFile file) throws IOException {
        return Long.reverseBytes(file.readLong());
    }

    private static void writeToneWave(File file, int rate, int segmentFrames, int[] frequencies) throws IOException {
        int frames = segmentFrames * frequencies.length;
        ByteBuffer wav = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(wav.capacity() - 8).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(rate).putInt(rate * 4)
                .putShort((short) 4).putShort((short) 16).putInt(0x61746164).putInt(frames * 4);
        for (int frequency : frequencies) {
            for (int frame = 0; frame < segmentFrames; frame++) {
                double t = 2 * StrictMath.PI * frame / rate;
                wav.putShort((short) Math.round(1100 * StrictMath.sin(t * frequency)));
                wav.putShort((short) Math.round(750 * StrictMath.sin(t * (frequency + 502))));
            }
        }
        Files.write(file.toPath(), wav.array());
    }

    static String run(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        File scratch = Files.createTempDirectory(app.getCacheDir().toPath(), "cue-export-check-").toFile();
        try {
            for (int bits : new int[]{16, 24, 32}) {
                File original = new File(scratch, "source-" + bits + ".wav");
                writeWav(original, bits);
                checkSegment(app, original, original, 7, 63);
                checkSegment(app, original, original, 63, -1);
            }
            File flac = new File(scratch, "source.flac");
            try (InputStream asset = test.getContext().getAssets().open("cold-seek-24.flac")) {
                Files.copy(asset, flac.toPath());
            }
            File decoded = new File(scratch, "whole.wav");
            Files.createFile(decoded.toPath());
            require(FlacPcm.decode(flac, decoded) == 24, "trusted 24-bit full FLAC decode");
            checkSegment(app, flac, decoded, 11, 124);
            checkSegment(app, flac, decoded, 124, -1);
            compareWaveform(app, flac, decoded, 11, 124);
            compareWaveform(app, flac, decoded, 124, -1);

            File sentinel = new File(scratch, "unowned.wav");
            byte[] original = {1, 2, 3, 4};
            Files.write(sentinel.toPath(), original);
            try {
                CueTrackSource.writeWave(app, track(flac, 0, 15), sentinel);
                throw new AssertionError("overwrote an existing output");
            } catch (IOException protectedOutput) {
                require(Arrays.equals(original, Files.readAllBytes(sentinel.toPath())), "nonempty output protected");
            }
            LocalAudio audio = new LocalAudio(app.getContentResolver(), app.getCacheDir());
            Thread.currentThread().interrupt();
            try {
                CueTrackSource.render(app, audio, track(flac, 0, 15));
                throw new AssertionError("ignored preexisting cancellation");
            } catch (InterruptedIOException cancelled) {
                require(Thread.currentThread().isInterrupted(), "cancellation flag retained");
            } finally { Thread.interrupted(); }
            return "CUE_SOURCE_PASS WAV16/24/32 exact start/end and EOF bytes, FLAC24 exact slices, sparse peaks, output guard, cancellation";
        } finally {
            File[] files = scratch.listFiles();
            if (files != null) for (File file : files) file.delete();
            scratch.delete();
        }
    }

    private static void checkSegment(Context app, File source, File reference, long start75, long end75) throws Exception {
        try (RandomAccessFile full = new RandomAccessFile(reference, "r")) {
            PcmTrackOutput.Wave original = PcmTrackOutput.Wave.read(full);
            MusicLibrary.Track selected = track(source, start75, end75);
            File rendered = File.createTempFile("cue-output-", ".wav", source.getParentFile());
            try {
                require(CueTrackSource.writeWave(app, selected, rendered) == original.rate, "export retains source rate");
                long start = start75 * original.rate / 75, end = end75 < 0 ? original.frames : end75 * original.rate / 75;
                try (RandomAccessFile slice = new RandomAccessFile(rendered, "r")) {
                    PcmTrackOutput.Wave out = PcmTrackOutput.Wave.read(slice);
                    require(out.frames == end - start && out.rate == original.rate && out.bits == original.bits
                            && out.channels == original.channels, "export exact frame count and format");
                    full.seek(original.offset + start * original.frameBytes);
                    slice.seek(out.offset);
                    long remaining = out.frames * out.frameBytes;
                    byte[] expected = new byte[8192], obtained = new byte[8192];
                    while (remaining > 0) {
                        int count = (int) Math.min(remaining, expected.length);
                        full.readFully(expected, 0, count);
                        slice.readFully(obtained, 0, count);
                        require(Arrays.equals(expected, obtained), "slice preserves each signed little-endian sample");
                        remaining -= count;
                    }
                }
            } finally { rendered.delete(); }
        }
    }

    private static void compareWaveform(Context app, File source, File reference, long start75, long end75) throws Exception {
        int columns = 37;
        float[] actual = CueTrackSource.waveform(app, track(source, start75, end75), columns);
        require(actual.length == columns, "one peak per display column");
        try (RandomAccessFile file = new RandomAccessFile(reference, "r")) {
            PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.read(file);
            long start = start75 * wave.rate / 75;
            long end = end75 < 0 ? wave.frames : end75 * wave.rate / 75;
            long length = end - start;
            for (int column = 0; column < columns; column++) {
                long left = start + length * column / columns;
                long right = start + length * (column + 1) / columns;
                long count = Math.min(128, Math.max(1, right - left));
                long centerStart = left + Math.max(0, right - left - count) / 2;
                file.seek(wave.offset + centerStart * wave.frameBytes);
                int peak = 0;
                for (long i = 0; i < count * wave.channels; i++) {
                    int sample = file.readUnsignedByte() | (file.readUnsignedByte() << 8) | (file.readByte() << 16);
                    peak = Math.max(peak, Math.abs(sample));
                }
                require(Float.isFinite(actual[column]) && Math.abs(actual[column] - peak / 8388608f) < 1e-6f,
                        "sparse FLAC offset and 24-bit scaling match original PCM at column " + column);
            }
        }
    }

    private static MusicLibrary.Track track(File source, long first, long end) {
        return new MusicLibrary.Track("cue-export-check", Uri.fromFile(source), "测试分轨", "", "", 0, 0, 0,
                source.getName().endsWith(".flac") ? "audio/flac" : "audio/wav", null, "", 0, 0, false, 0, 0,
                source.getName(), first, end);
    }

    private static void writeWav(File file, int bits) throws IOException {
        int channels = 2, rate = 48000, frames = 52013, sampleBytes = bits / 8, frameBytes = sampleBytes * channels;
        ByteBuffer data = ByteBuffer.allocate(44 + frames * frameBytes).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x46464952).putInt(data.capacity() - 8).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short) 1).putShort((short) channels).putInt(rate).putInt(rate * frameBytes)
                .putShort((short) frameBytes).putShort((short) bits).putInt(0x61746164).putInt(frames * frameBytes);
        int value = 0x179ab734;
        for (int i = 0; i < frames * channels; i++) {
            value = value * 1664525 + 1013904223;
            for (int byteIndex = 0; byteIndex < sampleBytes; byteIndex++) data.put((byte) (value >>> (byteIndex * 8)));
        }
        Files.write(file.toPath(), data.array());
    }

    private static void require(boolean yes, String detail) {
        if (!yes) throw new AssertionError(detail);
    }
}
