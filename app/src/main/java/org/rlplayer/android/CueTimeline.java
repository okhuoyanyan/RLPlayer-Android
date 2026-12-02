package org.rlplayer.android;

import java.io.IOException;
import java.util.List;

/** One uninterrupted source span, divided into exact sample-frame playlist entries. */
final class CueTimeline {
    record Entry(int queueIndex, long cueStart75, long cueEnd75) {}
    final int rate;
    private final int firstIndex;
    private final long[] boundaries;
    final long sourceStart, sourceEnd;

    CueTimeline(List<Entry> entries, int rate, long totalFrames) throws IOException {
        if (entries.isEmpty() || rate <= 0 || totalFrames <= 0) throw new IOException(UiStrings.t("无法识别 CUE 音源的采样长度"));
        this.rate = rate;
        firstIndex = entries.get(0).queueIndex();
        boundaries = new long[entries.size() + 1];
        boundaries[0] = frame(entries.get(0).cueStart75(), rate);
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            long start = frame(entry.cueStart75(), rate);
            long end = entry.cueEnd75() < 0 ? totalFrames : frame(entry.cueEnd75(), rate);
            if (entry.queueIndex() != firstIndex + i || start != boundaries[i] || end <= start || end > totalFrames)
                throw new IOException(UiStrings.t("CUE 分轨时间不是有效且相接的源采样范围"));
            boundaries[i + 1] = end;
        }
        sourceStart = boundaries[0];
        sourceEnd = boundaries[boundaries.length - 1];
    }

    static long frame(long cueTime, int rate) throws IOException {
        if (rate <= 0 || cueTime < 0 || cueTime > Long.MAX_VALUE / rate) throw new IOException(UiStrings.t("CUE 时间超出范围"));
        return cueTime * rate / 75;
    }

    long totalFrames() { return sourceEnd - sourceStart; }
    int firstIndex() { return firstIndex; }
    int lastIndex() { return firstIndex + boundaries.length - 2; }
    long offset(int index) { return boundaries[index - firstIndex] - sourceStart; }
    long duration(int index) { return toMs(boundaries[index - firstIndex + 1] - boundaries[index - firstIndex]); }

    int entryAt(long frame) {
        int low = 0, high = boundaries.length - 1;
        while (low + 1 < high) {
            int middle = (low + high) >>> 1;
            if (boundaries[middle] - sourceStart <= frame) low = middle;
            else high = middle;
        }
        return firstIndex + low;
    }

    long relativeMs(int index, long frame) {
        return Math.min(duration(index), toMs(Math.max(0, frame - offset(index))));
    }

    long frameForPosition(int index, long positionMs) {
        long local = offset(index);
        long frames = boundaries[index - firstIndex + 1] - boundaries[index - firstIndex];
        if (positionMs > 0 && positionMs >= duration(index)) return local + frames - 1;
        long millis = Math.max(0, positionMs);
        // Seeking to the very end of a displayed track never starts an adjacent one.
        return local + Math.min(frames - 1, millis * rate / 1000);
    }

    private long toMs(long frames) { return frames * 1000 / rate; }
}
