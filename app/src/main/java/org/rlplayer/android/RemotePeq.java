package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Strict adapters between the desktop profile and the handset curve editor. */
final class RemotePeq {
    static final String CONFLICT = "电脑端已修改此组均衡器，请关闭并重新打开参数组";

    static JSONObject saveForm(String slot, JSONObject baseline, JSONObject edited) {
        try {
            return new JSONObject().put("action", "save").put("slot", slot)
                    .put("ifPeq", baseline.toString()).put("peq", edited.toString());
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(UiStrings.t("无法生成电脑均衡参数"), invalid);
        }
    }

    static JSONObject editor(JSONObject pc) throws JSONException {
        JSONArray bands = pc.getJSONArray("bands");
        JSONObject effects = new JSONObject().put("eqPreampDb", number(pc, "preamp", -24, 24));
        JSONArray eq = new JSONArray();
        if (bands.length() > 20) throw new IllegalArgumentException(UiStrings.t("电脑均衡频段超过手机编辑器的上限"));
        for (int i = 0; i < bands.length(); i++) {
            JSONObject band = bands.getJSONObject(i);
            eq.put(new JSONObject().put("type", type(band.getString("type")))
                    .put("hz", number(band, "freq", 10, 20000)).put("db", number(band, "gain", -24, 24))
                    .put("q", number(band, "q", .1, 20)).put("enabled", band.getBoolean("on")));
        }
        return effects.put("eq", eq);
    }

    static JSONObject wire(JSONObject baseline, JSONObject edited) throws JSONException {
        return replacement(baseline, edited.getJSONArray("eq"), edited.getDouble("eqPreampDb"), false);
    }

    static JSONObject replacement(JSONObject baseline, JSONArray bands, double preamp, boolean enable) throws JSONException {
        if (!Double.isFinite(preamp) || preamp < -24 || preamp > 24)
            throw new IllegalArgumentException(UiStrings.t("电脑 PEQ 前级须在 ±24 dB"));
        if (bands == null || bands.length() > 20) throw new IllegalArgumentException(UiStrings.t("电脑 PEQ 最多支持 20 段"));
        JSONArray wire = new JSONArray();
        for (int i = 0; i < bands.length(); i++) {
            JSONObject band = bands.getJSONObject(i);
            wire.put(new JSONObject().put("type", type(band.getString("type")))
                    .put("freq", number(band, "hz", 10, 20000)).put("gain", number(band, "db", -24, 24))
                    .put("q", number(band, "q", .1, 20)).put("on", band.optBoolean("enabled", true)));
        }
        JSONObject result = new JSONObject(baseline.toString());
        return result.put("preamp", preamp).put("bypass", !enable && baseline.getBoolean("bypass")).put("bands", wire);
    }

    static JSONObject slot(JSONObject response, String id) {
        JSONArray slots = response.optJSONArray("slots");
        for (int i = 0; slots != null && i < slots.length(); i++) {
            JSONObject item = slots.optJSONObject(i);
            if (item != null && id.equals(item.optString("id"))) return item;
        }
        return null;
    }

    private static double number(JSONObject value, String key, double low, double high) throws JSONException {
        Object raw = value.get(key);
        if (!(raw instanceof Number)) throw new IllegalArgumentException(UiStrings.t("电脑均衡参数格式不受支持"));
        double parsed = ((Number) raw).doubleValue();
        if (!Double.isFinite(parsed) || parsed < low || parsed > high)
            throw new IllegalArgumentException(UiStrings.t("有频段超出手机可编辑范围，请在电脑保留并调整原设置"));
        return parsed;
    }

    private static String type(String source) {
        switch (source.toUpperCase(java.util.Locale.ROOT)) {
            case "PK": case "PEAK": return "PK";
            case "LS": case "LOW_SHELF": case "LOWSHELF": return "LS";
            case "HS": case "HIGH_SHELF": case "HIGHSHELF": return "HS";
            default: throw new IllegalArgumentException(UiStrings.t("电脑参数组含手机版尚未支持的滤波类型，原设置已保留"));
        }
    }
}
