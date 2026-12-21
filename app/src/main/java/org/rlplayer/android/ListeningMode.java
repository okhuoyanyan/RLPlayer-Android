package org.rlplayer.android;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

enum ListeningMode {
    BIT_PERFECT("bit_perfect", "原音直通", "按歌曲的原采样率播放，实际输出由设备决定。", ""),
    WARM("warm", "温和", "声音更柔和耐听，保留耳机均衡。", "poly-sinc-gauss-medium"),
    BALANCED("balanced", "均衡", "声音自然舒展，保留耳机均衡。", "poly-sinc-short-lp"),
    SHARP("sharp", "锐利", "声音清晰利落，保留耳机均衡。", "poly-sinc-long-lp"),
    DSD("dsd", "DSD 升频", "将音源升频调制为 DSD64 输出，保留耳机均衡。", "poly-sinc-short-2s"),
    CUSTOM("custom", "音乐台模式", "使用音乐台 A / B 参数组", ""),
    REMOTE("remote", "遥控模式", "连接电脑，浏览远端曲库并控制播放", "");

    private static final String PREFS = "rlplayer_listening";
    private static final String MODE = "mode";
    private static final String LOCAL_MODE = "local_mode";
    private static final String STYLE = "style";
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

    static ListeningMode savedStyle(Context context) {
        String id = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(STYLE, BALANCED.id);
        for (ListeningMode option : new ListeningMode[]{WARM, BALANCED, SHARP}) {
            if (option.id.equals(id)) return option;
        }
        return BALANCED;
    }

    static void saveStyle(Context context, ListeningMode style) {
        if (style != WARM && style != BALANCED && style != SHARP) return;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(STYLE, style.id).apply();
    }

    static void useStudio(Context context) { CUSTOM.save(context); }

    void save(Context context) {
        var edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(MODE, id);
        if (this == WARM || this == BALANCED || this == SHARP) edit.putString(STYLE, id);
        if (this != REMOTE) edit.putString(LOCAL_MODE, id);
        else {
            ListeningMode previous = current(context);
            if (previous != REMOTE) edit.putString(LOCAL_MODE, previous.id);
        }
        edit.apply();
    }

    String label() { return UiStrings.t(label); }

    static String playWayLabel(Context context) {
        ListeningMode mode = current(context);
        return switch (mode) {
            case BIT_PERFECT -> UiStrings.t("原音直通");
            case WARM, BALANCED, SHARP -> UiStrings.t("PCM 升频");
            case DSD -> UiStrings.t("DSD 升频");
            case CUSTOM -> UiStrings.t("音乐台模式");
            case REMOTE -> UiStrings.t("RLNet 遥控");
        };
    }

    static String styleLabel(Context context) {
        ListeningMode mode = current(context);
        return switch (mode) {
            case BIT_PERFECT -> UiStrings.t("保持原音");
            case WARM, BALANCED, SHARP -> mode.label();
            case DSD -> savedStyle(context).label();
            case CUSTOM -> UiStrings.t("由音乐台决定");
            case REMOTE -> UiStrings.t("电脑端控制");
        };
    }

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

    static void choosePlayWay(MainActivity host, Runnable changed) {
        ListeningMode current = current(host);
        ListeningMode style = savedStyle(host);
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("播放方式"));
        sheet.choice(UiStrings.t("原音直通"), UiStrings.t("保持源采样率与原始样本，不经升频与 EQ"),
                current == BIT_PERFECT, () -> {
                    BIT_PERFECT.save(host);
                    changed.run();
                    host.offerBitPerfectOutput();
                });
        sheet.choice(UiStrings.t("PCM 升频"), UiStrings.f("按「%1$s」风格升频输出，保留音效 EQ", style.label()),
                current == WARM || current == BALANCED || current == SHARP, () -> {
                    style.save(host);
                    changed.run();
                });
        sheet.choice(UiStrings.t("DSD 升频"), UiStrings.t("升频调制为 DSD64 输出，保留音效 EQ"),
                current == DSD, () -> {
                    DSD.save(host);
                    changed.run();
                });
        sheet.option(UiStrings.t("音乐台模式"), UiStrings.t("使用音乐台 A / B 参数组和独立音量"),
                current == CUSTOM, () -> {
                    CUSTOM.save(host);
                    changed.run();
                });
        sheet.present();
    }

    static void chooseStyle(MainActivity host, Runnable changed) {
        ListeningMode current = current(host);
        if (current == BIT_PERFECT) {
            host.toast(UiStrings.t("当前为原音直通，保持源样本。切换为 PCM 升频后可选择听音风格。"));
            return;
        }
        if (current == CUSTOM) {
            host.navigate(MainActivity.STUDIO);
            return;
        }
        ListeningMode activeStyle = (current == WARM || current == BALANCED || current == SHARP)
                ? current : savedStyle(host);
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("听音风格"));
        sheet.choice(WARM.label(), UiStrings.t("柔和耐听，适合放松 · poly-sinc-gauss-medium"),
                activeStyle == WARM, () -> applyStyle(host, WARM, current == DSD, changed));
        sheet.choice(BALANCED.label(), UiStrings.t("自然舒展，适合日常聆听 · poly-sinc-short-lp"),
                activeStyle == BALANCED, () -> applyStyle(host, BALANCED, current == DSD, changed));
        sheet.choice(SHARP.label(), UiStrings.t("清晰利落，细节更鲜明 · poly-sinc-long-lp"),
                activeStyle == SHARP, () -> applyStyle(host, SHARP, current == DSD, changed));
        sheet.present();
    }

    private static void applyStyle(MainActivity host, ListeningMode style, boolean keepDsd, Runnable changed) {
        saveStyle(host, style);
        if (keepDsd) DSD.save(host);
        else style.save(host);
        changed.run();
    }

    static void choose(MainActivity host, boolean allowStudio, Runnable changed) {
        ListeningMode current = current(host);
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("播放方式"));
        sheet.choice(BIT_PERFECT.label(), UiStrings.t("原采样率"), current == BIT_PERFECT, () -> {
            BIT_PERFECT.save(host); changed.run(); host.offerBitPerfectOutput();
        });
        ListeningMode style = savedStyle(host);
        sheet.choice(WARM.label(), "", current == WARM, () -> { WARM.save(host); changed.run(); });
        sheet.choice(BALANCED.label(), "", current == BALANCED, () -> { BALANCED.save(host); changed.run(); });
        sheet.choice(SHARP.label(), "", current == SHARP, () -> { SHARP.save(host); changed.run(); });
        sheet.choice(DSD.label(), UiStrings.t("DSD64 调制输出"), current == DSD, () -> { DSD.save(host); changed.run(); });
        if (allowStudio) {
            sheet.option(CUSTOM.label(), UiStrings.t("使用音乐台 A / B 参数组"), current == CUSTOM, () -> {
                if (current == CUSTOM) host.navigate(MainActivity.STUDIO);
                else { CUSTOM.save(host); changed.run(); }
            });
        }
        sheet.option(REMOTE.label(), UiStrings.t("连接电脑播放器"), current == REMOTE, host::openRemote);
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
            if (this == BIT_PERFECT) return new JSONObject().put("playbackMode", id).put("boundRoute", savedEffects == null ? null : savedEffects.opt("boundRoute"));
            JSONObject playback = savedEffects == null ? new JSONObject() : new JSONObject(savedEffects.toString());
            if (this == CUSTOM) return playback;
            JSONObject daily = new JSONObject().put("outputBits", 24).put("boundRoute", playback.opt("boundRoute"));
            if (this == DSD) {
                daily.put("dsdMultiple", 64);
                daily.put("sdmPreset", "poly-sinc-short-2s");
                daily.put("sdmModulator", "dsd5");
                daily.put("sdmDither", "auto");
            }
            if (playback.has("dvcEnabled")) daily.put("dvcEnabled", playback.optBoolean("dvcEnabled"));
            if (playback.has("dvcDb")) daily.put("dvcDb", playback.optDouble("dvcDb", 0));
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
