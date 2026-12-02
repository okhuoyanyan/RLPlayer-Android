package org.rlplayer.android;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

enum ListeningMode {
    BIT_PERFECT("bit_perfect", "原音直通", "按歌曲的原采样率播放，实际输出由设备决定。", ""),
    WARM("warm", "温暖", "声音更柔和，保留耳机均衡。", "poly-sinc-gauss-medium"),
    BALANCED("balanced", "均衡", "声音自然均衡，保留耳机均衡。", "poly-sinc-short-lp"),
    SHARP("sharp", "清晰", "声音细节更清楚，保留耳机均衡。", "poly-sinc-long-lp"),
    CUSTOM("custom", "音乐台模式", "使用当前参数组", ""),
    REMOTE("remote", "遥控模式", "连接电脑，浏览远端曲库并控制播放", "");

    private static final String PREFS = "rlplayer_listening";
    private static final String MODE = "mode";
    private static final String LOCAL_MODE = "local_mode";
    final String id, label, description;
    private final String filter;

    ListeningMode(String id, String label, String description, String filter) {
        this.id = id;
        this.label = label;
        this.description = description;
        this.filter = filter;
    }

    static ListeningMode current(Context context) {
        return stored(context, MODE);
    }

    static ListeningMode lastLocal(Context context) {
        ListeningMode mode = stored(context, LOCAL_MODE);
        return mode == REMOTE ? BIT_PERFECT : mode;
    }

    private static ListeningMode stored(Context context, String key) {
        String id = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, "");
        for (ListeningMode option : values()) if (option.id.equals(id)) return option;
        return BIT_PERFECT;
    }

    static void useStudio(Context context) { CUSTOM.save(context); }

    void save(Context context) {
        var edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(MODE, id);
        if (this != REMOTE) edit.putString(LOCAL_MODE, id);
        else {
            ListeningMode previous = current(context);
            if (previous != REMOTE) edit.putString(LOCAL_MODE, previous.id);
        }
        edit.apply();
    }

    String label() { return UiStrings.t(label); }

    String describe(MainActivity host) {
        PlaybackService service = host.outputService();
        if (this == BIT_PERFECT && service != null && service.usbExclusiveRequested()) {
            PlaybackService.State state = host.playback();
            if (state != null && state.processingFacts.usbPcmDigitalUnity) return UiStrings.t("USB 独占 · 源采样率与设备时钟一致 · PCM 原电平");
            if (state != null && state.processingFacts.usbNativeDsdActive) return UiStrings.t("USB 独占 · 原生 DSD");
            return UiStrings.f("USB 独占 · %1$s%2$s", DeviceScreen.volumeDescription(service), (service.usbExclusiveVolume() == 1f ? UiStrings.t(" · 按源规格请求输出") : UiStrings.t(" · 数字音量会改变样本")));
        }
        return UiStrings.t(description);
    }

    static void choose(MainActivity host, boolean allowStudio, Runnable changed) {
        ListeningMode current = current(host);
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("聆听模式"));
        for (ListeningMode mode : values()) {
            if (mode == CUSTOM && !allowStudio) continue;
            String summary = switch (mode) {
                case BIT_PERFECT -> UiStrings.t("原采样率");
                case CUSTOM -> UiStrings.t("使用当前参数组");
                case REMOTE -> UiStrings.t("连接电脑播放器");
                default -> "";
            };
            Runnable select = () -> {
                if (mode == REMOTE) { host.openRemote(); return; }
                if (mode == current) {
                    if (mode == CUSTOM) host.navigate(MainActivity.STUDIO);
                    if (mode == BIT_PERFECT) host.offerBitPerfectOutput();
                    return;
                }
                mode.save(host);
                changed.run();
                if (mode == BIT_PERFECT) host.offerBitPerfectOutput();
            };
            if (mode == REMOTE || mode == CUSTOM) sheet.option(mode.label(), summary, mode == current, select);
            else sheet.choice(mode.label(), summary, mode == current, select);
        }
        sheet.present();
    }

    String preset(String savedPreset) {
        if (this == BIT_PERFECT) return "";
        return filter.isEmpty() ? savedPreset : filter;
    }

    int multiplier(int savedMultiplier) {
        if (this == BIT_PERFECT) return 1;
        return filter.isEmpty() ? savedMultiplier : 2;
    }

    JSONObject options(JSONObject savedEffects) {
        try {
            if (this == BIT_PERFECT) return new JSONObject().put("playbackMode", id).put("boundRoute",savedEffects==null?null:savedEffects.opt("boundRoute"));
            JSONObject playback = savedEffects == null ? new JSONObject() : new JSONObject(savedEffects.toString());
            if (this == CUSTOM) return playback;
            JSONObject daily = new JSONObject().put("outputBits", 24).put("boundRoute",playback.opt("boundRoute"));
            // Style presets keep the earphone correction, independent of saved upsampling and SDM options.
            if (playback.has("eq") && !playback.isNull("eq")) daily.put("eq", playback.getJSONArray("eq"));
            if (playback.has("eqPreampDb") && !playback.isNull("eqPreampDb")) {
                daily.put("eqPreampDb", playback.getDouble("eqPreampDb"));
            }
            JSONObject headphone = playback.optJSONObject("headphoneEq");
            if (headphone != null && headphone.optBoolean("enabled")) daily.put("headphoneEq", headphone);
            return daily;
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(UiStrings.t("无法读取聆听参数"), invalid);
        }
    }
}
