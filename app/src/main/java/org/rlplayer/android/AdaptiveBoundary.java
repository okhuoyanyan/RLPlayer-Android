package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.Os;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;

/** Plans separate short envelopes using bounded original PCM at each edge. */
final class AdaptiveBoundary {
    final MusicLibrary.Track left, right;
    final int outMs, inMs;
    final BeatEdge.Pulse outPulse, inPulse;

    private record Edge(double rms, BeatEdge.Pulse pulse) {}

    private AdaptiveBoundary(MusicLibrary.Track left, MusicLibrary.Track right, Edge end, Edge start) {
        this.left = left;
        this.right = right;
        outPulse = end.rms > .001 ? end.pulse : null;
        inPulse = start.rms > .001 ? start.pulse : null;
        outMs = outPulse == null ? milliseconds(end.rms, start.rms) : outPulse.fadeMs();
        inMs = inPulse == null ? milliseconds(start.rms, end.rms) : inPulse.fadeMs();
    }

    String transitionLabel() {
        if (outPulse != null && inPulse != null) return "曲间淡化 · 按节拍";
        if (outPulse != null || inPulse != null) return "曲间淡化 · 节拍与电平";
        return "曲间淡化";
    }

    static AdaptiveBoundary inspect(Context context, LocalAudio audio, MusicLibrary.Track left, MusicLibrary.Track right) {
        try {
            Edge end = edge(context, audio, left.uri, true);
            if (end == null) return null;
            Edge start = edge(context, audio, right.uri, false);
            return start == null ? null : new AdaptiveBoundary(left, right, end, start);
        } catch (Exception unavailable) { return null; }
    }

    static int milliseconds(double own, double other) {
        if (own <= 0.001) return 0;
        if (own < 0.02) return 14;
        return other <= 0.001 || Math.max(own, other) > 3 * Math.min(own, other) ? 64 : 36;
    }

    private static Edge analyze(RandomAccessFile file, PcmTrackOutput.Wave wave, boolean tail) throws IOException {
        int bytes = wave.bits / 8;
        long edgeCount = 80L * wave.rate / 1000;
        int hops = (int) (wave.frames * 1000 / (wave.rate * BeatEdge.HOP_MS));
        long edgeFrom = tail ? wave.frames - edgeCount : 0;
        long edgeTo = edgeFrom + edgeCount;
        long cursor = 0;
        double edgeEnergy = 0;
        double[] envelope = new double[hops];
        byte[] data = new byte[(wave.rate / 100 + 1) * wave.channels * bytes];
        file.seek(wave.offset);
        for (int hop = 0; hop <= hops && cursor < wave.frames; ++hop) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            long boundary = (long) (hop + 1) * wave.rate * BeatEdge.HOP_MS / 1000;
            int frames = (int) (Math.min(boundary, wave.frames) - cursor);
            file.readFully(data, 0, frames * wave.channels * bytes);
            double total = 0;
            int offset = 0;
            for (int frame = 0; frame < frames; ++frame) {
                double energy = 0;
                for (int channel = 0; channel < wave.channels; ++channel, offset += bytes) {
                    int value = (data[offset] & 255)
                            | ((bytes == 2 ? data[offset + 1] : data[offset + 1] & 255) << 8);
                    if (bytes == 3) value |= data[offset + 2] << 16;
                    double sample = value / (double) (1 << (wave.bits - 1));
                    energy += sample * sample;
                }
                total += energy;
                if (cursor + frame >= edgeFrom && cursor + frame < edgeTo) edgeEnergy += energy;
            }
            if (hop < hops) envelope[hop] = Math.sqrt(total / (frames * wave.channels));
            cursor += frames;
        }
        return new Edge(Math.sqrt(edgeEnergy / (edgeCount * wave.channels)), BeatEdge.find(envelope, tail));
    }

    private static Edge edge(Context context, LocalAudio audio, Uri uri, boolean end) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        LocalAudio.PcmSource format = audio.sourcePcm(uri);
        if (format == null || format.floating || (format.bits != 16 && format.bits != 24)
                || format.channels < 1 || format.channels > 2 || format.rate < 8000 || format.rate > 192000
                || format.frames < format.rate / 2) return null;
        File clip = File.createTempFile("curve-edge-", ".wav", context.getCacheDir());
        try (ParcelFileDescriptor input = context.getContentResolver().openFileDescriptor(uri, "r");
             ParcelFileDescriptor output = ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_WRITE)) {
            if (input == null) return null;
            byte[] magic = new byte[4];
            if (Os.pread(input.getFileDescriptor(), magic, 0, 4, 0) != 4) return null;
            String kind = new String(magic, java.nio.charset.StandardCharsets.US_ASCII);
            if (!"RIFF".equals(kind) && !"fLaC".equals(kind)) return null;
            long count = Math.min(format.frames, (long) BeatEdge.MAX_MS * format.rate / 1000);
            long first = end ? format.frames - count : 0;
            NativeDsp.renderCuePcmBounded(input.getFd(), output.getFd(), first, first + count, format.rate,
                    "fLaC".equals(kind), ignored -> {});
            try (RandomAccessFile samples = new RandomAccessFile(clip, "r")) {
                PcmTrackOutput.Wave found = PcmTrackOutput.Wave.read(samples);
                if (found.frames != count || found.channels != format.channels || found.rate != format.rate
                        || found.bits != format.bits) return null;
                return analyze(samples, found, end);
            }
        } finally { clip.delete(); }
    }

    static boolean apply(byte[] buffer, int frames, int channels, int bytes, long offset, long total, long attack, long release) {
        if (bytes != 2 && bytes != 3 || (offset >= attack && offset + frames <= total - release)) return false;
        boolean edited = false;
        for (int frame = 0; frame < frames; ++frame) {
            long at = offset + frame;
            double gain = 1;
            if (attack > 0 && at < attack) gain = at / (double) attack;
            if (release > 0 && at >= total - release)
                gain = Math.min(gain, Math.max(0, (total - at - 1) / (double) release));
            if (gain >= 1) continue;
            edited = true;
            for (int channel = 0; channel < channels; ++channel) {
                int index = (frame * channels + channel) * bytes;
                int sample = (buffer[index] & 255) | ((bytes == 2 ? buffer[index + 1] : buffer[index + 1] & 255) << 8);
                if (bytes == 3) sample |= buffer[index + 2] << 16;
                int adjusted = (int) Math.round(sample * gain);
                for (int b = 0; b < bytes; ++b) buffer[index + b] = (byte) (adjusted >> (8 * b));
            }
        }
        return edited;
    }
}
