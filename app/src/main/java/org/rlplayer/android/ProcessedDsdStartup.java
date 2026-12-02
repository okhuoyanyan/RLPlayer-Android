package org.rlplayer.android;

enum ProcessedDsdStartup {
    EXISTING(0), PREFILL(0), PREROLL(4200), REFERENCE_PREROLL(350);

    final int prerollMs;

    ProcessedDsdStartup(int prerollMs) { this.prerollMs = prerollMs; }

    static ProcessedDsdStartup select(boolean rawDsdWire, int inputBits, int multiple, boolean studio,
                                      boolean diagnostic, Integer diagnosticOverride) {
        if (!rawDsdWire || inputBits != 1 || multiple != 1024 || (!studio && !diagnostic)) return EXISTING;
        if (!diagnostic || diagnosticOverride == null) return PREROLL;
        return switch (diagnosticOverride) {
            case 0 -> PREFILL;
            case 350 -> REFERENCE_PREROLL;
            case 4200 -> PREROLL;
            default -> throw new IllegalArgumentException("Invalid diagnostic DSD preroll");
        };
    }
}
