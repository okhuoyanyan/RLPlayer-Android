package org.rlplayer.android;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class StudioScreen {
    private final MainActivity activity;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private JSONObject curves, profiles;
    private boolean loading;
    private static boolean probingGpu;
    private FilterPicker filterPicker;
    private TextView usbFormatNotice;
    private final Map<Uri, LocalAudio.PcmSource> probes = new HashMap<>();
    private final java.util.Set<Uri> pendingProbes = new java.util.HashSet<>();
    static final String[] BANKS = {"A", "B"};

    StudioScreen(MainActivity activity) { this.activity = activity; }

    void close() {
        if (filterPicker != null) filterPicker.dismiss();
        loader.shutdownNow();
    }

    void relayout() { if (filterPicker != null) filterPicker.relayout(); }

    void render(LinearLayout container) {
        PlayerUi ui = activity.ui();
        int availableWidth = Math.max(1, activity.contentWidthDp() - 44);
        boolean paired = NowPlayingViewport.useColumns(activity.wide(), availableWidth);
        LinearLayout page = activity.scroll(container);
        if (paired) {
            LinearLayout centered = ui.stack();
            centered.setTag("studio-wide-page");
            NowPlayingViewport.addWideContent(page, centered, ui, availableWidth, -2);
            page = centered;
        }
        if (curves == null && !loading) loadCurves();

        ListeningMode listening = ListeningMode.current(activity);
        if (!activity.studioModeActive()) {
            usbFormatNotice = null;
            LinearLayout notice = ui.card();
            notice.addView(ui.label(UiStrings.f("当前为「%1$s」", listening.label()), 18, ui.ink, true));
            ui.gap(notice, 4);
            activity.hint(notice, UiStrings.t("切换到「音乐台模式」后，可使用 A / B 两组独立升频与专属音量配置；高级参数已由系统默认优化。"));
            TextView enable = ui.chip(UiStrings.t("启用音乐台模式"), true, activity::enableStudioMode);
            enable.setTag("studio-listening-mode");
            notice.addView(enable, ui.size(-1, -2));
            if (paired) NowPlayingViewport.addWideContent(page, notice, ui, Math.min(560, availableWidth), -2);
            else page.addView(notice);
            return;
        }

        int activeSlot = Math.max(0, Math.min(1, activity.bank()));
        StudioBank saved = activity.studioSettings(activeSlot);
        boolean direct = saved.bypass;
        boolean dsd = saved.dsdMode;
        MusicLibrary.Track track = dsd ? activity.dsfSource() : activity.pcmStudioSource();
        StudioBank config = saved.forSource(track);
        boolean sourceIsDsd64 = LocalAudio.isDsd64Source(track);
        boolean dsd64Source = dsd && sourceIsDsd64 && !LocalAudio.incompatibleDsdConversionEffects(config.effects);
        LocalAudio.PcmSource pcm = dsd && !dsd64Source ? metadata(track) : null;
        int input = pcm != null ? pcm.rate : track == null ? 0 : track.sampleRate;
        int ref = input == 0 ? 44100 : input;

        renderBankCards(page, ui, activeSlot, paired);
        ui.gap(page, 12);

        boolean moveModesToHeader = activity.wide() && activity.hasShellHeader();
        if (!moveModesToHeader) {
            page.addView(buildModeStrip(ui, saved, false), ui.size(-1, -2));
            ui.gap(page, 10);
        }

        if (dsd && pcm != null && pcm.channels == 2 && Integer.bitCount(pcm.channelMask) > 2) {
            activity.hint(page, UiStrings.f("%1$s → 双声道 DSD", Integer.bitCount(pcm.channelMask) == 6 ? "5.1" : "7.1"));
        }

        if (direct) {
            LinearLayout directCard = ui.card();
            directCard.addView(ui.label(UiStrings.t("原音直通"), 17, ui.ink, true));
            ui.gap(directCard, 6);
            String source = track == null ? UiStrings.t("待识别") : directSource(track);
            activity.line(directCard, null, UiStrings.t("当前音源"), source, null);
            activity.hint(directCard, ListeningMode.BIT_PERFECT.describe(activity));
            renderUsbNotice(directCard, ui);
            page.addView(directCard);
            return;
        }

        LinearLayout pcmCard = buildPcmModule(ui, config, track, ref);
        LinearLayout dsdCard = buildDsdModule(ui, config, track, dsd64Source, ref, pcm);
        LinearLayout outCard = buildOutputModule(ui, config, track, pcm, input, ref);

        if (paired && availableWidth >= 780) {
            LinearLayout rack = ui.row();
            rack.setGravity(Gravity.TOP);
            rack.addView(pcmCard, new LinearLayout.LayoutParams(0, -2, 1));
            ui.gap(rack, 12);
            rack.addView(dsdCard, new LinearLayout.LayoutParams(0, -2, 1));
            ui.gap(rack, 12);
            rack.addView(outCard, new LinearLayout.LayoutParams(0, -2, 1));
            page.addView(rack, ui.size(-1, -2));
        } else if (paired) {
            LinearLayout[] cols = activity.columns(page, 1f);
            cols[0].addView(pcmCard);
            ui.gap(cols[0], 12);
            cols[0].addView(dsdCard);
            cols[1].addView(outCard);
        } else {
            page.addView(outCard);
            ui.gap(page, 12);
            page.addView(pcmCard);
            ui.gap(page, 12);
            page.addView(dsdCard);
        }
    }

    private void renderBankCards(LinearLayout page, PlayerUi ui, int activeSlot, boolean paired) {
        LinearLayout header = ui.row();
        header.addView(ui.label(UiStrings.t("A / B 预设组（独立音量）"), 16, ui.ink, true), ui.weight());
        TextView compare = ui.pill(UiStrings.t("对比 A/B"), false, this::compare);
        header.addView(compare, ui.size(-2, -2));
        page.addView(header);
        ui.gap(page, 8);

        LinearLayout row = paired || activity.contentWidthDp() >= 360 ? ui.row() : ui.stack();
        row.setGravity(Gravity.TOP);
        for (int i = 0; i < BANKS.length; i++) {
            final int slot = i;
            if (i > 0) ui.gap(row, 10);
            StudioBank b = activity.studioSettings(slot);
            boolean current = slot == activeSlot;
            LinearLayout card = ui.stack();
            card.setTag("studio-bank-" + BANKS[slot]);
            card.setPadding(ui.dp(13), ui.dp(11), ui.dp(13), ui.dp(11));
            android.graphics.drawable.GradientDrawable bg = ui.box(current ? ui.tint : ui.panel, 14, true);
            if (current) bg.setStroke(ui.dp(1.5f), ui.accent);
            card.setBackground(bg);

            LinearLayout top = ui.row();
            TextView code = ui.label(BANKS[slot], 20, current ? ui.accent : ui.ink, true);
            top.addView(code);
            ui.gap(top, 8);
            LinearLayout meta = ui.stack();
            String customName = activity.bankName(slot);
            String title = customName.isEmpty() ? UiStrings.f("预设 %1$s", BANKS[slot]) : customName;
            meta.addView(ui.oneLine(title, 14, ui.ink, true));
            String modeDesc = b.bypass ? UiStrings.t("原音直通")
                    : b.dsdMode ? ("DSD" + b.dsdMultiple + " · " + sdm(b))
                    : (b.multiplier == 1 ? UiStrings.t("源采样率") : b.multiplier + "×") + " · " + b.preset;
            meta.addView(ui.oneLine(modeDesc, 11, ui.muted, false));
            top.addView(meta, ui.weight());
            if (current) top.addView(ui.badge(UiStrings.t("使用中"), true));
            ui.click(top, activity.bankLabel(slot), () -> activity.selectBank(slot));
            top.setOnLongClickListener(v -> { renameBank(slot); return true; });
            card.addView(top);

            ui.gap(card, 8);
            ui.rule(card);
            ui.gap(card, 6);

            LinearLayout volRow = ui.row();
            double volDb = b.effects.optDouble("volumeDb", 0);
            boolean locked = b.bypass || (current && activity.playback() != null && activity.playback().processingFacts.usbNativeDsdActive);
            TextView volLabel = ui.label(UiStrings.t("独立音量"), 11, ui.muted, false);
            volRow.addView(volLabel, ui.weight());
            TextView volVal = ui.label(locked ? UiStrings.t("直通 0.0 dB") : formatDb(volDb), 12, current ? ui.accent : ui.ink, true);
            volVal.setTypeface(android.graphics.Typeface.MONOSPACE);
            volRow.addView(volVal);
            card.addView(volRow);

            SeekBar slider = new SeekBar(activity);
            slider.setMax(120); // -60.0 to 0.0 dB in 0.5 dB steps
            int progress = Math.max(0, Math.min(120, (int) Math.round((volDb + 60.0) * 2.0)));
            slider.setProgress(locked ? 120 : progress);
            slider.setEnabled(!locked);
            slider.setProgressTintList(android.content.res.ColorStateList.valueOf(current ? ui.accent : ui.copy));
            slider.setThumbTintList(android.content.res.ColorStateList.valueOf(current ? ui.accent : ui.copy));
            slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seekBar, int p, boolean fromUser) {
                    if (!fromUser) return;
                    double db = (p - 120) / 2.0;
                    volVal.setText(formatDb(db));
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {
                    double db = (seekBar.getProgress() - 120) / 2.0;
                    StudioBank latest = activity.studioSettings(slot);
                    JSONObject next = copy(latest);
                    put(next, "volumeDb", db);
                    activity.saveStudioBank(slot, latest.withPcm(latest.multiplier, latest.preset, next));
                }
            });
            card.addView(slider, ui.size(-1, 34));

            LinearLayout actions = ui.row();
            TextView renameBtn = ui.label(UiStrings.t("重命名"), 11, ui.muted, false);
            renameBtn.setPadding(0, ui.dp(2), ui.dp(10), ui.dp(2));
            ui.click(renameBtn, UiStrings.t("重命名预设"), () -> renameBank(slot));
            actions.addView(renameBtn);
            View spacer = new View(activity);
            actions.addView(spacer, new LinearLayout.LayoutParams(0, ui.dp(1), 1));
            TextView resetVol = ui.label(UiStrings.t("0 dB"), 11, locked ? ui.muted : ui.accent, false);
            if (!locked) ui.click(resetVol, UiStrings.t("音量归零"), () -> {
                StudioBank latest = activity.studioSettings(slot);
                JSONObject next = copy(latest);
                put(next, "volumeDb", 0.0);
                activity.saveStudioBank(slot, latest.withPcm(latest.multiplier, latest.preset, next));
            });
            actions.addView(resetVol);
            card.addView(actions);

            if (row.getOrientation() == LinearLayout.HORIZONTAL) {
                row.addView(card, new LinearLayout.LayoutParams(0, -2, 1));
            } else {
                row.addView(card, ui.size(-1, -2));
            }
        }
        page.addView(row, ui.size(-1, -2));
    }

    private static String formatDb(double db) {
        return String.format(Locale.ROOT, "%+.1f dB", db).replace('-', '−');
    }

    private LinearLayout buildPcmModule(PlayerUi ui, StudioBank config, MusicLibrary.Track track, int ref) {
        LinearLayout card = ui.card();
        LinearLayout head = ui.row();
        head.addView(ui.label(UiStrings.t("PCM 滤波"), 17, ui.ink, true), ui.weight());
        TextView details = ui.pill(UiStrings.t("滤波器详情"), false, () -> pickPreset(config, track));
        head.addView(details, ui.size(-2, -2));
        card.addView(head);
        ui.gap(card, 8);

        studioCell(card, ui, "studio-filter", UiStrings.t("1x 音源滤波（44.1 / 48 kHz）"),
                config.preset, () -> pickPreset(config, track));
        String nxFilter = config.effects.optString("filterNx", "");
        studioCell(card, ui, "studio-filter-nx", UiStrings.t("Nx 音源滤波（88.2 kHz+）"),
                nxFilter.isEmpty() ? UiStrings.t("跟随 1x 滤波器") : nxFilter, () -> pickNxPreset(config, track));
        int stages = config.effects.optInt("twoStage");
        String stageText = stages == 0 ? UiStrings.t("自动（推荐）") : stages == 1 ? UiStrings.t("一级") : UiStrings.t("两级");
        studioCell(card, ui, "studio-two-stage", UiStrings.t("两段升频"), stageText, () -> stages(config));
        String shaperText = quantName(dither(config)) + " / " + quantName(shaping(config));
        studioCell(card, ui, "studio-dither", UiStrings.t("PCM 抖动 / 噪声整形"), shaperText, () -> choosePcmShaperPair(config));
        int validBits = config.effects.optInt("validBits", 0);
        studioCell(card, ui, "studio-dac-bits", UiStrings.t("DAC 有效位深"),
                validBits == 0 ? UiStrings.t("自动（跟随输出容器）") : UiStrings.f("%1$s 位", validBits),
                () -> chooseValidBits(config, track));
        return card;
    }

    private LinearLayout buildDsdModule(PlayerUi ui, StudioBank config, MusicLibrary.Track track, boolean dsd64Source,
                                        int ref, LocalAudio.PcmSource pcm) {
        LinearLayout card = ui.card();
        card.addView(ui.label(UiStrings.t("DSD 调制"), 17, ui.ink, true));
        ui.gap(card, 8);

        String sdm1x = config.effects.optString("sdmPreset", "");
        studioCell(card, ui, "studio-sdm-1x", UiStrings.t("SDM 1x 滤波"),
                dsd64Source ? UiStrings.t("DSD 直送专用滤波") : sdm1x.isEmpty() ? UiStrings.t("跟随 PCM 1x") : sdm1x,
                dsd64Source ? null : () -> pickSdmPreset(config, track, false));
        String sdmNx = config.effects.optString("sdmPresetNx", "");
        studioCell(card, ui, "studio-sdm-nx", UiStrings.t("SDM Nx 滤波"),
                dsd64Source ? UiStrings.t("DSD 直送专用滤波") : sdmNx.isEmpty() ? UiStrings.t("跟随 PCM Nx") : sdmNx,
                dsd64Source ? null : () -> pickSdmPreset(config, track, true));
        String modCode = config.effects.optString("sdmModulator", "dsd5");
        studioCell(card, ui, "studio-sdm-modulator", UiStrings.t("调制器族"), modulatorFamilyName(modCode),
                () -> chooseSdmShape(config));
        String orderText = "ec7".equals(modCode) ? UiStrings.t("7 阶") : UiStrings.t("5 阶");
        studioCell(card, ui, "studio-sdm-order", UiStrings.t("请求阶数"), orderText,
                () -> chooseModOrder(config));
        return card;
    }

    private LinearLayout buildOutputModule(PlayerUi ui, StudioBank config, MusicLibrary.Track track,
                                           LocalAudio.PcmSource pcm, int input, int ref) {
        LinearLayout card = ui.card();
        card.addView(ui.label(UiStrings.t("输出规格"), 17, ui.ink, true));
        ui.gap(card, 8);

        boolean dsd = config.dsdMode;
        studioCell(card, ui, "studio-output-format", UiStrings.t("输出格式"),
                dsd ? "DSD (SDM)" : "PCM", () -> chooseOutputFormat(config));
        String bound = config.effects.optString("boundName", "");
        studioCell(card, ui, "studio-output-device", UiStrings.t("输出设备"),
                bound.isEmpty() ? UiStrings.t("跟随顶部输出设置") : bound, () -> routes(config));
        if (!dsd) {
            String rateTitle = config.effects.has("clockRate")
                    ? (config.effects.optInt("clockRate") == -1 ? UiStrings.t("跨族转换") : MainActivity.rate(config.effects.optInt("clockRate")))
                    : (config.multiplier == 1 ? UiStrings.t("源采样率（直通）") : config.multiplier + "× · " + MainActivity.rate(ref * config.multiplier));
            studioCell(card, ui, "studio-rate", UiStrings.t("PCM 采样率"), rateTitle,
                    () -> chooseRate(config, ref, pcm));
        } else {
            String dsdSpec = input == 0 ? ("DSD" + config.dsdMultiple)
                    : ("DSD" + config.dsdMultiple + " · " + MainActivity.dsdRate(LocalAudio.isDsd64Source(track)
                            ? track.sourceDsdRate * (config.dsdMultiple / 64) : input * config.dsdMultiple));
            studioCell(card, ui, "studio-rate", UiStrings.t("DSD 倍率"), dsdSpec,
                    () -> chooseRate(config, ref, pcm));
        }

        renderUsbNotice(card, ui);
        ui.gap(card, 8);
        ui.rule(card);
        ui.gap(card, 8);

        TextView eqCap = ui.label(UiStrings.t("加载 EQ（8 组候选）"), 12, ui.muted, false);
        card.addView(eqCap);
        ui.gap(card, 6);
        LinearLayout eqRow = ui.row();
        String loadedEq = loadedEqLabel(config);
        TextView eqSelect = ui.chip(loadedEq, !eqSummary(config).equals(UiStrings.t("关闭")), () -> chooseQuickEq(config));
        eqSelect.setTag("studio-eq");
        eqRow.addView(eqSelect, ui.weight());
        ui.gap(eqRow, 8);
        TextView openMixer = ui.pill(UiStrings.t("打开音效台"), true, () -> activity.navigate(MainActivity.EFFECTS));
        eqRow.addView(openMixer, ui.size(-2, -2));
        card.addView(eqRow);
        return card;
    }

    private void studioCell(LinearLayout parent, PlayerUi ui, String tag, String label, String value, Runnable action) {
        LinearLayout row = ui.row();
        row.setTag(tag);
        row.setMinimumHeight(ui.dp(46));
        row.setPadding(0, ui.dp(5), 0, ui.dp(5));
        LinearLayout text = ui.stack();
        text.addView(ui.label(label, 11, ui.muted, false));
        ui.gap(text, 2);
        text.addView(ui.oneLine(value, 14, ui.ink, true));
        row.addView(text, ui.weight());
        if (action != null) {
            row.addView(ui.icon("forward", ui.muted), ui.size(22, 26));
            ui.click(row, label, action);
        }
        parent.addView(row);
        ui.rule(parent);
    }

    private String loadedEqLabel(StudioBank c) {
        String name = c.effects.optString("eqSlotName", "");
        if (!name.isEmpty()) return name;
        String sum = eqSummary(c);
        return sum.equals(UiStrings.t("关闭")) ? UiStrings.t("不载入（关闭均衡）") : sum;
    }

    private void chooseQuickEq(StudioBank c) {
        int slot = activity.bank();
        EqSlots store = new EqSlots(activity);
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("加载 EQ（8 组候选）"));
        String activeId = c.effects.optString("eqSlotId", "");
        sheet.choice(UiStrings.t("不载入（关闭均衡）"), UiStrings.t("清除当前组的均衡曲线"),
                eqSummary(c).equals(UiStrings.t("关闭")), () -> {
                    JSONObject next = copy(c);
                    next.remove("eq");
                    next.remove("eqPreampDb");
                    next.remove("headphoneEq");
                    next.remove("eqSlotId");
                    next.remove("eqSlotName");
                    activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
                });
        for (int i = 0; i < EqSlots.COUNT; i++) {
            final int eqIdx = i;
            String title = store.title(eqIdx);
            if (title.isEmpty()) continue;
            String id = String.valueOf(eqIdx + 1);
            sheet.choice((eqIdx + 1) + " · " + title,
                    "opra".equals(store.source(eqIdx)) ? UiStrings.t("耳机校准 · OPRA") : UiStrings.t("自定义 20 段 PEQ"),
                    id.equals(activeId), () -> {
                        try {
                            JSONObject loaded = store.load(eqIdx, c.effects);
                            loaded.put("eqSlotId", id);
                            loaded.put("eqSlotName", title);
                            activity.saveImportedBank(slot, c.withPcm(c.multiplier, c.preset, loaded));
                        } catch (Exception invalid) {
                            activity.toast(UiStrings.t("预设无效或总增益超出范围"));
                        }
                    });
        }
        sheet.option(UiStrings.t("打开音效 EQ 调音台"), UiStrings.t("管理 8 组预设、20 段 PEQ 与 OPRA"), false,
                () -> activity.navigate(MainActivity.EFFECTS));
        sheet.present();
    }

    private void chooseOutputFormat(StudioBank config) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("输出格式"));
        sheet.choice("PCM", UiStrings.t("高解析 PCM 滤波与升频"), !config.dsdMode && !config.bypass,
                () -> activity.selectStudioMode(pcmMode(config)));
        sheet.choice("DSD (SDM)", UiStrings.t("1-bit Sigma-Delta 调制输出"), config.dsdMode,
                () -> activity.selectStudioMode(config.withDsd(true, config.dsdMultiple)));
        sheet.choice(UiStrings.t("原音直通"), UiStrings.t("保持源采样率与原始样本"), config.bypass,
                () -> activity.selectStudioMode(config.withBypass()));
        sheet.present();
    }

    private void pickNxPreset(StudioBank config, MusicLibrary.Track track) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("Nx 音源滤波（88.2 kHz+）"));
        String currentNx = config.effects.optString("filterNx", "");
        sheet.choice(UiStrings.t("跟随 1x 滤波器"), config.preset, currentNx.isEmpty(), () -> {
            JSONObject next = copy(config);
            next.remove("filterNx");
            activity.saveBank(config.withPcm(config.multiplier, config.preset, next));
        });
        for (String name : presetCatalog()) {
            sheet.choice(name, "", name.equals(currentNx), () -> {
                JSONObject next = copy(config);
                put(next, "filterNx", name);
                activity.saveBank(config.withPcm(config.multiplier, config.preset, next));
            });
        }
        sheet.present();
    }

    private void pickSdmPreset(StudioBank config, MusicLibrary.Track track, boolean nx) {
        LocalAudio.PcmSource known = track == null ? null : probes.get(track.uri);
        int input = known != null ? known.rate : track == null || track.sampleRate <= 0 ? 44100 : track.sampleRate;
        int channels = known == null ? 2 : known.channels;
        String[] choices = NativeDsp.supportedSdmPresetNamesForSource(input, config.dsdMultiple, channels, config.effects.optInt("twoStage", 0));
        if (choices.length == 0) { activity.toast(UiStrings.t("当前倍率暂无可选 SDM 滤波器")); return; }
        String key = nx ? "sdmPresetNx" : "sdmPreset";
        String current = config.effects.optString(key, "");
        PlayerSheet sheet = new PlayerSheet(activity, nx ? UiStrings.t("SDM Nx 滤波") : UiStrings.t("SDM 1x 滤波"));
        sheet.choice(nx ? UiStrings.t("跟随 PCM Nx") : UiStrings.t("跟随 PCM 1x"), config.preset, current.isEmpty(), () -> {
            JSONObject next = copy(config);
            next.remove(key);
            activity.saveBank(config.withPcm(config.multiplier, config.preset, next));
        });
        for (String name : choices) {
            sheet.choice(name, "", name.equals(current), () -> {
                JSONObject next = copy(config);
                put(next, key, name);
                activity.saveBank(config.withPcm(config.multiplier, config.preset, next));
            });
        }
        sheet.present();
    }

    private void choosePcmShaperPair(StudioBank c) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("PCM 抖动 / 噪声整形"));
        sheet.option(UiStrings.t("抖动（Dither）"), quantName(dither(c)), false, () -> chooseQuant(c, false));
        sheet.option(UiStrings.t("噪声整形（Noise Shaping）"), quantName(shaping(c)), false, () -> chooseQuant(c, true));
        sheet.present();
    }

    private void chooseValidBits(StudioBank c, MusicLibrary.Track track) {
        PlayerSheet options = new PlayerSheet(activity, UiStrings.t("DAC 有效位深"));
        int current = c.effects.optInt("validBits", 0);
        options.choice(UiStrings.t("自动（跟随输出容器）"), "", current == 0, () -> {
            JSONObject next = copy(c);
            next.remove("validBits");
            activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
        });
        for (int depth : new int[]{32, 24, 20, 18, 16}) {
            options.choice(UiStrings.f("%1$s 位", depth), "", current == depth, () -> {
                JSONObject next = copy(c);
                put(next, "validBits", depth);
                activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
            });
        }
        options.present();
    }

    private static String modulatorFamilyName(String code) {
        if ("ec7".equals(code) || "ec5".equals(code)) return UiStrings.t("EC 误差反馈");
        return UiStrings.t("DSD 标准");
    }

    private void chooseModOrder(StudioBank config) {
        String current = config.effects.optString("sdmModulator", "dsd5");
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("请求阶数"));
        String[] supported = NativeDsp.supportedSdmModulatorNames(config.dsdMultiple);
        boolean canEc7 = Arrays.asList(supported).contains("ec7");
        sheet.choice(UiStrings.t("5 阶"), UiStrings.t("兼容性最好，适用全部 DSD 倍率"), !"ec7".equals(current), () -> {
            if ("ec7".equals(current)) saveEffect(config, "sdmModulator", "ec5");
        });
        sheet.choice(UiStrings.t("7 阶"), canEc7 ? UiStrings.t("更高噪声整形阶数（EC 族）") : UiStrings.t("当前倍率不支持 7 阶"),
                "ec7".equals(current), () -> {
                    if (canEc7) saveEffect(config, "sdmModulator", "ec7");
                    else activity.toast(UiStrings.t("当前 DSD 倍率不支持 7 阶调制器"));
                });
        sheet.present();
    }

    private static String directSource(MusicLibrary.Track track) {
        if (track.sourceDsdRate > 0)
            return "DSD" + track.sourceDsdLevel + " · " + MainActivity.dsdRate(track.sourceDsdRate);
        return MainActivity.rate(track.sampleRate) + (track.bitsPerSample > 0 ? " · " + UiStrings.f("%1$s 位", track.bitsPerSample) : "");
    }

    private void renderUsbNotice(LinearLayout card, PlayerUi ui) {
        usbFormatNotice = ui.label("", 12, ui.muted, false);
        usbFormatNotice.setTag("studio-usb-format-notice");
        usbFormatNotice.setPadding(0, ui.dp(6), 0, 0);
        usbFormatNotice.setVisibility(View.GONE);
        card.addView(usbFormatNotice);
        updatePlaybackFacts(activity.playback());
    }

    View landscapeModeStrip(PlayerUi palette) {
        if (!activity.studioModeActive()) return null;
        return buildModeStrip(palette, activity.studioSettings(Math.max(0, Math.min(1, activity.bank()))), true);
    }

    private LinearLayout buildModeStrip(PlayerUi ui, StudioBank saved, boolean headerCompact) {
        boolean direct = saved.bypass;
        boolean dsd = saved.dsdMode;
        LinearLayout modes = ui.row();
        modes.setTag("studio-mode-strip");
        int pad = ui.dp(headerCompact ? 2 : 3);
        modes.setPadding(pad, pad, pad, pad);
        modes.setBackground(ui.box(ui.field, headerCompact ? 10 : 12, true));
        modeChip(ui, modes, "direct", UiStrings.t("原音直通"), direct,
                () -> activity.selectStudioMode(saved.withBypass()), headerCompact);
        modeChip(ui, modes, "pcm", UiStrings.t("PCM 升频"), !direct && !dsd,
                () -> activity.selectStudioMode(pcmMode(saved)), headerCompact);
        modeChip(ui, modes, "dsd", UiStrings.t("DSD 升频"), dsd,
                () -> activity.selectStudioMode(saved.withDsd(true, saved.dsdMultiple)), headerCompact);
        return modes;
    }

    private void modeChip(PlayerUi ui, LinearLayout modes, String id, String label, boolean active,
                          Runnable select, boolean headerCompact) {
        TextView chip = ui.chip(label, active, select);
        chip.setBackground(ui.box(active ? ui.accent : ui.field, headerCompact ? 8 : 9, false));
        chip.setSelected(active);
        chip.setTag("studio-mode-" + id);
        if (headerCompact) {
            chip.setTextSize(12);
            chip.setPadding(ui.dp(10), 0, ui.dp(10), 0);
            chip.setMinimumWidth(0);
            chip.setMinimumHeight(ui.dp(38));
            modes.addView(chip, new LinearLayout.LayoutParams(-2, ui.dp(38)));
        } else {
            chip.setMinimumHeight(ui.dp(44));
            modes.addView(chip, new LinearLayout.LayoutParams(0, -1, 1));
        }
    }

    private StudioBank pcmMode(StudioBank config) {
        StudioBank pcm = config.withDsd(false, config.dsdMultiple);
        if (pcm.multiplier > 1) return pcm;
        MusicLibrary.Track source = activity.pcmStudioSource();
        String[] filters = available(source == null || source.sampleRate <= 0 ? 44100 : source.sampleRate, 2);
        if (filters.length == 0) return pcm;
        String preset = Arrays.asList(filters).contains(pcm.preset) ? pcm.preset : filters[0];
        JSONObject effects = copy(pcm);
        if (!preset.equals(pcm.preset)) effects.remove("phaseMix");
        return pcm.withPcm(2, preset, effects);
    }

    private static String sdm(StudioBank config) {
        return config.effects.optString("sdmPreset", "poly-sinc-short-2s");
    }

    private static String modulatorName(String code) {
        if ("ec7".equals(code)) return UiStrings.t("EC · 七阶");
        if ("ec5".equals(code)) return UiStrings.t("EC · 五阶");
        return UiStrings.t("标准 DSD · 五阶");
    }

    private void chooseSdmShape(StudioBank config) {
        PlayerSheet menu = new PlayerSheet(activity, UiStrings.t("调制器族"));
        for (String code : NativeDsp.supportedSdmModulatorNames(config.dsdMultiple)) {
            menu.option(modulatorName(code), "", code.equals(config.effects.optString("sdmModulator", "dsd5")),
                    () -> saveEffect(config, "sdmModulator", code));
        }
        menu.present();
    }

    private void saveEffect(StudioBank config, String key, Object value) {
        JSONObject next = copy(config);
        put(next, key, value);
        activity.saveBank(config.withPcm(config.multiplier, config.preset, next));
    }

    private void renameBank(int slot) {
        PlayerUi ui = activity.ui();
        PlayerSheet editor = new PlayerSheet(activity, UiStrings.f("重命名 %1$s 组", BANKS[slot]));
        EditText input = ui.input(UiStrings.t("输入名称"));
        input.setSingleLine(); input.setTextColor(ui.ink); input.setHintTextColor(ui.muted);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(24)});
        input.setContentDescription(UiStrings.t("参数组名称"));
        input.setText(activity.bankName(slot)); input.selectAll();
        editor.body.addView(input, ui.size(-1, 52));
        ui.gap(editor.body, 10);
        Runnable save = () -> { activity.nameBank(slot, input.getText().toString()); editor.dismiss(); };
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        input.setOnEditorActionListener((v, action, e) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) return false;
            save.run(); return true;
        });
        editor.body.addView(ui.chip(UiStrings.t("保存名称"), true, save), ui.size(-1, 44));
        editor.present();
    }

    private void chooseRate(StudioBank config, int input, LocalAudio.PcmSource pcm) {
        PlayerSheet sheet = new PlayerSheet(activity, config.dsdMode ? UiStrings.t("DSD 倍率") : UiStrings.t("PCM 采样率"));
        if (config.dsdMode) {
            MusicLibrary.Track track = activity.dsfSource();
            if (LocalAudio.isDsd64Source(track)) {
                for (int n : new int[]{128, 256, 512, 1024}) {
                    sheet.option("DSD" + n, MainActivity.dsdRate(track.sourceDsdRate * (n / 64)),
                            config.dsdMultiple == n, () -> saveSdm(activity.bank(), config, config.withDsd(true, n)));
                }
            } else {
                LocalAudio.PcmSource format = pcm == null && track == null ? new LocalAudio.PcmSource(44100, 2, 24, 0) : pcm;
                if (format == null) activity.hint(sheet.body, UiStrings.t("读取曲目格式后可选择适用的倍率。"));
                else for (int n : new int[]{64, 128, 256, 512, 1024}) {
                    if (track != null && n <= track.sourceDsdLevel) continue;
                    if ((LocalAudio.dsdExportMask(format.rate, format.channels) & bitForDsd(n)) == 0) continue;
                    sheet.option("DSD" + n, MainActivity.dsdRate(format.rate * n),
                            config.dsdMultiple == n, () -> changeSdm(config, format, n, config.effects.optInt("twoStage")));
                }
            }
        } else {
            sheet.option(UiStrings.t("跨族或固定采样率"), UiStrings.t("先转换整首曲目，再启动播放"),
                    config.effects.has("clockRate"), () -> clockRate(config));
            for (int n : new int[]{1, 2, 4, 8, 16, 32}) {
                String[] supported = n == 1 ? new String[]{config.preset} : available(input, n);
                if (supported.length == 0) continue;
                sheet.option(n == 1 ? UiStrings.t("源采样率（直通）") : n + "×", MainActivity.rate(input * n),
                        !config.effects.has("clockRate") && config.multiplier == n,
                        () -> selectFactor(config, n, supported));
            }
        }
        sheet.present();
    }

    private static String dither(StudioBank c) {
        if (c.effects.has("dither") || c.effects.has("noiseShaping"))
            return c.effects.optString("dither", "none");
        String legacy = c.effects.optString("shaper", "none");
        return legacy.startsWith("NS") || legacy.startsWith("LNS") ? "none" : legacy;
    }

    private static String shaping(StudioBank c) {
        if (c.effects.has("dither") || c.effects.has("noiseShaping"))
            return c.effects.optString("noiseShaping", "none");
        String legacy = c.effects.optString("shaper", "none");
        return legacy.startsWith("NS") || legacy.startsWith("LNS") ? legacy : "none";
    }

    private static String quantName(String name) {
        if ("none".equals(name)) return UiStrings.t("无");
        if ("auto".equals(name)) return UiStrings.t("自动");
        if ("shaped".equals(name)) return UiStrings.t("高通抖动");
        return name;
    }

    private void chooseQuant(StudioBank c, boolean shape) {
        PlayerSheet sheet = new PlayerSheet(activity, shape ? UiStrings.t("噪声整形") : UiStrings.t("PCM 抖动"));
        int valid = c.effects.optInt("validBits", 0);
        if (valid == 0) valid = c.effects.optInt("outputBits", 0);
        if (valid == 0) {
            MusicLibrary.Track song = activity.pcmStudioSource();
            valid = song != null && song.bitsPerSample >= 16 ? song.bitsPerSample : 24;
        }
        List<String> allowed = Arrays.asList(shaperOptions(valid));
        String[] choices = shape ? new String[]{"none", "NS1", "NS4", "NS5", "NS9", "LNS15"}
                : new String[]{"none", "auto", "RPDF", "TPDF", "Gauss1", "shaped"};
        for (String choice : choices) {
            if (!allowed.contains(choice)) continue;
            String caption = "auto".equals(choice) ? UiStrings.t("按有效位深和采样率自动决定") : "";
            boolean selected = choice.equals(shape ? shaping(c) : dither(c));
            sheet.option(quantName(choice), caption, selected, () -> {
                if (selected) return;
                JSONObject next = copy(c);
                next.remove("shaper");
                put(next, "dither", shape ? dither(c) : choice);
                put(next, "noiseShaping", shape ? choice : shaping(c));
                activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
            });
        }
        sheet.present();
    }

    private void stages(StudioBank c) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("两段升频"));
        LocalAudio.PcmSource pcm = c.dsdMode ? metadata(activity.dsfSource()) : null;
        String[] names = {UiStrings.t("自动"), UiStrings.t("一级"), UiStrings.t("两级")};
        for (int i = 0; i < names.length; i++) {
            final int v = i;
            if (v == 2 && !c.dsdMode && c.multiplier < 8) continue;
            sheet.option(names[i], i == 0 ? UiStrings.t("由滤波器与倍率自动决定") : "", c.effects.optInt("twoStage") == v, () -> {
                if (c.dsdMode) {
                    changeSdm(c, pcm, c.dsdMultiple, v);
                    return;
                }
                JSONObject next = copy(c);
                if (v == 0) next.remove("twoStage");
                else put(next, "twoStage", v);
                activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
            });
        }
        sheet.present();
    }

    private void changeSdm(StudioBank config, LocalAudio.PcmSource pcm, int multiple, int stages) {
        if (pcm == null) {
            activity.toast(UiStrings.t("请选择 WAV / FLAC 音源，待读取采样率与声道后再切换。"));
            return;
        }
        List<String> available = SdmCompatibility.filters(pcm, multiple, stages);
        String current = StudioBank.dsdPreset(config.effects);
        int slot = activity.bank();
        JSONObject effects = copy(config);
        if (stages == 0) effects.remove("twoStage");
        else put(effects, "twoStage", stages);
        StudioBank proposed = config.withPcm(config.multiplier, config.preset, effects).withDsd(true, multiple);
        if (available.contains(current)) {
            saveSdm(slot, config, proposed);
            return;
        }
        if (available.isEmpty()) {
            activity.toast(UiStrings.t("该音源在此倍率和分级下无可用的 SDM 滤波器。"));
            return;
        }
        showFilterPicker(proposed, current, activity.dsfSource(), available.toArray(new String[0]), name -> {
            JSONObject chosen = copy(proposed);
            put(chosen, "sdmPreset", name);
            saveSdm(slot, config, proposed.withPcm(proposed.multiplier, proposed.preset, chosen));
        });
    }

    private void saveSdm(int slot, StudioBank config, StudioBank selected) {
        activity.saveStudioBank(slot, selected);
        if (!config.effects.optString("sdmModulator", "dsd5").equals(selected.effects.optString("sdmModulator", "dsd5")))
            activity.toast(UiStrings.t("此倍率已使用兼容的标准五阶调制器"));
    }

    boolean validateDsd(MusicLibrary.Track track, StudioBank config) {
        if (track.sourceDsdLevel >= 1024) {
            activity.toast(UiStrings.t("当前音源已达到 DSD1024，无法继续升频。"));
            return false;
        }
        if (LocalAudio.isDsd64Source(track) && !LocalAudio.incompatibleDsdConversionEffects(config.effects)) return true;
        LocalAudio.PcmSource pcm = probes.get(track.uri);
        if (pcm == null) pcm = modulationSource(track);
        String issue = SdmCompatibility.problem(pcm, config);
        if (issue.isEmpty()) return true;
        activity.toast(issue);
        return false;
    }

    private LocalAudio.PcmSource modulationSource(MusicLibrary.Track track) {
        LocalAudio audio = activity.localAudio();
        if (track.sourceDsdLevel == 0) {
            LocalAudio.PcmSource pcm = FloatDecodePolicy.supports(track)
                    ? PlatformPcmDecoder.sourceFormat(activity, track.uri) : audio.sourcePcm(track.uri);
            return LocalAudio.dsdInputFormat(pcm);
        }
        LocalAudio.DsdSource source = audio.sourceDsd(track.uri);
        return source == null ? null : new LocalAudio.PcmSource(source.dsdRate / source.level, source.channels, 32, 0);
    }

    static int bitForDsd(int multiple) {
        if (multiple < 64 || multiple > 1024 || (multiple & (multiple - 1)) != 0) return 0;
        return multiple / 64;
    }

    private LocalAudio.PcmSource metadata(MusicLibrary.Track track) {
        if (track == null) return null;
        Uri uri = track.uri;
        if (probes.containsKey(uri)) return probes.get(uri);
        if (!pendingProbes.add(uri)) return null;
        loader.execute(() -> {
            LocalAudio.PcmSource source = modulationSource(track);
            activity.runOnUiThread(() -> {
                pendingProbes.remove(uri);
                if (activity.closed()) return;
                probes.put(uri, source);
                activity.refreshStudio();
            });
        });
        return null;
    }

    static String currentUsbPcmFormat(PlaybackService.State state) {
        if (state == null || state.track == null || !(state.playing || state.paused)
                || state.error != null && !state.error.isEmpty()) return "";
        return SignalChainData.usbPcmFormatDifference(state.processingFacts);
    }

    void updatePlaybackFacts(PlaybackService.State state) {
        if (usbFormatNotice != null) {
            String format = currentUsbPcmFormat(state);
            if (!format.contentEquals(usbFormatNotice.getText())) usbFormatNotice.setText(format);
            usbFormatNotice.setVisibility(format.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void routes(StudioBank c) {
        int slot = Math.max(0, Math.min(1, activity.bank()));
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.f("绑定 %1$s 组输出", BANKS[slot]));
        String key = c.effects.optString("boundRoute", "");
        activity.hint(sheet.body, UiStrings.t("设备缺席或系统未按指定路由输出时停止播放。USB 独占需先在顶部输出按钮中连接并授权。"));
        sheet.option(UiStrings.t("跟随顶部输出设置"), UiStrings.t("解除本组绑定"), key.isEmpty(), () -> bind(c, "", ""));
        String usb = activity.bankUsbKey();
        if (!usb.isEmpty()) {
            String name = "USB 独占 · " + activity.bankUsbName();
            sheet.option(name, UiStrings.t("仅在选中同一台 DAC 时播放"), usb.equals(key), () -> bind(c, usb, name));
        }
        var manager = activity.getSystemService(android.media.AudioManager.class);
        if (manager != null) {
            for (var d : manager.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
                String id = OutputPolicy.key(d);
                String name = RoutedAudioDevice.update(RoutedAudioDevice.UNKNOWN, d).label();
                sheet.option(name, "Android · #" + d.getId(), key.equals(id), () -> bind(c, id, name));
            }
        }
        sheet.present();
    }

    private void bind(StudioBank c, String id, String label) {
        JSONObject e = copy(c);
        if (id.isEmpty()) { e.remove("boundRoute"); e.remove("boundName"); }
        else { put(e, "boundRoute", id); put(e, "boundName", label); }
        activity.saveBank(c.withPcm(c.multiplier, c.preset, e));
    }

    private void clockRate(StudioBank c) {
        PlayerSheet s = new PlayerSheet(activity, UiStrings.t("PCM 目标采样率"));
        activity.hint(s.body, UiStrings.t("使用独立的采样率转换滤波器，先缓存整首。"));
        int current = c.effects.optInt("clockRate");
        s.option(UiStrings.t("切换 44.1 / 48 kHz 系列"), UiStrings.t("保持原倍率"), current == -1, () -> saveClock(c, -1));
        for (int rate : OutputPolicy.rates) s.option(MainActivity.rate(rate), UiStrings.t("固定"), current == rate, () -> saveClock(c, rate));
        s.present();
    }

    private void saveClock(StudioBank c, int rate) {
        JSONObject e = copy(c);
        for (String field : new String[]{"twoStage", "taps", "phaseMix", "firAtten", "firTransition"}) e.remove(field);
        put(e, "clockRate", rate);
        activity.saveBank(c.withPcm(1, c.preset, e));
    }

    private android.content.SharedPreferences gpuPrefs() {
        return activity.getSharedPreferences("filter-capability", android.content.Context.MODE_PRIVATE);
    }

    void probeOnFirstLaunch() {
        String deviceBuild = android.os.Build.FINGERPRINT;
        android.content.SharedPreferences prefs = gpuPrefs();
        synchronized (StudioScreen.class) {
            if (probingGpu || deviceBuild.equals(prefs.getString("testedBuild", ""))) return;
            probingGpu = true;
        }
        new Thread(() -> {
            boolean available = false;
            try {
                JSONObject probe = new JSONObject(NativeDsp.openClProbe());
                available = probe.optBoolean("available") && probe.optBoolean("exactAccumulator");
            } catch (Exception | LinkageError ignored) { }
            prefs.edit().putString("testedBuild", deviceBuild).putBoolean("supported", available).apply();
            synchronized (StudioScreen.class) { probingGpu = false; }
        }, "RLPlayer-GPU-capability").start();
    }

    StudioBank resolveLegacyBackend(StudioBank config) {
        if (!"auto".equals(config.effects.optString("pcmBackend"))) return config;
        android.content.SharedPreferences prefs = gpuPrefs();
        boolean available = android.os.Build.FINGERPRINT.equals(prefs.getString("testedBuild", ""))
                && prefs.getBoolean("supported", false);
        JSONObject options = copy(config);
        put(options, "pcmBackend", available ? "adreno" : "cpu");
        return config.withPcm(config.multiplier, config.preset, options);
    }

    private void selectFactor(StudioBank config, int factor, String[] available) {
        if (available.length == 0) return;
        String preset = Arrays.asList(available).contains(config.preset) ? config.preset : available[0];
        JSONObject effects = copy(config);
        effects.remove("clockRate");
        if (config.multiplier != factor || !preset.equals(config.preset)) effects.remove("phaseMix");
        if (factor == 1) { effects.remove("taps"); effects.remove("firAtten"); effects.remove("firTransition"); }
        if (factor < 8 && effects.optInt("twoStage") == 2) effects.remove("twoStage");
        activity.saveBank(config.withPcm(factor, preset, effects));
    }

    private void pickPreset(StudioBank config, MusicLibrary.Track track) {
        LocalAudio.PcmSource known = track == null ? null : probes.get(track.uri);
        int input = known != null && config.dsdMode ? known.rate : track == null || track.sampleRate <= 0 ? 44100 : track.sampleRate;
        int channels = known == null ? 2 : known.channels;
        String[] choices = config.dsdMode
                ? NativeDsp.supportedSdmPresetNamesForSource(input, config.dsdMultiple, channels, config.effects.optInt("twoStage", 0))
                : config.multiplier == 1 ? presetCatalog() : available(input, config.multiplier);
        if (choices.length == 0) { activity.toast(UiStrings.t("该音源与倍率没有可用的滤波器")); return; }
        int slot = activity.bank();
        showFilterPicker(config, config.dsdMode ? StudioBank.dsdPreset(config.effects) : config.preset, track, choices, name -> {
            JSONObject effects = copy(config);
            if (config.dsdMode) put(effects, "sdmPreset", name);
            else if (!name.equals(config.preset)) effects.remove("phaseMix");
            StudioBank selected = config.withPcm(config.multiplier, config.dsdMode ? config.preset : name, effects);
            activity.saveStudioBank(slot, selected);
        });
    }

    private void showFilterPicker(StudioBank config, String original, MusicLibrary.Track track, String[] choices,
                                  java.util.function.Consumer<String> use) {
        filterPicker = new FilterPicker(activity, config, original, track, choices, curves, profiles, use);
        filterPicker.show();
    }

    private void compare() {
        StringBuilder output = new StringBuilder();
        for (int i = 0; i < BANKS.length; i++) {
            StudioBank config = activity.studioSettings(i);
            if (i > 0) output.append("\n\n");
            boolean active = i == activity.appliedBank() && ListeningMode.current(activity) == ListeningMode.CUSTOM;
            output.append(activity.bankLabel(i)).append(active
                            ? config.sameSettings(activity.activeSettings()) ? UiStrings.t(" · 已应用") : UiStrings.t(" · 有待应用的编辑") : "")
                    .append("\n").append(config.dsdMode ? UiStrings.f("DSD%1$s 输出", config.dsdMultiple)
                            : config.multiplier == 1 ? UiStrings.t("PCM 原采样率") : "PCM " + config.multiplier + "× · " + config.preset)
                    .append("\n").append(volumeSummary(config))
                    .append(UiStrings.t(" · 均衡 ")).append(eqSummary(config))
                    .append("\n").append(precisionSummary(config));
        }
        activity.dialog().setTitle(UiStrings.t("A / B 预设组对比")).setMessage(output).setPositiveButton(UiStrings.t("完成"), null).show();
    }

    void importEq(Uri source) {
        int slot = activity.eqImportSlot();
        EqImport.previewReplacement(activity, source, activity.bankLabel(slot), result -> {
            StudioBank current = activity.studioSettings(slot);
            JSONObject next = copy(current);
            double preamp = result.hasPreamp ? result.preampDb : 0;
            EqPresetText.nativeGain(next.optDouble("volumeDb", 0), next.optDouble("headroomDb", 0), preamp);
            next.remove("headphoneEq");
            next.remove("eqSlotId");
            put(next, "eqSlotName", result.fileName);
            put(next, "eq", result.bands);
            put(next, "eqPreampDb", preamp);
            activity.saveImportedBank(slot, current.withPcm(current.multiplier, current.preset, next));
        });
    }

    void importIr(Uri uri) {
        int slot = activity.eqImportSlot();
        loader.execute(() -> {
            try {
                JSONObject response = HeadphoneIr.read(activity, uri);
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    activity.dialog().setTitle("耳机脉冲响应").setMessage(HeadphoneIr.summary(response))
                            .setNegativeButton("取消", null).setPositiveButton("应用", (d, i) -> {
                                StudioBank c = activity.studioSettings(slot);
                                JSONObject e = copy(c); put(e, "headphoneIr", response);
                                activity.saveImportedBank(slot, c.withPcm(c.multiplier, c.preset, e));
                            }).show();
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> activity.toast("导入失败 · " + error.getMessage()));
            }
        });
    }

    boolean validate(MusicLibrary.Track track, StudioBank config) {
        if (track == null) return true;
        if (config.multiplier > 1 && track.sampleRate > 0
                && !Arrays.asList(available(track.sampleRate, config.multiplier)).contains(config.preset)) {
            activity.toast(UiStrings.t("该音源与当前倍率或滤波器不匹配，请在数字音乐台选择可用参数。"));
            return false;
        }
        if (track.sampleRate > 0 && config.effects.has("phaseMix")) {
            double wanted = config.effects.optDouble("phaseMix");
            boolean found = false;
            for (double value : phaseValues(track.sampleRate, config)) if (Math.abs(value - wanted) < 0.00001) found = true;
            if (!found) { activity.toast(UiStrings.t("该音源与当前混合相位不匹配，请改用预设默认。")); return false; }
        }
        return true;
    }

    private static JSONObject copy(StudioBank config) {
        try { return new JSONObject(config.effects.toString()); }
        catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
    }

    private static void put(JSONObject value, String key, Object item) {
        try { value.put(key, item); } catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
    }

    private static int eqCount(StudioBank config) {
        JSONArray array = config.effects.optJSONArray("eq"); return array == null ? 0 : array.length();
    }

    private static String eqSummary(StudioBank config) {
        int count = eqCount(config);
        double preamp = config.effects.optDouble("eqPreampDb", 0);
        if (count == 0 && preamp == 0) return UiStrings.t("关闭");
        return UiStrings.f("%1$s 段%2$s", count, (preamp == 0 ? "" : String.format(Locale.ROOT, UiStrings.t(" · 前级 %+.2f dB"), preamp)));
    }

    private static String precisionSummary(StudioBank config) {
        int output = config.effects.optInt("outputBits", 0);
        int valid = config.effects.optInt("validBits", 0);
        return UiStrings.f("%1$s · 抖动 %2$s · 整形 %3$s",
                (output == 0 ? UiStrings.t("位深随源") : UiStrings.f("%1$s 位 PCM", output))
                        + (valid == 0 ? "" : UiStrings.f(" · 有效 %1$s 位", valid)),
                quantName(dither(config)), quantName(shaping(config)));
    }

    private static String[] shaperOptions(int bits) {
        try { return NativeDsp.supportedPcmShapers(bits); }
        catch (LinkageError error) { return new String[]{"none"}; }
    }

    private static String volumeSummary(StudioBank config) {
        return String.format(Locale.ROOT, UiStrings.t("独立音量 %+.1f dB"), config.effects.optDouble("volumeDb", 0));
    }

    private static String[] presetCatalog() {
        try { return NativeDsp.supportedPresetNames(); }
        catch (LinkageError error) { return new String[0]; }
    }

    private static String[] available(int input, int factor) {
        try { return NativeDsp.supportedPresetNamesForRates(input, input * factor); }
        catch (LinkageError error) { return new String[0]; }
    }

    private static double[] phaseValues(int input, StudioBank config) {
        if (input <= 0 || config.multiplier == 1) return new double[0];
        try { return NativeDsp.supportedPhaseMixValues(input, input * config.multiplier, config.preset); }
        catch (LinkageError error) { return new double[0]; }
    }

    private void loadCurves() {
        loading = true;
        loader.execute(() -> {
            JSONObject responses = readFilterAsset(activity, "dsp_reference_44k1_4x.json");
            JSONObject descriptions = readFilterAsset(activity, "filter_design_340.json");
            activity.runOnUiThread(() -> {
                if (!activity.closed()) {
                    curves = responses;
                    if (filterPicker != null) filterPicker.designsLoaded(responses, descriptions);
                    profiles = descriptions;
                    loading = false;
                    activity.refreshStudio();
                }
            });
        });
    }

    static JSONObject readFilterAsset(MainActivity activity, String file) {
        try (InputStream input = activity.getAssets().open(file);
             ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1; )
                bytes.write(buffer, 0, n);
            return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception unavailable) {
            return new JSONObject();
        }
    }

    static final class Curve extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path curve = new Path();
        private final PlayerUi colors;
        private final float[] data;

        Curve(MainActivity activity, PlayerUi colors, JSONArray points) {
            super(activity);
            this.colors = colors;
            data = new float[points.length()];
            for (int i = 0; i < data.length; i++) data[i] = (float) (points.optDouble(i, 0) / 10000);
            setContentDescription(UiStrings.t("滤波参考图"));
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth() - 1f, h = getHeight() - 1f, center = h * .50f;
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(1f); paint.setColor(colors.line); paint.setAlpha(130);
            for (int x = 0; x <= 12; x++) canvas.drawLine(x * w / 12, 0, x * w / 12, h, paint);
            for (int y = 0; y <= 4; y++) canvas.drawLine(0, y * h / 4, w, y * h / 4, paint);
            paint.setColor(colors.accent); paint.setStrokeWidth(colors.dp(1.5f));
            curve.rewind();
            for (int i = 0; i < data.length; i++) {
                float x = i * w / (data.length - 1), y = center - data[i] * h * .46f;
                if (i == 0) curve.moveTo(x, y); else curve.lineTo(x, y);
            }
            canvas.drawPath(curve, paint);
        }
    }
}
