package org.rlplayer.android;

import android.app.Instrumentation;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;

import java.io.File;
import java.io.DataInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.MessageDigest;

final class DspHintChecks {
    private static final int CARRIER = 1_411_200;

    static String bitwise(Instrumentation test, String backend, boolean requireAdpf) throws Exception {
        require("cpu".equals(backend) || "adreno".equals(backend), "ADPF digital comparison backend");
        var context = test.getTargetContext();
        File source = File.createTempFile("adpf-source-", ".dsf", context.getCacheDir());
        File baseline = null, hinted = null;
        try {
            baseline = File.createTempFile("adpf-disabled-", ".raw", context.getCacheDir());
            hinted = File.createTempFile("adpf-enabled-", ".raw", context.getCacheDir());
            long sourceBits = copyPrefix(test, source);
            long outputWords = (sourceBits * 16 + 31) / 32;
            int capacity = Math.toIntExact(outputWords + 4096); // Retain every word without wrapping.
            GrowingPcm pcm = new GrowingPcm(hinted, new PcmTrackOutput.Wave(2, CARRIER, 32, 8, 44, outputWords),
                    45_158_400, 1024, 176_400, sourceBits, 1, 1, 2_822_400, 1, "DSF");
            pcm.rawDsdWire = true;
            pcm.enableDsdStreaming(0, capacity);
            DspHintSession session = AndroidDspHints.forDsd(context, true, pcm);
            JSONObject first = render(source, baseline, backend, capacity, null, null);
            JSONObject second;
            try {
                second = render(source, hinted, backend, capacity, pcm, session.canMeasure() ? session : null);
            } finally {
                session.endPass("bitwise_test_exit");
            }
            require(first.getLong("generatedDsdFrames") == sourceBits * 16
                    && second.getLong("generatedDsdFrames") == first.getLong("generatedDsdFrames")
                    && first.getLong("outputFrames") == outputWords && second.getLong("outputFrames") == outputWords,
                    "exact same source and generated raw DSD frame counts");
            require(first.getLong("gpuDispatchBlocks") == second.getLong("gpuDispatchBlocks")
                    && first.optString("gpuFallbackReason").equals(second.optString("gpuFallbackReason")),
                    "a timing hint must not change which backend computed the blocks");
            String baselineHash = mediaHash(baseline, outputWords), hintedHash = mediaHash(hinted, outputWords);
            require(baselineHash.equals(hintedHash), "native DSD output changed under the ADPF path");
            DspHintSession.Facts facts = session.facts();
            require(!facts.active(), "digital pass left a hint session alive");
            if (requireAdpf) require(facts.closed() && facts.reports() > 0, "device did not accept a real ADPF session");
            return "ADPF_DSD_BITWISE_PASS backend=" + backend + " rawWords=" + outputWords
                    + " gpuBlocks=" + second.getLong("gpuDispatchBlocks") + " sha256=" + baselineHash
                    + " adpf=" + AndroidDspHints.json(facts);
        } finally {
            if (hinted != null) Files.deleteIfExists(hinted.toPath());
            if (baseline != null) Files.deleteIfExists(baseline.toPath());
            Files.deleteIfExists(source.toPath());
        }
    }

    private static JSONObject render(File source, File result, String backend, int capacity,
                                     GrowingPcm pcm, DspHintSession hint) throws Exception {
        try (ParcelFileDescriptor input = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
             ParcelFileDescriptor output = ParcelFileDescriptor.open(result, ParcelFileDescriptor.MODE_READ_WRITE)) {
            return new JSONObject(NativeDsdStream.renderHintedRing(input.getFd(), output.getFd(), 1024, CARRIER, 32,
                    "dsd5", "auto", "raw-dsd-" + backend, "auto", 0, capacity,
                    pcm == null ? ignored -> {} : pcm::awaitDsdCapacity, pcm == null ? ignored -> {} : pcm::publishDsdBlock,
                    null, null, hint));
        }
    }

    private static long copyPrefix(Instrumentation test, File file) throws Exception {
        try (DataInputStream source = new DataInputStream(test.getContext().getAssets().open("dsd64-stereo-tone-10s.dsf"));
             OutputStream output = Files.newOutputStream(file.toPath())) {
            byte[] header = new byte[92];
            source.readFully(header);
            ByteBuffer fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            require(fields.getInt(52) == 2 && fields.getInt(56) == 2_822_400, "fixed stereo DSD64 fixture header");
            int channelBlock = fields.getInt(72);
            int bytes = 20 * channelBlock * 2;
            long bits = 20L * channelBlock * 8;
            require(channelBlock == 4096 && fields.getLong(64) > bits, "DSF input block geometry");
            fields.putLong(12, 92L + bytes);
            fields.putLong(20, 0);
            fields.putLong(64, bits);
            fields.putLong(84, 12L + bytes);
            output.write(header);
            byte[] prefix = new byte[bytes];
            source.readFully(prefix);
            output.write(prefix);
            return bits;
        }
    }

    private static String mediaHash(File file, long words) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DataInputStream input = new DataInputStream(Files.newInputStream(file.toPath()))) {
            input.readFully(new byte[44]);
            byte[] buffer = new byte[65536];
            for (long left = words * 8; left > 0;) {
                int read = input.read(buffer, 0, (int)Math.min(buffer.length, left));
                require(read > 0, "short generated DSD data");
                digest.update(buffer, 0, read);
                left -= read;
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }

    private static void require(boolean check, String label) {
        if (!check) throw new AssertionError(label);
    }
}
