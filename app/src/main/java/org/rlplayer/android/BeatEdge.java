package org.rlplayer.android;

import java.util.ArrayList;
import java.util.Arrays;

/** Estimates a regular local pulse from the short-window PCM energy envelope. */
final class BeatEdge {
    static final int MAX_MS = 4500;
    static final int HOP_MS = 10;
    record Pulse(int periodMs, int distanceMs) {
        int fadeMs() {
            // Use a short fraction of a beat, cut off before the nearest
            // transient where possible. No audio timing or length changes.
            int musical = Math.max(34, Math.min(108, periodMs / 6));
            return Math.min(musical, Math.max(16, distanceMs - HOP_MS));
        }
    }

    static Pulse find(double[] rms, boolean tail) {
        if (rms.length < 200) return null;
        double[] levels = rms.clone();
        Arrays.sort(levels);
        double peak = levels[(int) ((levels.length - 1) * .97)];
        if (peak < .001) return null;
        double floor = Math.max(.00035, peak * .09);

        var attacks = new ArrayList<Integer>();
        for (int i = 5; i < rms.length - 2; ++i) {
            double recent = (rms[i] + rms[i + 1]) * .5;
            double past = 0;
            for (int prev = i - 5; prev <= i - 2; ++prev) past += rms[prev] * .25;
            if (recent < floor || recent < 2.1 * Math.max(past, floor * .45)
                    || rms[i] < rms[i - 1]) continue;
            attacks.add(i);
            i += 11;
        }
        if (attacks.size() < 5) return null;

        int[] gaps = new int[attacks.size() - 1];
        for (int i = 0; i < gaps.length; ++i) gaps[i] = attacks.get(i + 1) - attacks.get(i);
        int[] sorted = gaps.clone();
        Arrays.sort(sorted);
        int period = sorted[sorted.length / 2];
        if (period < 28 || period > 80) return null;
        int accepted = 0;
        int tolerance = Math.max(2, period / 20);
        for (int gap : gaps) if (Math.abs(gap - period) <= tolerance) ++accepted;
        if (accepted < 4 || accepted * 5 < gaps.length * 4) return null;
        // A distant last detection says little about the actual transition.
        int nearest = tail ? rms.length - attacks.get(attacks.size() - 1) : attacks.get(0);
        if (nearest > period * 5 / 4) return null;
        return new Pulse(period * HOP_MS, nearest * HOP_MS);
    }
}
