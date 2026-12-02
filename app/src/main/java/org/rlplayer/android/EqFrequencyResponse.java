package org.rlplayer.android;

import java.util.ArrayList;
import java.util.List;

final class EqFrequencyResponse {
    static final double MIN_HZ = 20, MAX_HZ = 20_000;

    static final class Band {
        int type;
        double hz, db, q;
        boolean enabled;

        Band(int type, double hz, double db, double q, boolean enabled) {
            this.type = type;
            this.hz = hz;
            this.db = db;
            this.q = q;
            this.enabled = enabled;
        }
    }

    static final class Curve {
        private final List<double[]> coefficients = new ArrayList<>();
        private final double sampleRate, preamp;

        Curve(List<Band> bands, double preamp, boolean enabled, int sampleRate) {
            this.sampleRate = sampleRate;
            this.preamp = enabled ? preamp : 0;
            if (enabled) for (Band band : bands) {
                if (band.enabled && Math.abs(band.db) >= 1e-9) coefficients.add(design(band, sampleRate));
            }
        }

        double db(double frequency) {
            double w = 2 * Math.PI * Math.min(frequency, sampleRate / 2) / sampleRate;
            double c1 = Math.cos(w), s1 = Math.sin(w);
            double c2 = c1 * c1 - s1 * s1, s2 = 2 * c1 * s1;
            double result = preamp;
            for (double[] f : coefficients) {
                double a = f[0] + f[1] * c1 + f[2] * c2;
                double b = f[1] * s1 + f[2] * s2;
                double c = f[3] + f[4] * c1 + f[5] * c2;
                double d = f[4] * s1 + f[5] * s2;
                result += 10 * Math.log10(Math.max(1e-300, a * a + b * b) / Math.max(1e-300, c * c + d * d));
            }
            return result;
        }
    }

    // The native PC-derived PeqEngine uses the same RBJ Q-form coefficients.
    private static double[] design(Band band, int sampleRate) {
        double w = 2 * Math.PI * clamp(band.hz, 10, .49 * sampleRate) / sampleRate;
        double c = Math.cos(w);
        double a = Math.pow(10, clamp(band.db, -24, 24) / 40);
        double alpha = Math.sin(w) / (2 * clamp(band.q, .1, 20));
        double plus = a + 1, minus = a - 1, shelf = 2 * Math.sqrt(a) * alpha;
        switch (band.type) {
            case 1:
                return new double[]{a * (plus - minus * c + shelf), 2 * a * (minus - plus * c),
                        a * (plus - minus * c - shelf), plus + minus * c + shelf,
                        -2 * (minus + plus * c), plus + minus * c - shelf};
            case 2:
                return new double[]{a * (plus + minus * c + shelf), -2 * a * (minus + plus * c),
                        a * (plus + minus * c - shelf), plus - minus * c + shelf,
                        2 * (minus - plus * c), plus - minus * c - shelf};
            default:
                return new double[]{1 + alpha * a, -2 * c, 1 - alpha * a,
                        1 + alpha / a, -2 * c, 1 - alpha / a};
        }
    }

    static double clamp(double value, double min, double max) { return Math.min(max, Math.max(min, value)); }
}

