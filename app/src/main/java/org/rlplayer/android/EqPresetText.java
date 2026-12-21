package org.rlplayer.android;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class EqPresetText {
    private static final String NUMBER = "([+-]?(?:[0-9]+(?:[.,][0-9]*)?|[.,][0-9]+)(?:[eE][+-]?[0-9]+)?)";
    private static final Pattern PREAMP = Pattern.compile("Preamp\\s*:\\s*" + NUMBER + "\\s*dB", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILTER = Pattern.compile("Filter(?:\\s+[0-9]+)?\\s*:\\s*(ON|OFF)(?:\\s+(.*))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FILTER_LINE = Pattern.compile("Filter(?:\\s*:.*|\\s+[0-9]+\\b.*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PEAK = Pattern.compile("(PK|PEQ|PEAK|LS|LSC|HS|HSC)\\s+Fc\\s+" + NUMBER + "\\s*Hz\\s+Gain\\s+"
            + NUMBER + "\\s*dB\\s+Q\\s+" + NUMBER, Pattern.CASE_INSENSITIVE);

    static final class Band {
        final double hz, db, q;
        final String type;
        Band(String type, double hz, double db, double q) {
            this.type = type; this.hz = hz; this.db = db; this.q = q;
        }
    }

    final List<Band> bands;
    final boolean hasPreamp;
    final double preampDb;
    final int disabled;

    private EqPresetText(List<Band> bands, boolean hasPreamp, double preampDb, int disabled) {
        this.bands = Collections.unmodifiableList(bands);
        this.hasPreamp = hasPreamp;
        this.preampDb = preampDb;
        this.disabled = disabled;
    }

    static EqPresetText parse(String text) {
        String trimmed = text == null ? "" : text.replace("\uFEFF", "").trim();
        if (trimmed.startsWith("{")) return parseJson(trimmed);
        List<Band> bands = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        boolean hasPreamp = false;
        double preamp = 0;
        int disabled = 0;
        String[] lines = text.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].replace("\uFEFF", "").replace('−', '-').trim();
            int comment = line.indexOf('#');
            if (comment >= 0) line = line.substring(0, comment).trim();
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("graphiceq") || lower.startsWith("include:")) {
                note(problems, i, lower.startsWith("graphiceq") ? UiStrings.t("不支持 GraphicEQ 图示均衡") : UiStrings.t("不支持引用其他预设文件"));
            } else if (lower.startsWith("preamp")) {
                Matcher header = PREAMP.matcher(line);
                if (!header.matches() || hasPreamp) {
                    note(problems, i, hasPreamp ? UiStrings.t("Preamp 重复") : UiStrings.t("Preamp 格式无效"));
                    continue;
                }
                hasPreamp = true;
                preamp = value(header.group(1));
                if (!between(preamp, -60, 24)) note(problems, i, UiStrings.t("Preamp 支持 −60 至 +24 dB"));
            } else if (FILTER_LINE.matcher(line).matches()) {
                Matcher filter = FILTER.matcher(line);
                if (!filter.matches()) {
                    note(problems, i, UiStrings.t("滤波段格式无效"));
                    continue;
                }
                if ("OFF".equalsIgnoreCase(filter.group(1))) {
                    disabled++;
                    continue;
                }
                String payload = filter.group(2) == null ? "" : filter.group(2);
                Matcher peak = PEAK.matcher(payload);
                if (!peak.matches()) {
                    String type = payload.isEmpty() ? UiStrings.t("（空）") : payload.split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
                    if ("PK".equals(type) || "PEAK".equals(type) || "PEQ".equals(type)) {
                        note(problems, i, UiStrings.t("峰值滤波段需要 Fc、Gain 和 Q"));
                    } else note(problems, i, UiStrings.f("不支持已启用的滤波类型 %1$s", type.substring(0, Math.min(type.length(), 32))));
                    continue;
                }
                double hz = value(peak.group(2));
                double db = value(peak.group(3));
                double q = value(peak.group(4));
                if (!between(hz, 10, 20000) || !between(db, -24, 24) || !between(q, .1, 20)) {
                    note(problems, i, UiStrings.t("需满足 10–20000 Hz、增益 ±24 dB、Q 值 0.1–20"));
                    continue;
                }
                bands.add(new Band(new String[]{"PK", "LS", "HS"}[typeCode(peak.group(1))], hz, db, q));
            }
        }
        if (bands.size() > 20) problems.add(UiStrings.f("最多支持 20 个已启用的滤波段（文件有 %1$s 个）。", bands.size()));
        if (!problems.isEmpty()) throw new IllegalArgumentException(String.join("\n", problems));
        if (bands.isEmpty() && !hasPreamp) throw new IllegalArgumentException(UiStrings.t("没有可应用的 Preamp 或已启用峰值滤波段。"));
        return new EqPresetText(bands, hasPreamp, preamp, disabled);
    }

    private static EqPresetText parseJson(String text) {
        try {
            org.json.JSONObject root = new org.json.JSONObject(text);
            boolean hasPreamp = root.has("preamp") || root.has("eqPreampDb");
            double preamp = root.has("preamp") ? root.optDouble("preamp", 0) : root.optDouble("eqPreampDb", 0);
            if (!between(preamp, -60, 24)) throw new IllegalArgumentException(UiStrings.t("Preamp 支持 −60 至 +24 dB"));
            org.json.JSONArray arr = root.optJSONArray("bands");
            if (arr == null) arr = root.optJSONArray("eq");
            List<Band> bands = new ArrayList<>();
            int disabled = 0;
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject b = arr.optJSONObject(i);
                    if (b == null) continue;
                    boolean on = !b.has("on") ? b.optBoolean("enabled", true) : b.optBoolean("on", true);
                    if (!on) { disabled++; continue; }
                    String rawType = b.optString("type", "PK");
                    String type = new String[]{"PK", "LS", "HS"}[typeCode(rawType)];
                    double hz = b.has("freq") ? b.optDouble("freq", Double.NaN) : b.optDouble("hz", Double.NaN);
                    double db = b.has("gain") ? b.optDouble("gain", Double.NaN) : b.optDouble("db", Double.NaN);
                    double q = b.optDouble("q", 1.41);
                    if (!between(hz, 10, 20000) || !between(db, -24, 24) || !between(q, .1, 20))
                        throw new IllegalArgumentException(UiStrings.t("需满足 10–20000 Hz、增益 ±24 dB、Q 值 0.1–20"));
                    bands.add(new Band(type, hz, db, q));
                }
            }
            if (bands.size() > 20) throw new IllegalArgumentException(UiStrings.f("最多支持 20 个已启用的滤波段（文件有 %1$s 个）。", bands.size()));
            if (bands.isEmpty() && !hasPreamp) throw new IllegalArgumentException(UiStrings.t("JSON 中没有可应用的 Preamp 或已启用滤波段。"));
            return new EqPresetText(bands, hasPreamp, preamp, disabled);
        } catch (org.json.JSONException invalid) {
            throw new IllegalArgumentException(UiStrings.t("无法解析 JSON 校准文件"), invalid);
        }
    }

    private static void note(List<String> problems, int index, String description) {
        if (problems.size() < 10) problems.add(UiStrings.f("第 %1$s 行：%2$s", (index + 1), description));
        else if (problems.size() == 10) problems.add(UiStrings.t("文件还有其他不支持的行。"));
    }

    private static double value(String text) { return Double.parseDouble(text.replace(',', '.')); }

    private static boolean between(double value, double min, double max) {
        return Double.isFinite(value) && value >= min && value <= max;
    }

    static int typeCode(String type) {
        switch (type.toUpperCase(Locale.ROOT)) {
            case "PK": case "PEQ": case "PEAK": return 0;
            case "LS": case "LSC": return 1;
            case "HS": case "HSC": return 2;
            default: throw new IllegalArgumentException(UiStrings.f("未知的均衡滤波类型 %1$s", type));
        }
    }

    static double[] nativeGain(double volume, double headroom, double preamp) {
        if (!between(preamp, -60, 24)) throw new IllegalArgumentException(UiStrings.t("EQ 前级支持 −60 至 +24 dB。"));
        if (preamp >= 0) return new double[]{volume, headroom};
        if (!between(volume, -60, 0) || !between(headroom, 0, 24)) {
            throw new IllegalArgumentException(UiStrings.t("该参数组原有的音量或余量超出范围。"));
        }
        double requestedVolume = volume + preamp;
        double actualVolume = Math.max(-60, requestedVolume);
        double actualHeadroom = headroom + (actualVolume - requestedVolume);
        if (actualHeadroom > 24 + 1e-10) {
            throw new IllegalArgumentException(UiStrings.t("该参数组的音量、余量和 EQ 前级合计超出衰减范围。"));
        }
        return new double[]{actualVolume, Math.min(24, actualHeadroom)};
    }
}
