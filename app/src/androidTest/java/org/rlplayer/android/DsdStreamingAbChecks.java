package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.Bundle;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;
import java.util.TreeSet;

/** Compares the two implementations of the same streaming monitor recipe. */
final class DsdStreamingAbChecks {
    private static final int RATE = 705600, OUTPUT_RATE = 44100, DECIMATION = RATE / OUTPUT_RATE;
    static final int FIR_RADIUS = 768;
    private static final int SEAM_RADIUS_FRAMES = 32;
    private static final double LIMIT_RMS_DBFS = -100, LIMIT_SEAM_DBFS = -85;
    private static final double LIMIT_LEVEL_DB = .02, LIMIT_PHASE_DEGREES = .1;

    static String run(Instrumentation test, Bundle args, Uri source, LocalAudio.DsdSource dsf, int level) throws Exception {
        DsdStreamingChecks.require(dsf.dsdRate == 2822400 && dsf.frames > 9L * dsf.dsdRate
                && dsf.frames < 12L * dsf.dsdRate, "A/B uses the authorized ten-second 997/1499 Hz stereo fixture");
        String backend = args.getString("dsd_stream_ab_backend", "adreno");
        DsdStreamingChecks.require("adreno".equals(backend) || "adreno-source".equals(backend)
                || "adreno-monitor".equals(backend), "A/B backend adreno/adreno-source/adreno-monitor");
        String execution = args.getString("dsd_stream_execution", "reference");
        DsdStreamingChecks.require("auto".equals(execution) || "reference".equals(execution) || "transposed".equals(execution),
                "A/B execution auto/reference/transposed");
        Context app = test.getTargetContext();
        long twoFilesBytes = 88 + Math.multiplyExact((dsf.frames + 3) / 4, 16L);
        DsdStreamingChecks.require(twoFilesBytes <= app.getCacheDir().getUsableSpace(),
                "adequate private space for both PCM comparison files");
        File cpu = File.createTempFile("dsd-ab-cpu-", ".wav", app.getCacheDir());
        File gpu = null;
        try {
            gpu = File.createTempFile("dsd-ab-adreno-", ".wav", app.getCacheDir());
            TreeSet<Long> blockEnds = new TreeSet<>();
            JSONObject cpuFacts = render(app, source, cpu, level, "cpu", execution, blockEnds);
            JSONObject gpuFacts = render(app, source, gpu, level, backend, execution, blockEnds);
            String phases = DsdStreamingChecks.stages(cpuFacts, "cpu-final") + "\n"
                    + DsdStreamingChecks.stages(gpuFacts, "adreno-final");
            DsdStreamingChecks.emit(test, phases);
            DsdStreamingChecks.require(!cpuFacts.optBoolean("usedGpu") && cpuFacts.optLong("gpuDispatchBlocks") == 0,
                    "baseline did not use GPU");
            DsdStreamingChecks.require(gpuFacts.optBoolean("usedGpu") && gpuFacts.optLong("gpuDispatchBlocks") > 0,
                    "no actual Adreno work: " + gpuFacts.optString("gpuFallbackReason"));
            DsdStreamingChecks.require(cpuFacts.getString("sdmExecution").equals(gpuFacts.getString("sdmExecution")),
                    "same effective modulator execution in CPU and Adreno runs");
            DsdStreamingChecks.require(cpuFacts.getString("gainPolicy").equals(gpuFacts.getString("gainPolicy"))
                    && Math.abs(cpuFacts.getDouble("headroomDb") - gpuFacts.getDouble("headroomDb")) < 1e-9
                    && cpuFacts.getLong("generatedDsdFrames") == gpuFacts.getLong("generatedDsdFrames"),
                    "identical fixed attenuation and DSD payload length in both runs");
            try (RandomAccessFile cpuFile = new RandomAccessFile(cpu, "r");
                 RandomAccessFile gpuFile = new RandomAccessFile(gpu, "r")) {
                PcmTrackOutput.Wave a = PcmTrackOutput.Wave.read(cpuFile), b = PcmTrackOutput.Wave.read(gpuFile);
                DsdStreamingChecks.require(a.rate == RATE && a.bits == 32 && a.channels == 2
                        && b.rate == RATE && b.bits == 32 && b.channels == 2 && a.frames == b.frames,
                        "both streams returned identical PCM formats and lengths");
                long expectedDsd = Math.multiplyExact(dsf.frames, level / 64);
                DsdStreamingChecks.require(cpuFacts.getLong("generatedDsdFrames") == expectedDsd
                        && Math.abs(a.frames - (dsf.frames / 4)) <= 1,
                        "both streams returned the expected frame and bit counts");
                blockEnds.tailSet(a.frames, true).clear();
                Comparison result = compare(cpuFile, a, gpuFile, b, blockEnds);
                String summary = result.summary(a.frames, blockEnds.size()) + " requested=" + backend;
                DsdStreamingChecks.emit(test, summary);
                DsdStreamingChecks.require(result.passed(), "CPU/Adreno audio-band comparison exceeded tolerance: " + summary);
                return summary + "\n" + phases;
            }
        } finally {
            if (gpu != null) gpu.delete();
            cpu.delete();
        }
    }

    private static JSONObject render(Context app, Uri source, File output, int level, String backend, String execution,
                                     TreeSet<Long> blockEnds) throws Exception {
        try (ParcelFileDescriptor in = app.getContentResolver().openFileDescriptor(source, "r");
             ParcelFileDescriptor out = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE)) {
            DsdStreamingChecks.require(in != null, "opened authorized source");
            long[] previous = {0};
            JSONObject facts = new JSONObject(NativeDsdStream.renderWithSdm(in.getFd(), out.getFd(), level, RATE, 32,
                    "", "", backend, execution, end -> {
                        DsdStreamingChecks.require(end > previous[0], "native PCM block boundary progressed");
                        blockEnds.add(end);
                        previous[0] = end;
                    }, json -> {}));
            DsdStreamingChecks.require(facts.optBoolean("ok") && facts.optLong("outputFrames") == previous[0],
                    "all result frames were published");
            return facts;
        }
    }

    private static Comparison compare(RandomAccessFile cpu, PcmTrackOutput.Wave a,
                                      RandomAccessFile gpu, PcmTrackOutput.Wave b,
                                      TreeSet<Long> blockEnds) throws IOException {
        double[] taps = lowPass(RATE);
        Comparison stats = new Comparison();
        long last = (a.frames - 1) / DECIMATION + 1;
        int blockFrames = 2048, pcmSlots = (blockFrames - 1) * DECIMATION + 2 * FIR_RADIUS + 1;
        byte[] left = new byte[pcmSlots * 8], right = new byte[left.length];
        double[][] signal = {new double[pcmSlots], new double[pcmSlots]};
        double[][] error = {new double[pcmSlots], new double[pcmSlots]};
        java.util.Iterator<Long> seams = blockEnds.iterator();
        long seam = seams.hasNext() ? seams.next() : Long.MAX_VALUE;
        for (long output = 0; output < last;) {
            int count = (int) Math.min(blockFrames, last - output);
            long from = output * DECIMATION - FIR_RADIUS;
            long begin = Math.max(0, from);
            long through = Math.min(a.frames, (output + count - 1) * DECIMATION + FIR_RADIUS + 1);
            int pad = (int) (begin - from), valid = (int) (through - begin);
            int slots = (count - 1) * DECIMATION + FIR_RADIUS * 2 + 1;
            cpu.seek(a.offset + begin * 8); gpu.seek(b.offset + begin * 8);
            cpu.readFully(left, 0, valid * 8); gpu.readFully(right, 0, valid * 8);
            for (int channel = 0; channel < 2; channel++) {
                double[] signalPlane = signal[channel], errorPlane = error[channel];
                for (int j = 0; j < slots; j++) {
                    int index = j - pad;
                    if (index < 0 || index >= valid) {
                        signalPlane[j] = errorPlane[j] = 0;
                    } else {
                        int offset = index * 8 + channel * 4;
                        int x = le32(left, offset), y = le32(right, offset);
                        signalPlane[j] = x * 0x1p-31;
                        errorPlane[j] = ((long) y - x) * 0x1p-31;
                    }
                }
            }
            for (int frame = 0; frame < count; frame++) {
                long position = output + frame, nativeFrame = position * DECIMATION;
                while (seam < nativeFrame - SEAM_RADIUS_FRAMES * DECIMATION)
                    seam = seams.hasNext() ? seams.next() : Long.MAX_VALUE;
                boolean nearSeam = seam != Long.MAX_VALUE && seam <= nativeFrame + SEAM_RADIUS_FRAMES * DECIMATION;
                int center = frame * DECIMATION + FIR_RADIUS;
                for (int channel = 0; channel < 2; channel++) {
                    double[] signalPlane = signal[channel], errorPlane = error[channel];
                    double x = signalPlane[center] * taps[0], d = errorPlane[center] * taps[0];
                    for (int offset = 1; offset <= FIR_RADIUS; offset++) {
                        x += taps[offset] * (signalPlane[center-offset] + signalPlane[center+offset]);
                        d += taps[offset] * (errorPlane[center-offset] + errorPlane[center+offset]);
                    }
                    stats.add(channel, position, last, x, d, nearSeam);
                }
            }
            output += count;
        }
        return stats;
    }

    // Symmetric 1537-tap Blackman windowed sinc, 20 kHz cutoff, unity DC.
    static double[] lowPass(int inputRate) {
        double[] half = new double[FIR_RADIUS + 1];
        double normalized = 20_000.0 / inputRate, sum = 0;
        for (int n = 0; n <= FIR_RADIUS; n++) {
            double window = .42 + .5 * Math.cos(Math.PI * n / FIR_RADIUS)
                    + .08 * Math.cos(2 * Math.PI * n / FIR_RADIUS);
            half[n] = window * (n == 0 ? 2 * normalized
                    : Math.sin(2 * Math.PI * normalized * n) / (Math.PI * n));
            sum += (n == 0 ? 1 : 2) * half[n];
        }
        for (int n = 0; n < half.length; n++) half[n] /= sum;
        return half;
    }

    private static final class Comparison {
        final double[] squared = new double[2], peak = new double[2], seamPeak = new double[2];
        final double[] cpuI = new double[2], cpuQ = new double[2], gpuI = new double[2], gpuQ = new double[2];
        final double[] cpuOtherI = new double[2], cpuOtherQ = new double[2],
                gpuOtherI = new double[2], gpuOtherQ = new double[2];
        final long[] count = new long[2], seamSamples = new long[2];
        long toneFrames;

        void add(int channel, long at, long total, double cpu, double difference, boolean nearSeam) {
            count[channel]++;
            double absolute = Math.abs(difference);
            squared[channel] += difference * difference;
            peak[channel] = Math.max(peak[channel], absolute);
            if (nearSeam) {
                seamSamples[channel]++;
                seamPeak[channel] = Math.max(seamPeak[channel], absolute);
            }
            if (at < OUTPUT_RATE || at >= total - OUTPUT_RATE) return;
            if (channel == 0) toneFrames++;
            int tone = channel == 0 ? 997 : 1499, oppositeTone = channel == 0 ? 1499 : 997;
            double angle = (2 * Math.PI / OUTPUT_RATE) * (at % OUTPUT_RATE);
            double radians = angle * tone;
            double i = Math.cos(radians), q = Math.sin(radians);
            double gpu = cpu + difference;
            cpuI[channel] += cpu * i; cpuQ[channel] += cpu * q;
            gpuI[channel] += gpu * i; gpuQ[channel] += gpu * q;
            i = Math.cos(angle * oppositeTone); q = Math.sin(angle * oppositeTone);
            cpuOtherI[channel] += cpu * i; cpuOtherQ[channel] += cpu * q;
            gpuOtherI[channel] += gpu * i; gpuOtherQ[channel] += gpu * q;
        }

        double rms(int ch) { return db(Math.sqrt(squared[ch] / count[ch])); }
        double level(int ch) { return db(Math.hypot(gpuI[ch], gpuQ[ch]) / Math.hypot(cpuI[ch], cpuQ[ch])); }
        double phase(int ch) {
            double diff = Math.atan2(gpuQ[ch], gpuI[ch]) - Math.atan2(cpuQ[ch], cpuI[ch]);
            return Math.toDegrees(Math.atan2(Math.sin(diff), Math.cos(diff)));
        }

        double cpuTone(int ch) { return db(2 * Math.hypot(cpuI[ch], cpuQ[ch]) / toneFrames); }
        double gpuTone(int ch) { return db(2 * Math.hypot(gpuI[ch], gpuQ[ch]) / toneFrames); }
        double isolation(int ch) {
            return Math.min(db(Math.hypot(cpuI[ch], cpuQ[ch]) / Math.hypot(cpuOtherI[ch], cpuOtherQ[ch])),
                    db(Math.hypot(gpuI[ch], gpuQ[ch]) / Math.hypot(gpuOtherI[ch], gpuOtherQ[ch])));
        }

        boolean passed() {
            for (int ch = 0; ch < 2; ch++) {
                if (count[ch] == 0 || seamSamples[ch] == 0 || rms(ch) > LIMIT_RMS_DBFS
                        || db(peak[ch]) > LIMIT_SEAM_DBFS || db(seamPeak[ch]) > LIMIT_SEAM_DBFS
                        || !(cpuTone(ch) >= -100 && gpuTone(ch) >= -100 && isolation(ch) >= 30)
                        || !(Math.abs(level(ch)) <= LIMIT_LEVEL_DB) || !(Math.abs(phase(ch)) <= LIMIT_PHASE_DEGREES))
                    return false;
            }
            return true;
        }

        String summary(long frames, long boundaries) {
            return String.format(Locale.ROOT,
                    "DSD_STREAM_AB rate=%d bits=32 comparedRate=%d lowpassCutoffHz=20000 taps=%d inputFrames=%d comparedFrames=%d boundaries=%d seamHalfWidthFrames=%d seamFrames=%d rmsDbfsL=%.3f rmsDbfsR=%.3f peakDbfsL=%.3f peakDbfsR=%.3f seamPeakDbfsL=%.3f seamPeakDbfsR=%.3f cpuToneDbfsL=%.3f cpuToneDbfsR=%.3f gpuToneDbfsL=%.3f gpuToneDbfsR=%.3f minIsolationDbL=%.3f minIsolationDbR=%.3f toneLevelDeltaDbL=%.6f toneLevelDeltaDbR=%.6f tonePhaseDeltaDegL=%.6f tonePhaseDeltaDegR=%.6f rmsLimitDbfs=%.0f peakLimitDbfs=%.0f levelLimitDb=%.2f phaseLimitDeg=%.2f passed=%s",
                    RATE, OUTPUT_RATE, 2 * FIR_RADIUS + 1, frames, count[0], boundaries, SEAM_RADIUS_FRAMES, seamSamples[0],
                    rms(0), rms(1), db(peak[0]), db(peak[1]), db(seamPeak[0]), db(seamPeak[1]),
                    cpuTone(0), cpuTone(1), gpuTone(0), gpuTone(1), isolation(0), isolation(1),
                    level(0), level(1), phase(0), phase(1), LIMIT_RMS_DBFS, LIMIT_SEAM_DBFS,
                    LIMIT_LEVEL_DB, LIMIT_PHASE_DEGREES, passed());
        }
    }

    private static int le32(byte[] data, int at) {
        return data[at] & 255 | (data[at+1] & 255) << 8 | (data[at+2] & 255) << 16 | data[at+3] << 24;
    }

    private static double db(double amplitude) { return 20 * Math.log10(amplitude); }
}
