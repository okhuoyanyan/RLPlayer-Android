package org.rlplayer.android;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.Iterator;
import java.util.Arrays;

final class StudioBank {
    final int multiplier;
    final String preset;
    final JSONObject effects;
    final boolean dsdMode;
    final int dsdMultiple;
    final boolean bypass;
    private final int pcmMultiplier;

    StudioBank(int multiplier, String preset, JSONObject effects) {
        this(multiplier, preset, effects, false, 64, false);
    }

    private StudioBank(int multiplier, String preset, JSONObject effects, boolean dsdMode, int dsdMultiple, boolean bypass) {
        this.pcmMultiplier = multiplier;
        this.multiplier = bypass ? 1 : multiplier;
        this.preset = preset;
        this.effects = effects;
        this.dsdMode = dsdMode;
        this.bypass = bypass;
        this.dsdMultiple = isSupportedDsd(dsdMultiple) ? dsdMultiple : 64;
    }

    StudioBank withPcm(int factor, String preset, JSONObject effects) {
        return new StudioBank(bypass ? pcmMultiplier : factor, preset, effects, dsdMode, dsdMultiple, bypass);
    }

    StudioBank withDsd(boolean enabled, int multiple) {
        int level = isSupportedDsd(multiple) ? multiple : 64;
        return new StudioBank(pcmMultiplier, preset, enabled ? compatibleDsdEffects(effects, level) : effects,
                enabled, level, false);
    }

    StudioBank withBypass() {
        return new StudioBank(pcmMultiplier, preset, effects, false, dsdMultiple, true);
    }

    StudioBank forSource(MusicLibrary.Track track) {
        if (!dsdMode || track == null) return this;
        int target = LocalAudio.higherDsdLevel(track.sourceDsdLevel, dsdMultiple);
        return target != 0 && target != dsdMultiple ? withDsd(true, target) : this;
    }

    static JSONObject compatibleDsdEffects(JSONObject effects, int level) {
        String filter = option(effects, "sdmPreset");
        String modulation = option(effects, "sdmModulator");
        int stages = effects.optInt("twoStage");
        boolean clearFilter = !filter.isEmpty()
                && !Arrays.asList(NativeDsp.supportedSdmPresetNamesForSource(44100, level, 1, stages)).contains(filter)
                && !Arrays.asList(NativeDsp.supportedSdmPresetNamesForSource(48000, level, 1, stages)).contains(filter);
        boolean clearModulation = !modulation.isEmpty() &&
                !Arrays.asList(NativeDsp.supportedSdmModulatorNames(level)).contains(modulation);
        if (!clearFilter && !clearModulation) return effects;
        try {
            JSONObject adjusted = new JSONObject(effects.toString());
            if (clearFilter) adjusted.remove("sdmPreset");
            if (clearModulation) adjusted.remove("sdmModulator");
            return adjusted;
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String dsdPreset(JSONObject options) {
        String selected = option(options, "sdmPreset");
        return selected.isEmpty() ? "poly-sinc-short-2s" : selected;
    }

    JSONObject playbackEffects() {
        if (bypass) return ListeningMode.BIT_PERFECT.options(effects);
        try {
            if (dsdMode) return dsdEffects(effects).put("dsdMultiple", dsdMultiple);
            JSONObject result = new JSONObject(effects.toString());
            result.remove("dsdMultiple");
            return result;
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    static JSONObject dsdEffects(JSONObject effects) throws JSONException {
        JSONObject selected = new JSONObject();
        if (effects != null) {
            for (String key : new String[]{"boundRoute","boundName","bufferMs","sdmPreset","sdmPresetNx","sdmModulator","sdmDither","sdmExecution","pcmBackend","twoStage","volumeDb","headroomDb","dvcEnabled","dvcDb","crossfeed","crossHz","crossDb",
                    "eq","eqPreampDb","eqSlotId","eqSlotName","headphoneEq"}) {
                if (!effects.isNull(key)) selected.put(key, effects.get(key));
            }
        }
        return selected;
    }

    static StudioBank load(SharedPreferences store, int bank) {
        return decode(store.getString("studio_" + bank, "{}"), store.getInt("dsf_multiple", 64));
    }

    static StudioBank loadActive(SharedPreferences store) {
        return decode(store.getString("studio_active", "{}"), 64);
    }

    private static StudioBank decode(String value, int legacyDsd) {
        try {
            JSONObject stored = new JSONObject(value);
            int factor = stored.optInt("multiplier", 1);
            JSONObject effects = stored.optJSONObject("effects");
            StudioBank bank = new StudioBank(isSupportedFactor(factor) ? factor : 1,
                    stored.optString("preset", "poly-sinc-short-lp"), effects == null ? new JSONObject() : effects)
                    .withDsd(stored.optBoolean("dsdMode"), stored.optInt("dsdMultiple", legacyDsd));
            return stored.optBoolean("bypass") ? bank.withBypass() : bank;
        } catch (JSONException error) {
            return new StudioBank(1, "poly-sinc-short-lp", new JSONObject());
        }
    }

    void save(SharedPreferences store, int bank) {
        store.edit().putString("studio_" + bank, encode()).apply();
    }

    void saveActive(SharedPreferences store, int bank) {
        store.edit().putString("studio_active", encode()).putInt("applied_bank", bank).apply();
    }

    private String encode() {
        try {
            JSONObject value = new JSONObject().put("multiplier", pcmMultiplier).put("preset", preset).put("effects", effects)
                    .put("dsdMode", dsdMode).put("dsdMultiple", dsdMultiple);
            if (bypass) value.put("bypass", true);
            return value.toString();
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    boolean hasEffects() {
        return requiresDsp(playbackEffects());
    }

    static boolean requiresDsp(JSONObject effects) {
        if (!pcmShaper(effects).equals("none")) return true;
        for (Iterator<String> keys = effects.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = effects.opt(key);
            if (value == null || value == JSONObject.NULL || Boolean.FALSE.equals(value)) continue;
            switch (key) {
                case "boundRoute": case "boundName": case "channelDb": case "stereoOnly": case "bufferMs": case "fadeMs":
                case "playbackMode": case "sdmPreset": case "sdmPresetNx": case "filterNx": case "eqSlotId": case "eqSlotName":
                case "sdmModulator": case "sdmDither": case "sdmExecution": case "dvcEnabled": case "dvcDb": continue;
                case ReplayGain.KEY:
                    if (!ReplayGain.OFF.equals(ReplayGain.mode(effects))
                            && !"bit_perfect".equals(effects.optString("playbackMode"))) return true;
                    continue;
                case "phaseMix": return true; // Zero is a real phase-mix setting.
                case "eq":
                    if (hasBands(effects.optJSONArray(key))) return true;
                    continue;
                case "headphoneEq":
                    JSONObject headphone = effects.optJSONObject(key);
                    if (headphone != null && headphone.optBoolean("enabled")
                            && (headphone.optDouble("eqPreampDb", 0) != 0 || hasBands(headphone.optJSONArray("eq"))))
                        return true;
                    continue;
                case "shaper": case "dither": case "noiseShaping": continue;
                case "crossHz": case "crossDb": case "noiseFloor": case "noiseStrength": case "noiseMax": continue;
                case "loudness": case "isp": if (!effects.optBoolean(key)) continue; break;
                case "crossfeed":
                    if ("off".equals(value)) continue;
                    break;
                case "pcmBackend":
                    if ("cpu".equals(value)) continue;
                    break;
                default: break;
            }
            if (value instanceof Number && ((Number) value).doubleValue() == 0) continue;
            if (value instanceof String && ((String) value).isEmpty()) continue;
            if (value instanceof JSONArray && ((JSONArray) value).length() == 0) continue;
            if (value instanceof JSONObject && ((JSONObject) value).length() == 0) continue;
            return true;
        }
        return false;
    }

    static String sdmExecution(JSONObject effects) {
        return "reference".equals(option(effects, "sdmExecution")) ? "reference" : "auto";
    }

    static String pcmShaper(JSONObject effects) {
        String dither = option(effects, "dither");
        String shaping = option(effects, "noiseShaping");
        if (dither.isEmpty() && shaping.isEmpty()) {
            String legacy = option(effects, "shaper");
            return legacy.isEmpty() ? "none" : legacy;
        }
        if (dither.isEmpty()) dither = "none";
        if (shaping.isEmpty()) shaping = "none";
        return dither.equals("none") && shaping.equals("none") ? "none" : dither + "+" + shaping;
    }

    static String option(JSONObject effects, String key) {
        return effects.isNull(key) ? "" : effects.optString(key, "").trim();
    }

    private static boolean hasBands(JSONArray bands) {
        if (bands == null) return false;
        for (int i = 0; i < bands.length(); ++i) {
            JSONObject band = bands.optJSONObject(i);
            if (band != null && band.optBoolean("enabled", true) && band.optDouble("db", 0.0) != 0.0) return true;
        }
        return false;
    }

    boolean sameSettings(StudioBank other) {
        if (bypass != other.bypass) return false;
        if (bypass) return true;
        if (dsdMode != other.dsdMode) return false;
        if (dsdMode) {
            try {
                return dsdMultiple == other.dsdMultiple && dsdEffects(effects).toString()
                        .equals(dsdEffects(other.effects).toString());
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
        }
        return multiplier == other.multiplier && preset.equals(other.preset)
                && effects.toString().equals(other.effects.toString());
    }

    static boolean isSupportedFactor(int factor) {
        return factor >= 1 && factor <= 32 && (factor & (factor - 1)) == 0;
    }

    private static boolean isSupportedDsd(int multiple) {
        return multiple >= 64 && multiple <= 1024 && (multiple & (multiple - 1)) == 0;
    }
}
