package org.rlplayer.android;

final class ProcessedDsdStartupPolicyContract {
    private static void expect(String label, ProcessedDsdStartup expected, boolean raw, int bits, int level,
                               boolean studio, boolean diagnostic, Integer override) {
        ProcessedDsdStartup actual = ProcessedDsdStartup.select(raw, bits, level, studio, diagnostic, override);
        if (actual != expected) throw new AssertionError(label + ": " + actual + " != " + expected);
        System.out.println("PASS " + label + " " + actual);
    }

    public static void main(String[] args) {
        expect("production_studio_default", ProcessedDsdStartup.PREROLL, true, 1, 1024, true, false, null);
        expect("legacy_diagnostic_default", ProcessedDsdStartup.PREROLL, true, 1, 1024, false, true, null);
        expect("diagnostic_explicit_zero", ProcessedDsdStartup.PREFILL, true, 1, 1024, false, true, 0);
        expect("diagnostic_explicit_350", ProcessedDsdStartup.REFERENCE_PREROLL, true, 1, 1024, false, true, 350);
        expect("diagnostic_explicit_4200", ProcessedDsdStartup.PREROLL, true, 1, 1024, false, true, 4200);
        if (ProcessedDsdStartup.PREROLL.prerollMs != 4200 || ProcessedDsdStartup.REFERENCE_PREROLL.prerollMs != 350
                || ProcessedDsdStartup.PREFILL.prerollMs != 0) throw new AssertionError("DSD preroll durations");
        expect("bit_perfect_route", ProcessedDsdStartup.EXISTING, true, 1, 1024, false, false, null);
        expect("native_pass_through", ProcessedDsdStartup.EXISTING, true, 1, 0, true, false, null);
        expect("pcm_route", ProcessedDsdStartup.EXISTING, false, 32, 0, true, true, null);
        expect("raw_pcm_input_outside_verified_route", ProcessedDsdStartup.EXISTING, true, 16, 1024, true, true, null);
        expect("low_dsd_mode", ProcessedDsdStartup.EXISTING, true, 1, 512, true, true, null);
        expect("production_ignores_override", ProcessedDsdStartup.PREROLL, true, 1, 1024, true, false, 0);
    }
}
