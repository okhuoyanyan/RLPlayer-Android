package org.rlplayer.android;

enum SignalChainTone {
    NORMAL(0xff78849a, 0xff5f6f86, 0xffa9b5c6, 0xff526278),
    GPU(0xfffbbf24, 0xfffbbf24, 0xfffde68a, 0xff854d0e),
    DIRECT(0xffa78bfa, 0xffa78bfa, 0xffc4b5fd, 0xff6d28d9),
    YES(0xff34d399, 0xff059669, 0xff6ee7b7, 0xff047857),
    LOSSY(0xff38bdf8, 0xff38bdf8, 0xff7dd3fc, 0xff036981),
    NO(0xffef4444, 0xffef4444, 0xfffca5a5, 0xffb91c1c),
    UNKNOWN(0xff94a3b8, 0xff94a3b8, 0xffcbd5e1, 0xff475569);

    private final int dark, light, darkText, lightText;

    SignalChainTone(int dark, int light, int darkText, int lightText) {
        this.dark = dark;
        this.light = light;
        this.darkText = darkText;
        this.lightText = lightText;
    }

    int color(boolean lightTheme) { return lightTheme ? light : dark; }
    int textColor(boolean lightTheme) { return lightTheme ? lightText : darkText; }
}
