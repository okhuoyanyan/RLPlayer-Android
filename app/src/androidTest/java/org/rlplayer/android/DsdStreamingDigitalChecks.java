package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;

final class DsdStreamingDigitalChecks {
    static String run(Instrumentation test, Bundle args, Uri source, LocalAudio.DsdSource dsf,
                      int level, boolean compare) throws Exception {
        Context app = test.getTargetContext();
        int family = dsf.dsdRate / 64;
        int rate = Integer.parseInt(args.getString("dsd_stream_monitor_rate", Integer.toString(dsf.pcmRate)));
        int bits = 32;
        DsdStreamingChecks.require(rate >= family && rate <= family * 16 && rate % family == 0
                        && (family * 16) % rate == 0,
                "choose a same-family monitor rate: " + family + " / " + (family * 2) + " / " + (family * 4)
                        + " / " + (family * 8) + " / " + (family * 16));
        String backend = args.getString("dsd_stream_backend", "cpu");
        DsdStreamingChecks.require("cpu".equals(backend) || "adreno".equals(backend)
                || "adreno-source".equals(backend) || "adreno-monitor".equals(backend),
                "producer backend cpu/adreno/adreno-source/adreno-monitor");
        String execution = args.getString("dsd_stream_execution", "reference");
        DsdStreamingChecks.require("auto".equals(execution) || "reference".equals(execution) || "transposed".equals(execution),
                "producer execution auto/reference/transposed");
        long expectedFrames = (Math.multiplyExact(dsf.frames, (long) rate) + dsf.dsdRate - 1) / dsf.dsdRate;
        long bytes = Math.multiplyExact(expectedFrames, 8L) + 44;
        DsdStreamingChecks.require(bytes < LocalAudio.MAX_RIFF_BYTES && bytes <= app.getCacheDir().getUsableSpace(),
                "adequate private PCM cache space");
        File result = File.createTempFile("dsd-stream-producer-", ".wav", app.getCacheDir());
        LocalAudio.Rendered offlineDsd = null, reference = null;
        try {
            long start = SystemClock.elapsedRealtime();
            long[] firstBlock = { -1 }, previous = { 0 }, firstNonZero = { -1 }, nextReport = { start };
            JSONObject facts;
            try (ParcelFileDescriptor in = app.getContentResolver().openFileDescriptor(source, "r");
                 ParcelFileDescriptor out = ParcelFileDescriptor.open(result, ParcelFileDescriptor.MODE_READ_WRITE);
                 RandomAccessFile pcm = new RandomAccessFile(result, "r")) {
                DsdStreamingChecks.require(in != null, "opened the authorized source FD");
                facts = new JSONObject(NativeDsdStream.renderWithSdm(in.getFd(), out.getFd(), level, rate, bits, "", "", backend, execution, frames -> {
                    DsdStreamingChecks.require(frames > previous[0], "published PCM frames monotonically");
                    long now = SystemClock.elapsedRealtime();
                    if (firstBlock[0] < 0) firstBlock[0] = now - start;
                    if (firstNonZero[0] < 0) {
                        try { firstNonZero[0] = firstNonzeroFrame(pcm, previous[0], frames, 8); }
                        catch (IOException incomplete) { throw new IllegalStateException("published PCM was not readable", incomplete); }
                    }
                    previous[0] = frames;
                    if (now >= nextReport[0]) {
                        nextReport[0] = now + 1000;
                        DsdStreamingChecks.emit(test, "DSD_STREAM_PRODUCER requested=" + backend + " wallMs="
                                + (now - start) + " pcmFrames=" + frames + " firstNonzeroFrame=" + firstNonZero[0]);
                    }
                }, json -> DsdStreamingChecks.require(json != null && !json.isEmpty(), "reported initial stream facts")));
            }
            long elapsed = Math.max(1, SystemClock.elapsedRealtime() - start);
            try (RandomAccessFile file = new RandomAccessFile(result, "r")) {
                PcmTrackOutput.Wave pcm = PcmTrackOutput.Wave.read(file);
                DsdStreamingChecks.require(pcm.rate == rate && pcm.channels == 2 && pcm.bits == bits && pcm.offset == 44
                        && pcm.frames == previous[0] && Math.abs(pcm.frames - expectedFrames) <= 1,
                        "exact declared and published PCM length including final block");
            }
            long readAtFirstPcm = facts.optLong("firstOutputSourceDsdFrames");
            DsdStreamingChecks.require(firstBlock[0] >= 0 && firstNonZero[0] >= 0 && facts.optBoolean("ok")
                    && readAtFirstPcm > 0 && readAtFirstPcm < dsf.frames
                    && facts.optLong("generatedDsdFrames") == Math.multiplyExact(dsf.frames, level / 64),
                    "producer published non-silent PCM before consuming the source and generated the full DSD payload");
            String summary = String.format(Locale.ROOT,
                    "DSD_STREAM_PRODUCER_RESULT requested=%s monitorHz=%d monitorBits=%d frames=%d elapsedMs=%d firstPcmMs=%d firstNonzeroFrame=%d realtimeX=%.3f facts=%s",
                    backend, rate, bits, previous[0], elapsed, firstBlock[0], firstNonZero[0],
                    1000.0 * previous[0] / rate / elapsed, facts)
                    + " " + DsdStreamingChecks.stages(facts, "final");
            if (!compare) return summary;

            long seconds = dsf.frames / dsf.dsdRate;
            DsdStreamingChecks.require(seconds <= 30, "digital offline comparison uses up to 30 seconds");
            LocalAudio audio = new LocalAudio(app.getContentResolver(), app.getCacheDir());
            offlineDsd = audio.renderDsd(source, level, new JSONObject());
            reference = audio.monitorConvertedDsd(offlineDsd, plan -> {}, (requested, channels, depth, sourceFamily, multiple) ->
                    new int[]{rate, bits});
            boolean knownStereoTone = args.getString("dsd_stream_uri", "").isEmpty()
                    && args.getString("dsd_stream_document", "").isEmpty();
            String quality = summary + "\n" + compare(result, reference.wav, rate)
                    + (knownStereoTone ? "\n" + tones(result, reference.wav, rate) : "");
            if ("1".equals(args.getString("dsd_stream_verify_ring")))
                quality += "\n" + verifyRing(app, source, result, level, rate, backend, execution, expectedFrames);
            return quality;
        } finally {
            if (reference != null) reference.wav.delete();
            if (offlineDsd != null) offlineDsd.wav.delete();
            result.delete();
        }
    }

    private static String verifyRing(Context app, Uri source, File standalone, int level, int rate,
                                     String backend, String execution, long expectedFrames) throws Exception {
        int frameBytes = 8, capacity = rate / 2;
        File ring = File.createTempFile("dsd-stream-verify-ring-", ".wav", app.getCacheDir());
        long[] consumed = {0, 0};
        try (ParcelFileDescriptor in = app.getContentResolver().openFileDescriptor(source, "r");
             ParcelFileDescriptor out = ParcelFileDescriptor.open(ring, ParcelFileDescriptor.MODE_READ_WRITE);
             RandomAccessFile measured = new RandomAccessFile(ring, "r");
             RandomAccessFile expected = new RandomAccessFile(standalone, "r")) {
            DsdStreamingChecks.require(in != null, "opened reference source");
            byte[] actualBytes = new byte[8192 * frameBytes], expectedBytes = new byte[actualBytes.length];
            expected.seek(44);
            JSONObject facts = new JSONObject(NativeDsdStream.renderRing(in.getFd(), out.getFd(), level, rate, 32,
                    "", "", backend, execution, 0, capacity,
                    end -> DsdStreamingChecks.require(end - consumed[0] <= capacity, "producer respected bounded ring"),
                    end -> {
                        DsdStreamingChecks.require(end > consumed[0], "ring publish monotonic");
                        try {
                            while (consumed[0] < end) {
                                long slot = consumed[0] % capacity;
                                int frames = (int) Math.min(8192, Math.min(capacity - slot, end - consumed[0]));
                                int count = frames * frameBytes;
                                measured.seek(44 + slot * frameBytes);
                                measured.readFully(actualBytes, 0, count);
                                expected.readFully(expectedBytes, 0, count);
                                int mismatch = 0;
                                while (mismatch < count && actualBytes[mismatch] == expectedBytes[mismatch]) mismatch++;
                                DsdStreamingChecks.require(mismatch == count,
                                        "ring payload differs at frame " + (consumed[0] + mismatch / frameBytes));
                                consumed[0] += frames;
                            }
                            consumed[1]++;
                        } catch (IOException failure) { throw new IllegalStateException(failure); }
                    }, json -> {}));
            DsdStreamingChecks.require(facts.optBoolean("ok") && Math.abs(consumed[0] - expectedFrames) <= 1
                    && measured.length() <= 44L + capacity * frameBytes && consumed[0] > capacity * 4L,
                    "ring PCM byte equality across multiple wraps and final partial block");
            return "DSD_STREAM_RING_EXACT frames=" + consumed[0] + " callbacks=" + consumed[1]
                    + " ringWraps=" + consumed[0] / capacity + " bytes=" + measured.length();
        } finally {
            ring.delete();
        }
    }

    static long firstNonzeroFrame(RandomAccessFile pcm, long start, long end, int frameBytes) throws IOException {
        pcm.seek(44 + start * frameBytes);
        byte[] data = new byte[1024 * frameBytes];
        while (start < end) {
            int frames = (int) Math.min(1024, end - start);
            int bytes = frames * frameBytes;
            pcm.readFully(data, 0, bytes);
            for (int index = 0; index < bytes; index++) if (data[index] != 0) return start + index / frameBytes;
            start += frames;
        }
        return -1;
    }

    private static String compare(File actual, File baseline, int rate) throws IOException {
        try (RandomAccessFile left = new RandomAccessFile(actual, "r");
             RandomAccessFile right = new RandomAccessFile(baseline, "r")) {
            PcmTrackOutput.Wave live = PcmTrackOutput.Wave.read(left);
            PcmTrackOutput.Wave offline = PcmTrackOutput.Wave.read(right);
            DsdStreamingChecks.require(live.rate == rate && offline.rate == rate && live.bits == 32
                    && offline.bits == 32 && live.channels == 2 && offline.channels == 2, "comparison formats match");
            long frames = Math.min(live.frames, offline.frames);
            DsdStreamingChecks.require(Math.abs(live.frames - offline.frames) <= 1, "comparison lengths match");
            left.seek(live.offset); right.seek(offline.offset);
            long differentFrames = 0;
            double[] power = new double[2], otherPower = new double[2], delta = new double[2], cross = new double[2];
            byte[] a = new byte[8192 * 8], b = new byte[a.length];
            for (long at = 0; at < frames;) {
                int count = (int) Math.min(8192, frames - at);
                left.readFully(a, 0, count * 8);
                right.readFully(b, 0, count * 8);
                for (int f = 0; f < count; f++) {
                    boolean different = false;
                    for (int channel = 0; channel < 2; channel++) {
                        int index = 8 * f + 4 * channel;
                        int av = le32(a, index), bv = le32(b, index);
                        different |= av != bv;
                        double x = av / 2147483648.0, y = bv / 2147483648.0;
                        power[channel] += x * x;
                        otherPower[channel] += y * y;
                        delta[channel] += (x-y) * (x-y);
                        cross[channel] += x * y;
                    }
                    if (different) differentFrames++;
                }
                at += count;
            }
            DsdStreamingChecks.require(power[0] > 0 && power[1] > 0 && otherPower[0] > 0 && otherPower[1] > 0,
                    "both measured streams contain signal on both channels");
            return String.format(Locale.ROOT,
                    "DSD_STREAM_DIGITAL_OFFLINE frames=%d unequalFrames=%d correlationL=%.8f correlationR=%.8f errorDbL=%.2f errorDbR=%.2f levelDeltaDbL=%.2f levelDeltaDbR=%.2f",
                    frames, differentFrames, cross[0] / Math.sqrt(power[0] * otherPower[0]),
                    cross[1] / Math.sqrt(power[1] * otherPower[1]), db(delta[0] / otherPower[0]),
                    db(delta[1] / otherPower[1]), db(power[0] / otherPower[0]), db(power[1] / otherPower[1]));
        }
    }

    private static String tones(File live, File baseline, int rate) throws IOException {
        double[][] streaming = toneWindows(live, rate);
        double[][] reference = toneWindows(baseline, rate);
        DsdStreamingChecks.require(streaming.length == reference.length && streaming.length >= 4,
                "multiple independent one-second digital comparison windows");
        double[] phaseOrigin = new double[2], maxPhaseDrift = new double[2], minIsolation = {200, 200};
        double[] minGain = {200, 200}, maxGain = {-200, -200};
        for (int i = 0; i < streaming.length; i++) {
            for (int channel = 0; channel < 2; channel++) {
                int at = channel * 4;
                double[] a = streaming[i], b = reference[i];
                double phase = Math.atan2(a[at+1], a[at]) - Math.atan2(b[at+1], b[at]);
                if (i == 0) phaseOrigin[channel] = phase;
                double drift = wrapped(phase - phaseOrigin[channel]);
                maxPhaseDrift[channel] = Math.max(maxPhaseDrift[channel], Math.abs(drift));
                double power = a[at]*a[at] + a[at+1]*a[at+1];
                double leakage = a[at+2]*a[at+2] + a[at+3]*a[at+3];
                double baselinePower = b[at]*b[at] + b[at+1]*b[at+1];
                minIsolation[channel] = Math.min(minIsolation[channel], db(power / leakage));
                double gain = db(power / baselinePower);
                minGain[channel] = Math.min(minGain[channel], gain);
                maxGain[channel] = Math.max(maxGain[channel], gain);
            }
        }
        for (int ch = 0; ch < 2; ch++) {
            DsdStreamingChecks.require(minIsolation[ch] >= 30 && maxPhaseDrift[ch] <= .10
                            && maxGain[ch] - minGain[ch] <= 1,
                    "tone channels, inter-block phase and gains remain continuous on channel " + ch);
        }
        return String.format(Locale.ROOT,
                "DSD_STREAM_TONES windows=%d tonesHz=997/1499 phaseOffsetRadL=%.6f phaseOffsetRadR=%.6f maxPhaseDriftRadL=%.6f maxPhaseDriftRadR=%.6f levelDeltaDbL=%.3f..%.3f levelDeltaDbR=%.3f..%.3f channelIsolationDbL=%.2f channelIsolationDbR=%.2f",
                streaming.length, wrapped(phaseOrigin[0]), wrapped(phaseOrigin[1]), maxPhaseDrift[0], maxPhaseDrift[1],
                minGain[0], maxGain[0], minGain[1], maxGain[1], minIsolation[0], minIsolation[1]);
    }

    private static double[][] toneWindows(File input, int rate) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(input, "r")) {
            PcmTrackOutput.Wave pcm = PcmTrackOutput.Wave.read(file);
            int seconds = (int) (pcm.frames / rate);
            double[][] result = new double[Math.max(0, seconds - 2)][8];
            byte[] window = new byte[rate * 8];
            double[][] phase = new double[4][rate];
            for (int n = 0; n < rate; n++) {
                double l = 2 * Math.PI * 997 * n / rate, r = 2 * Math.PI * 1499 * n / rate;
                phase[0][n] = Math.cos(l); phase[1][n] = Math.sin(l);
                phase[2][n] = Math.cos(r); phase[3][n] = Math.sin(r);
            }
            file.seek(pcm.offset + rate * 8L);
            for (double[] measured : result) {
                file.readFully(window);
                for (int n = 0; n < rate; n++) {
                    double left = le32(window, n * 8) / 2147483648.0;
                    double right = le32(window, n * 8 + 4) / 2147483648.0;
                    measured[0] += left * phase[0][n]; measured[1] += left * phase[1][n];
                    measured[2] += left * phase[2][n]; measured[3] += left * phase[3][n];
                    measured[4] += right * phase[2][n]; measured[5] += right * phase[3][n];
                    measured[6] += right * phase[0][n]; measured[7] += right * phase[1][n];
                }
            }
            return result;
        }
    }

    private static double wrapped(double radians) { return Math.atan2(Math.sin(radians), Math.cos(radians)); }

    private static int le32(byte[] data, int at) {
        return data[at] & 255 | (data[at+1] & 255) << 8 | (data[at+2] & 255) << 16 | data[at+3] << 24;
    }

    private static double db(double ratio) { return 10 * Math.log10(ratio); }
}
