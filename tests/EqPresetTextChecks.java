package org.rlplayer.android;

public final class EqPresetTextChecks {
    public static void main(String[] args) {
        EqPresetText auto = EqPresetText.parse("\uFEFFPreamp: -5.6 dB\r\nFilter 1: ON PK Fc 26 Hz Gain +3.0 dB Q 1.4\r\n"
                + "Filter 2: OFF HS Fc 12000 Hz Gain 4 dB Q 0.7\r\n"
                + "Filter 3: ON PK Fc 110 Hz Gain -2,75 dB Q 0,8 # annotation");
        check(auto.hasPreamp && auto.preampDb == -5.6 && auto.disabled == 1 && auto.bands.size() == 2);
        check(auto.bands.get(0).hz == 26 && auto.bands.get(0).db == 3 && auto.bands.get(0).q == 1.4);
        check(auto.bands.get(1).db == -2.75 && auto.bands.get(1).q == .8);
        EqPresetText rew = EqPresetText.parse("Filter Settings file\nEqualiser: Generic\n"
                + "Filter Tasks: default\nFilter 1: ON PK Fc 732.0 Hz Gain -3.50 dB Q 4.321");
        check(!rew.hasPreamp && rew.bands.size() == 1 && rew.bands.get(0).q == 4.321);
        check(EqPresetText.parse("Preamp: 0 dB").bands.isEmpty());
        check(EqPresetText.parse("Preamp: +2 dB").preampDb == 2);
        check(EqPresetText.parse("Preamp: +24 dB").preampDb == 24);
        fails("Preamp: 24.1 dB", "−60");
        fails("Preamp: -60.1 dB", "−60");
        fails("Preamp: -4 dB\nPreamp: -8 dB", "重复");
        check("LS".equals(EqPresetText.parse("Filter 7: ON LS Fc 75 Hz Gain -1 dB Q .71").bands.get(0).type));
        check("HS".equals(EqPresetText.parse("Filter 9: ON HS Fc 8000 Hz Gain -1 dB Q .71").bands.get(0).type));
        check(EqPresetText.parse("Filter 1: ON PK Fc 10 Hz Gain 0 dB Q 1").bands.get(0).hz == 10);
        fails("Filter 1: ON PK Fc 9 Hz Gain 0 dB Q 1", "10–20000");
        fails("Filter 2: ON PK Fc 50 Hz Gain 6 dB", "Fc、Gain 和 Q");
        fails("Preamp: -6 dB\nFilter 4 ON PK Fc 55 Hz Gain -2 dB Q 1", "格式无效");
        fails("Preamp: -6 dB\nGraphicEQ: 20 -2; 200 -1", "GraphicEQ");
        fails("Filter 8: ON PK Fc 23000 Hz Gain -3 dB Q 1", "10–20000");
        fails("Filter 8: OFF None", "没有可应用");
        StringBuilder many = new StringBuilder();
        for (int i = 1; i <= 20; i++) many.append("Filter ").append(i).append(": ON PK Fc 200 Hz Gain -3 dB Q 1\n");
        check(EqPresetText.parse(many.toString()).bands.size() == 20);
        fails(many + "Filter 21: ON PK Fc 20 Hz Gain 1 dB Q .2", "有 21 个");
        double[] normal = EqPresetText.nativeGain(-3, 2, -6);
        check(normal[0] - normal[1] == -11);
        double[] split = EqPresetText.nativeGain(-55, 3, -10);
        check(split[0] == -60 && split[1] == 8 && split[0] - split[1] == -68);
        try {
            EqPresetText.nativeGain(-60, 22, -5);
            throw new AssertionError("expected excess attenuation rejection");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains("合计"));
        }
        System.out.println("PASS: REW / AutoEQ, preamp, PK, disabled filters, shelves, limits, additive gain");
    }

    private static void fails(String source, String expected) {
        try {
            EqPresetText.parse(source);
            throw new AssertionError("accepted invalid preset: " + expected);
        } catch (IllegalArgumentException invalid) {
            check(invalid.getMessage().contains(expected));
        }
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError("preset assertion failed");
    }
}
