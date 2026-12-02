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
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class StudioScreen {
    private final MainActivity activity;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private JSONObject curves, profiles;
    private boolean loading;
    private static boolean probingGpu;
    private FilterPicker filterPicker;
    private FilterAudition filterAudition;
    private TextView playbackFacts, stopAudition;
    private TextView usbFormatNotice;
    private final Map<Uri, LocalAudio.PcmSource> probes = new HashMap<>();
    private final java.util.Set<Uri> pendingProbes = new java.util.HashSet<>();
    private static final String[] BANKS = {"A", "B", "C", "D"};
    private static final String[] CROSS_CODES = {"off","light","standard","custom"};
    private static final String[] CROSS_NAMES = {"关闭","轻度","标准","自定义"};

    StudioScreen(MainActivity activity) { this.activity = activity; }
    void close() {
        if (filterPicker != null) filterPicker.dismiss();
        if (filterAudition != null) filterAudition.dismiss();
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
        ListeningMode listening = ListeningMode.current(activity);
        if (!activity.studioModeActive()) {
            playbackFacts = null;
            stopAudition = null;
            usbFormatNotice = null;
            LinearLayout notice = ui.stack();
            notice.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
            notice.setBackground(ui.box(ui.panel, 14, true));
            notice.addView(ui.label(UiStrings.f("当前聆听 · %1$s", listening.label()), 18, ui.ink, true));
            activity.hint(notice, UiStrings.t("在聆听模式中选择音乐台后，才会使用这里的参数组。"));
            TextView chooser = ui.chip(UiStrings.t("选择聆听模式"), true, activity::openStudioListeningSettings);
            chooser.setTag("studio-listening-mode");
            notice.addView(chooser, ui.size(-1, -2));
            chooser.setMinimumHeight(ui.dp(48));
            if (paired) NowPlayingViewport.addWideContent(page, notice, ui, Math.min(560, availableWidth), -2);
            else page.addView(notice);
            return;
        }
        StudioBank saved = activity.studioSettings(activity.bank());
        boolean direct = saved.bypass;
        boolean dsd = saved.dsdMode;
        MusicLibrary.Track track = dsd ? activity.dsfSource() : activity.pcmStudioSource();
        StudioBank config = saved.forSource(track);
        boolean sourceIsDsd64 = LocalAudio.isDsd64Source(track);
        boolean dsd64Source = dsd && sourceIsDsd64 && !LocalAudio.incompatibleDsdConversionEffects(config.effects);
        LocalAudio.PcmSource pcm = dsd && !dsd64Source ? metadata(track) : null;
        int input = pcm != null ? pcm.rate : track == null ? 0 : track.sampleRate;
        int ref = input == 0 ? 44100 : input;
        playbackFacts = null;
        stopAudition = null;
        if (curves == null && !loading)
            loadCurves();
        boolean moveModesToHeader = activity.wide() && activity.hasShellHeader();
        if (!moveModesToHeader) {
            LinearLayout modes = buildModeStrip(ui, saved, false);
            if (paired && availableWidth >= 650 && activity.getResources().getConfiguration().fontScale <= 1.18f) {
                LinearLayout controls = ui.row();
                controls.setGravity(android.view.Gravity.CENTER_VERTICAL);
                controls.addView(modes, new LinearLayout.LayoutParams(0, -2, 1.7f));
                ui.gap(controls, 14);
                LinearLayout bank = ui.stack();
                controls.addView(bank, ui.weight());
                renderHeading(bank);
                page.addView(controls, ui.size(-1, -2));
            } else {
                page.addView(modes, ui.size(-1, -2));
                renderHeading(page);
            }
        } else {
            renderHeading(page);
        }
        if (dsd && pcm != null && pcm.channels == 2 && Integer.bitCount(pcm.channelMask) > 2) {
            activity.hint(page, UiStrings.f("%1$s → 双声道 DSD", Integer.bitCount(pcm.channelMask) == 6 ? "5.1" : "7.1"));
        }
        ui.gap(page, moveModesToHeader ? 6 : 11);

        LinearLayout[] grid = paired && !direct ? activity.columns(page, 1.3f) : new LinearLayout[]{page, page};
        LinearLayout main = grid[0], tools = grid[1];
        if (main != tools) {
            main.setTag("studio-output-column");
            tools.setTag("studio-tone-column");
        }
        LinearLayout card = ui.stack();
        card.setPadding(ui.dp(15), ui.dp(12), ui.dp(15), ui.dp(13));
        card.setBackground(ui.box(ui.panel, 14, true));
        renderOutputHeading(main, ui);
        main.addView(card);
        if (direct) {
            String source = track == null ? UiStrings.t("待识别") : directSource(track);
            activity.line(card, null, UiStrings.t("音源"), source, null);
            activity.hint(card, ListeningMode.BIT_PERFECT.describe(activity));
            renderUsbNotice(card, ui);
            return;
        }
        LinearLayout rateHead = ui.row();
        LinearLayout rateWords = ui.stack();
        rateWords.addView(ui.label(dsd ? UiStrings.t("SDM 输出") : UiStrings.t("PCM 输出"), 12, ui.muted, false));
        String output = dsd              ? "DSD" + config.dsdMultiple
                : config.effects.has("clockRate") && !config.bypass ? (config.effects.optInt("clockRate")==-1?"跨族":"固定")
                : config.multiplier == 1 ? UiStrings.t("源采样率")
                                         : config.multiplier + "×";
        rateWords.addView(ui.label(output, 27, ui.ink, true));
        rateHead.addView(rateWords, ui.weight());
        String spec = input == 0 ? UiStrings.t("选择倍率")
                : dsd            ? MainActivity.dsdRate(dsd64Source ? track.sourceDsdRate * (config.dsdMultiple / 64) : input * config.dsdMultiple)
                                 : MainActivity.rate(config.effects.has("clockRate")&&!config.bypass?OutputPolicy.target(config.effects,input):input * config.multiplier);
        rateHead.addView(ui.label(spec, 13, ui.muted, false));
        rateHead.setMinimumHeight(ui.dp(48));
        rateHead.setTag("studio-rate");
        rateHead.addView(ui.icon("forward", ui.muted), ui.size(30, 34));
        ui.click(rateHead, UiStrings.t("选择升频倍率"), () -> chooseRate(config, ref, pcm));
        card.addView(rateHead);
        renderUsbNotice(card, ui);
        ui.gap(card, 9);
        ui.rule(card);
        ui.gap(card, 4);
        String filter = dsd64Source ? UiStrings.t("DSD 转换使用专用滤波") : dsd ? sdm(config) : config.preset;
        LinearLayout filterRow = ui.row();
        filterRow.setTag("studio-filter");
        filterRow.setMinimumHeight(ui.dp(48));
        LinearLayout filterName = ui.stack();
        filterName.setPadding(0, ui.dp(6), 0, ui.dp(6));
        filterName.addView(ui.label(dsd ? UiStrings.t("SDM 滤波") : UiStrings.t("PCM 滤波"), 12, ui.muted, false));
        ui.gap(filterName, 4);
        filterName.addView(dsd64Source ? ui.label(filter, 17, ui.ink, true) : ui.oneLine(filter, 17, ui.ink, true));
        filterRow.addView(filterName, ui.weight());
        if (!dsd64Source) {
            filterRow.addView(ui.icon("forward", ui.muted), ui.size(30, 34));
            ui.click(filterRow, UiStrings.t("选择滤波预设"), () -> pickPreset(config, track));
        }
        card.addView(filterRow);
        renderQuantizationControls(card, ui, config, dsd, paired, availableWidth);
        activity.section(tools, UiStrings.t("音色与耳机"), null, null);
        LinearLayout tone = ui.stack();
        tone.setBackground(ui.box(ui.panel, 14, true));
        tone.setPadding(ui.dp(14), ui.dp(3), ui.dp(14), ui.dp(4));
        tools.addView(tone);
        studioLine(tone, "studio", UiStrings.t("均衡器"), eqCaption(config), () -> equalizers(config)).setTag("studio-eq");
        studioLine(tone, "settings", UiStrings.t("高级音频设置"), "", () -> advanced(config, track, ref)).setTag("studio-advanced");
    }

    private static String directSource(MusicLibrary.Track track) {
        if (track.sourceDsdRate > 0)
            return "DSD" + track.sourceDsdLevel + " · " + MainActivity.dsdRate(track.sourceDsdRate);
        return MainActivity.rate(track.sampleRate) + (track.bitsPerSample > 0 ? " · " + UiStrings.f("%1$s 位", track.bitsPerSample) : "");
    }

    private void renderUsbNotice(LinearLayout card, PlayerUi ui) {
        usbFormatNotice = ui.label("", 13, ui.muted, false);
        usbFormatNotice.setTag("studio-usb-format-notice");
        usbFormatNotice.setPadding(0, ui.dp(6), 0, 0);
        usbFormatNotice.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        usbFormatNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        usbFormatNotice.setVisibility(View.GONE);
        card.addView(usbFormatNotice);
        updatePlaybackFacts(activity.playback());
    }

    private LinearLayout studioLine(LinearLayout parent, String icon, String title, String summary, Runnable action) {
        PlayerUi ui = activity.ui();
        LinearLayout row = (LinearLayout) activity.line(parent, icon, title, summary, null);
        row.addView(ui.icon("forward", ui.muted), ui.size(30, 34));
        ui.click(row, null, action);
        return row;
    }

    private void renderOutputHeading(LinearLayout parent, PlayerUi ui) {
        LinearLayout heading = ui.row();
        heading.addView(ui.label(UiStrings.t("输出与处理"), 18, ui.ink, true), ui.weight());
        LinearLayout signal = ui.row();
        signal.setTag("studio-signal-chain");
        signal.setMinimumHeight(ui.dp(48));
        signal.addView(ui.label(UiStrings.t("信号链"), 13, ui.muted, false));
        signal.addView(ui.icon("forward", ui.muted), ui.size(30, 34));
        ui.click(signal, null, activity::signalChain);
        heading.addView(signal);
        parent.addView(heading);
    }

    View landscapeModeStrip(PlayerUi palette) {
        if (!activity.studioModeActive()) return null;
        return buildModeStrip(palette, activity.studioSettings(activity.bank()), true);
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
            chip.setMinimumHeight(ui.dp(48));
            modes.addView(chip, new LinearLayout.LayoutParams(0, -1, 1));
        }
    }

    private void renderQuantizationControls(LinearLayout card, PlayerUi ui, StudioBank config,
                                            boolean dsd, boolean paired, int availableWidth) {
        ui.gap(card, 7);
        ui.rule(card);
        ui.gap(card, 4);
        String firstTag = dsd ? "studio-sdm-modulator" : "studio-dither";
        String firstLabel = dsd ? UiStrings.t("调制器 / 噪声整形") : UiStrings.t("抖动");
        String firstValue = dsd ? modulatorName(config.effects.optString("sdmModulator", "dsd5"))
                : quantName(dither(config));
        Runnable firstAction = dsd ? () -> chooseSdmShape(config) : () -> chooseQuant(config, false);
        String secondTag = dsd ? "studio-sdm-dither" : "studio-noise-shaping";
        String secondLabel = dsd ? UiStrings.t("调制器抖动") : UiStrings.t("噪声整形");
        String secondValue = dsd ? sdmDitherName(config.effects.optString("sdmDither", "auto"))
                : quantName(shaping(config));
        Runnable secondAction = dsd ? () -> chooseSdmDither(config) : () -> chooseQuant(config, true);

        if (paired || availableWidth >= 340) {
            LinearLayout row = ui.row();
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.addView(cardSettingCell(ui, firstTag, firstLabel, firstValue, firstAction),
                    new LinearLayout.LayoutParams(0, -2, 1));
            ui.gap(row, 10);
            row.addView(cardSettingCell(ui, secondTag, secondLabel, secondValue, secondAction),
                    new LinearLayout.LayoutParams(0, -2, 1));
            card.addView(row, ui.size(-1, -2));
        } else {
            card.addView(cardSettingCell(ui, firstTag, firstLabel, firstValue, firstAction), ui.size(-1, -2));
            ui.gap(card, 4);
            ui.rule(card);
            ui.gap(card, 4);
            card.addView(cardSettingCell(ui, secondTag, secondLabel, secondValue, secondAction), ui.size(-1, -2));
        }
    }

    private LinearLayout cardSettingCell(PlayerUi ui, String tag, String label, String value, Runnable action) {
        LinearLayout cell = ui.row();
        cell.setTag(tag);
        cell.setMinimumHeight(ui.dp(48));
        cell.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout text = ui.stack();
        text.setPadding(0, ui.dp(4), 0, ui.dp(4));
        text.addView(ui.label(label, 12, ui.muted, false));
        ui.gap(text, 3);
        text.addView(ui.oneLine(value, 15, ui.ink, true));
        cell.addView(text, ui.weight());
        cell.addView(ui.icon("forward", ui.muted), ui.size(24, 28));
        ui.click(cell, label, action);
        return cell;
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

    private void renderHeading(LinearLayout page) {
        ListeningMode listening = ListeningMode.current(activity);
        String bankLabel = activity.bankLabel(activity.bank());
        String bankSummary = listening == ListeningMode.CUSTOM
                ? UiStrings.f("使用中 · %1$s", bankLabel)
                : bankLabel + " · " + UiStrings.f("当前聆听 · %1$s", listening.label());
        studioLine(page, null, UiStrings.t("参数组"), bankSummary, this::bankMenu).setTag("studio-bank");
    }

    private void chooseReplayGain(StudioBank config) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("响度一致（ReplayGain）"));
        String selected = ReplayGain.mode(config.effects);
        sheet.option(UiStrings.t("关闭"), UiStrings.t("保留音源音量"), ReplayGain.OFF.equals(selected),
                () -> saveEffect(config, ReplayGain.KEY, ReplayGain.OFF));
        sheet.option(UiStrings.t("按曲目"), UiStrings.t("应用曲目增益标签"), ReplayGain.TRACK.equals(selected),
                () -> saveEffect(config, ReplayGain.KEY, ReplayGain.TRACK));
        sheet.option(UiStrings.t("按专辑"), UiStrings.t("使用专辑增益和峰值，保留曲目原有响度差"), ReplayGain.ALBUM.equals(selected),
                () -> saveEffect(config, ReplayGain.KEY, ReplayGain.ALBUM));
        activity.hint(sheet.body, UiStrings.t("仅适用于 PCM 音乐台。没有对应标签时保持原音，且无峰值标签时不提高音量。峰值保护以音源标签为依据，EQ 与滤波仍需留余量。"));
        sheet.present();
    }

    private static String replayGainLabel(String mode) {
        return ReplayGain.ALBUM.equals(mode) ? UiStrings.t("按专辑") : ReplayGain.TRACK.equals(mode) ? UiStrings.t("按曲目") : UiStrings.t("关闭");
    }

    private void chooseAuditionFilter(StudioBank config, MusicLibrary.Track track) {
        if (!FilterAudition.available(activity)) {
            activity.toast(UiStrings.t("请先暂停本机播放，并使用 Android 共享输出")); return;
        }
        if (track == null || track.sampleRate <= 0 || track.sourceDsdRate > 0) {
            activity.toast(UiStrings.t("请选择一首采样率已识别的 WAV 或 FLAC")); return;
        }
        int factor = config.multiplier == 1 ? 2 : config.multiplier;
        if ((long) track.sampleRate * factor > 192000) {
            activity.toast(UiStrings.t("请选不超过 192 kHz 的 PCM 升频倍率")); return;
        }
        String[] choices = available(track.sampleRate, factor);
        if (choices.length < 2 || !Arrays.asList(choices).contains(config.preset)) {
            activity.toast(UiStrings.t("请先选择当前音源可用的 PCM 滤波器")); return;
        }
        PlayerSheet compare = new PlayerSheet(activity, UiStrings.t("滤波 A/B 试听"));
        activity.line(compare.body, null, UiStrings.t("滤波 A"), config.preset, null);
        compare.option(UiStrings.t("选择滤波 B"), UiStrings.t("选另一种滤波器生成同一个短片段"), false,
                () -> showFilterPicker(config, config.preset, track, choices, other -> {
                    if (filterAudition != null) filterAudition.dismiss();
                    filterAudition = FilterAudition.show(activity, track, factor, config.preset, other, config.effects);
                }));
        activity.hint(compare.body, UiStrings.f("试听目标 %1$s。使用共享输出和共同的 24 位 PCM 设置。", MainActivity.rate(track.sampleRate * factor)));
        compare.present();
    }

    private static String sdm(StudioBank config) {
        return config.effects.optString("sdmPreset", "poly-sinc-short-2s");
    }

    private static String modulatorName(String code) {
        if ("ec7".equals(code))
            return UiStrings.t("EC · 七阶");
        if ("ec5".equals(code))
            return UiStrings.t("EC · 五阶");
        return UiStrings.t("标准 DSD · 五阶");
    }
    private static String sdmDitherName(String code) {
        if(code.startsWith("custom:")) return "手动";
        return "off".equals(code) ? UiStrings.t("关闭") : "light".equals(code) ? UiStrings.t("轻度") : UiStrings.t("自动");
    }
    private void chooseSdmShape(StudioBank config) {
        PlayerSheet menu = new PlayerSheet(activity, UiStrings.t("SDM 调制器 / 噪声整形"));
        for (String code : NativeDsp.supportedSdmModulatorNames(config.dsdMultiple)) {
            menu.option(modulatorName(code), "", code.equals(config.effects.optString("sdmModulator", "dsd5")),
                    () -> {
                        String d=config.effects.optString("sdmDither");
                        if(code.startsWith("ec") && d.startsWith("custom:") && !d.startsWith("custom:100000:"))
                            activity.toast("EC 自动决定拐点，请先恢复默认拐点");
                        else saveEffect(config,"sdmModulator",code);
                    });
        }
        menu.present();
    }
    private void chooseSdmDither(StudioBank config) {
        PlayerSheet menu = new PlayerSheet(activity, UiStrings.t("调制器抖动"));
        menu.option("手动设置拐点与抖动", "选其他档位将恢复默认拐点",
                config.effects.optString("sdmDither").startsWith("custom:"), () -> editModulation(config));
        for (String code : new String[] {"auto", "off", "light"}) {
            menu.option(sdmDitherName(code), "", code.equals(config.effects.optString("sdmDither", "auto")),
                    () -> saveEffect(config, "sdmDither", code));
        }
        menu.present();
    }
    private void editModulation(StudioBank c) {
        String mode=c.effects.optString("sdmDither","auto");
        double khz=100,lsb="off".equals(mode)?0:"light".equals(mode)?.00025:.0005;
        String[] parts=mode.split(":");
        if(parts.length==3)try {
            khz=Integer.parseInt(parts[1])/1000.0;
            lsb=Integer.parseInt(parts[2])/1000000.0;
        }catch(NumberFormatException ignored){}
        LinearLayout body=editor(activity.ui());
        boolean ec=c.effects.optString("sdmModulator").startsWith("ec");
        EditText corner=ec?null:numberField(body,"噪声整形拐点 · 100–200 kHz",khz);
        if(ec)body.addView(activity.ui().label("EC 自动设计拐点。",13,activity.ui().muted,false));
        EditText noise=numberField(body,"抖动 · 0–0.001 LSB，保留 6 位小数",lsb);
        PlayerDialog d=activity.dialog().setTitle("DSD 调制参数").setView(body).setNegativeButton("取消",null)
                .setPositiveButton("保存",null).create();
        d.setOnShowListener(v->d.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(w->{
            Double a=ec?Double.valueOf(100):number(corner,100,200,false);
            Double b=number(noise,0,.001,false);
            if(a==null||b==null)return;
            d.dismiss();
            saveEffect(c,"sdmDither","custom:"+Math.round(a*1000)+":"+Math.round(b*1000000));
        }));
        d.show();
    }
    private void saveEffect(StudioBank config, String key, Object value) {
        JSONObject next = copy(config);
        put(next, key, value);
        activity.saveBank(config.withPcm(config.multiplier, config.preset, next));
    }

    private void bankMenu() {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("参数组"));
        for (int i = 0; i < BANKS.length; i++) {
            int slot = i;
            StudioBank c = activity.studioSettings(i);
            String detail = c.bypass ? UiStrings.t("原音直通")
                    : c.dsdMode ? "DSD" + c.dsdMultiple + " · " + sdm(c) : c.multiplier + "× · " + c.preset;
            if (ListeningMode.current(activity) == ListeningMode.CUSTOM && activity.appliedBank() == i) detail = UiStrings.f("已激活 · %1$s", detail);
            sheet.option(activity.bankLabel(i), detail,
                    activity.bank() == i, () -> activity.selectBank(slot));
        }
        sheet.option(UiStrings.t("重命名当前组"), activity.bankLabel(activity.bank()), false, this::renameBank);
        sheet.option(UiStrings.t("对比参数组"), UiStrings.t("查看四组设置"), false, this::compare);
        sheet.present();
    }

    private void renameBank() {
        int slot = activity.bank();
        PlayerUi ui = activity.ui();
        PlayerSheet editor = new PlayerSheet(activity, UiStrings.f("重命名 %1$s 组", BANKS[slot]));
        EditText input = ui.input(UiStrings.t("输入名称"));
        input.setSingleLine(); input.setTextColor(ui.ink); input.setHintTextColor(ui.muted);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(24)});
        input.setContentDescription(UiStrings.t("参数组名称")); input.setHint(UiStrings.t("输入名称"));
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
        PlayerSheet sheet = new PlayerSheet(activity, config.dsdMode ? UiStrings.t("DSD 倍率") : UiStrings.t("PCM 升频倍率"));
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
                else for (int n : new int[] {64, 128, 256, 512, 1024}) {
                    if (track != null && n <= track.sourceDsdLevel) continue;
                    if ((LocalAudio.dsdExportMask(format.rate, format.channels) & bitForDsd(n)) == 0)
                        continue;
                    sheet.option("DSD" + n, MainActivity.dsdRate(format.rate * n),
                            config.dsdMultiple == n, () -> changeSdm(config, format, n, config.effects.optInt("twoStage")));
                }
            }
        } else {
            sheet.option("跨族或固定采样率","先转换整首曲目，再启动播放",config.effects.has("clockRate"),()->clockRate(config));
            for (int n : new int[] {1, 2, 4, 8, 16, 32}) {
                String[] supported = n == 1 ? new String[] {config.preset} : available(input, n);
                if (supported.length == 0)
                    continue;
                sheet.option(n == 1 ? UiStrings.t("原采样率") : n + "×", MainActivity.rate(input * n), !config.effects.has("clockRate")&&config.multiplier == n,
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
        if ("none".equals(name))
            return UiStrings.t("关闭");
        if ("auto".equals(name))
            return UiStrings.t("自动");
        if ("shaped".equals(name))
            return UiStrings.t("高通抖动");
        return name;
    }
    private void chooseQuant(StudioBank c, boolean shape) {
        PlayerSheet sheet = new PlayerSheet(activity, shape ? UiStrings.t("噪声整形") : UiStrings.t("抖动"));
        int valid = c.effects.optInt("validBits", 0);
        if (valid == 0)
            valid = c.effects.optInt("outputBits", 0);
        if (valid == 0) {
            MusicLibrary.Track song = activity.pcmStudioSource();
            valid = song != null && song.bitsPerSample >= 16 ? song.bitsPerSample : 24;
        }
        List<String> allowed = Arrays.asList(shaperOptions(valid));
        String[] choices = shape ? new String[] {"none", "NS1", "NS4", "NS5", "NS9", "LNS15"}
                                 : new String[] {"none", "auto", "RPDF", "TPDF", "Gauss1", "shaped"};
        for (String choice : choices) {
            if (!allowed.contains(choice))
                continue;
            String caption = "auto".equals(choice) ? UiStrings.t("按有效位深和 PCM 采样率决定抖动，保留所选整形") : "";
            boolean selected = choice.equals(shape ? shaping(c) : dither(c));
            sheet.option(quantName(choice), caption, selected, () -> {
                if (selected)
                    return;
                JSONObject next = copy(c);
                next.remove("shaper");
                put(next, "dither", shape ? dither(c) : choice);
                put(next, "noiseShaping", shape ? choice : shaping(c));
                activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
            });
        }
        sheet.present();
    }

    private String eqCaption(StudioBank c) {
        return eqSummary(c);
    }
    private void equalizers(StudioBank c) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("均衡器"));
        sheet.option(UiStrings.t("均衡器预设库"), "16", false, () -> EqSlots.show(activity,activity.bank()));
        sheet.option(UiStrings.t("参数均衡器（PEQ）"), eqSummary(c), false, () -> editEq(c, false));
        sheet.option(UiStrings.t("导入耳机 EQ"), UiStrings.t("搜索耳机型号"), false, () -> headphoneCatalog(c));
        sheet.option(UiStrings.t("导入 PEQ"), UiStrings.t("打开参数文件"), false, () -> activity.pickAudio(MainActivity.EQ_IMPORT, false));
        sheet.present();
    }
    private void editEq(StudioBank c, boolean headphone) {
        int slot = activity.bank();
        PlaybackService.State playing = activity.playback();
        MusicLibrary.Track source = c.dsdMode ? activity.dsfSource() : activity.pcmStudioSource();
        MusicLibrary.Track audible = playing == null || !playing.playing ? null : playing.track;
        int rate = audible != null ? audible.sampleRate : source != null ? source.sampleRate : 0;
        EqEditorDialog.show(activity, activity.ui(), c.effects, headphone, activity.bankLabel(slot), rate,
                changed -> activity.saveImportedBank(slot, c.withPcm(c.multiplier, c.preset, changed)),
                audible == null || ListeningMode.current(activity) != ListeningMode.CUSTOM ? null : changed -> activity.auditionEq(audible.id, changed), activity::endEqPreview,
                () -> activity.pickAudio(headphone ? MainActivity.HEADPHONE_IMPORT : MainActivity.EQ_IMPORT, false));
    }
    private void headphoneCatalog(StudioBank c) {
        int slot = activity.bank();
        HeadphoneCatalog.show(activity, c.effects, changed -> {
            JSONObject hp = changed.optJSONObject("headphoneEq");
            if (hp != null) replaceEq(slot, hp.optJSONArray("eq"), hp.optDouble("eqPreampDb", 0));
        });
    }

    private void replaceEq(int slot, JSONArray bands, double preamp) {
        StudioBank current = activity.studioSettings(slot);
        JSONObject next = copy(current);
        EqPresetText.nativeGain(next.optDouble("volumeDb", 0), next.optDouble("headroomDb", 0), preamp);
        next.remove("headphoneEq");
        put(next, "eq", bands == null ? new JSONArray() : bands);
        put(next, "eqPreampDb", preamp);
        activity.saveImportedBank(slot, current.withPcm(current.multiplier, current.preset, next));
    }

    void importHeadphone(Uri uri) {
        int slot = activity.bank();
        EqImport.previewHeadphone(activity, uri, result -> {
            StudioBank c = activity.studioSettings(slot);
            activity.saveImportedBank(slot, c.withPcm(c.multiplier, c.preset, result.headphoneEffects(c.effects)));
        });
    }

    private void advanced(StudioBank c, MusicLibrary.Track track, int input) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("高级音频设置"));
        sheet.option("本组输出设备",c.effects.optString("boundName","跟随设备页"),false,()->routes(c));
        if(!c.dsdMode){
            sheet.option("声道与微调","按设备输出或折叠为立体声",false,()->channels(c));
            sheet.option("输出缓冲与渐变","系统音轨缓冲 · PCM 曲首曲尾",false,()->timing(c));
        }
        sheet.option("波形选段循环","对当前歌曲选段，切换 A–D 组时保留",false,()->LoopEditor.show(activity));
        int stages = c.effects.optInt("twoStage");
        sheet.option(UiStrings.t("两段升频"),
                stages == 0           ? UiStrings.t("自动 · 遵循滤波预设")
                        : stages == 1 ? UiStrings.t("一级")
                                      : UiStrings.t("两级"),
                false, () -> stages(c));
        sheet.option(UiStrings.t("滤波加速"), backendName(c), false, () -> chooseBackend(c));
        if (!c.dsdMode) {
            sheet.option(UiStrings.t("DAC 有效位深"),
                    c.effects.optInt("validBits") == 0 ? UiStrings.t("自动") : UiStrings.f("%1$s 位", c.effects.optInt("validBits")), false,
                    () -> bits(c, track));
            sheet.option(UiStrings.t("音量与余量"), volumeSummary(c), false, () -> volume(c));
            sheet.option(UiStrings.t("耳机交叉馈送"), crossName(c), false, () -> crossfeed(c));
            sheet.option("耳机脉冲响应", HeadphoneIr.summary(c.effects.optJSONObject("headphoneIr")), false, () -> chooseIr(c));
            toggle(sheet, c, "loudness", "低音量等响度补偿",
                    "按本组音量补偿，0 dB 无提升。降至 −30 dB 时低音提升 6 dB、高音提升 3 dB。系统音量不参与计算。");
            toggle(sheet, c, "isp", "插值峰值保护",
                    "试听先检查开头 10 秒，离线导出检查全曲。发现超峰最多衰减 3 dB，无法保证后续处理不削波。");
            sheet.option("老录音降噪", cleanupLabel(c), false, () -> cleanup(c));
            sheet.option(UiStrings.t("响度一致（ReplayGain）"), replayGainLabel(ReplayGain.mode(c.effects)), false,
                    () -> chooseReplayGain(c));
            if (c.multiplier > 1) {
                sheet.option("阻带与过渡带","调节 PCM 滤波器设计目标",false,()->editFilter(c));
                sheet.option("测量滤波曲线","实际系数 · 频响与群延迟",false,()->FirChart.show(activity,c,input));
                sheet.option(UiStrings.t("滤波抽头"),
                        c.effects.optInt("taps") == 0 ? UiStrings.t("自动") : String.valueOf(c.effects.optInt("taps")), false,
                        () -> editTaps(c));
                if (phaseValues(input, c).length > 0)
                    sheet.option(UiStrings.t("混合相位"), UiStrings.t("调整线性与最小相位的比例"), false, () -> phase(c, input));
            }
        }
        if (!c.dsdMode) {
            sheet.option(UiStrings.t("滤波 A/B 试听"), UiStrings.t("同一短片段 · 可随机盲听"), false,
                    () -> chooseAuditionFilter(c, track));
        }
        if (c.dsdMode && LocalAudio.isDsd64Source(track)) {
            if (c.dsdMultiple == 1024) {
                String execution = StudioBank.sdmExecution(c.effects);
                sheet.option(UiStrings.t("DSD 流式调制运算"), "reference".equals(execution) ? UiStrings.t("参考运算") : UiStrings.t("自动"),
                        false, () -> chooseSdmExecution(c, execution));
            }
        }
        sheet.present();
    }
    private void chooseSdmExecution(StudioBank config, String active) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("DSD 流式调制运算"));
        sheet.option(UiStrings.t("自动"), UiStrings.t("标准 5 阶与自动抖动的 DSD1024 条件满足时使用更快的运算"),
                !"reference".equals(active), () -> saveSdmExecution(config, false));
        sheet.option(UiStrings.t("参考运算"), UiStrings.t("使用原版的反馈运算次序"),
                "reference".equals(active), () -> saveSdmExecution(config, true));
        sheet.present();
    }

    private void saveSdmExecution(StudioBank config, boolean reference) {
        JSONObject effects = copy(config);
        if (reference) put(effects, "sdmExecution", "reference");
        else effects.remove("sdmExecution");
        activity.saveBank(config.withPcm(config.multiplier, config.preset, effects));
    }

    private void stages(StudioBank c) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("两段升频"));
        LocalAudio.PcmSource pcm = c.dsdMode ? metadata(activity.dsfSource()) : null;
        String[] names = {UiStrings.t("自动"), UiStrings.t("一级"), UiStrings.t("两级")};
        for (int i = 0; i < names.length; i++) {
            final int v = i;
            if (v == 2 && !c.dsdMode && c.multiplier < 8)
                continue;
            sheet.option(names[i], i == 0 ? UiStrings.t("由滤波器与倍率决定") : "", c.effects.optInt("twoStage") == v, () -> {
                if (c.dsdMode) {
                    changeSdm(c, pcm, c.dsdMultiple, v);
                    return;
                }
                JSONObject next = copy(c);
                if (v == 0)
                    next.remove("twoStage");
                else
                    put(next, "twoStage", v);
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

    private void exportStatus(LinearLayout section) {
        if (!activity.exportEvidence().isEmpty()) activity.hint(section, activity.exportEvidence());
        if (activity.exportPending()) section.addView(activity.ui().chip(UiStrings.t("取消导出"), false, activity::cancelExport));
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
        if (playbackFacts == null)
            return;
        String detail = state == null || state.track == null    ? ""
                : state.error != null && !state.error.isEmpty() ? state.error
                : state.preparing || state.buffering            ? state.message
                : state.playing                                 ? UiStrings.f("正在播放 · %1$s", state.track.title)
                : state.paused                                  ? UiStrings.t("已暂停")
                                                                : "";
        playbackFacts.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        if (!detail.contentEquals(playbackFacts.getText()))
            playbackFacts.setText(detail);
        if (stopAudition != null) {
            boolean working = state != null && (state.preparing || state.buffering || state.scanning);
            boolean active = working || (state != null && (state.playing || state.paused));
            int visibility = active ? View.VISIBLE : View.GONE;
            if (visibility != stopAudition.getVisibility())
                stopAudition.setVisibility(visibility);
            String label = working ? UiStrings.t("取消试听") : UiStrings.t("停止试听");
            if (!label.contentEquals(stopAudition.getText()))
                stopAudition.setText(label);
        }
    }

    private void routes(StudioBank c) {
        PlayerSheet sheet=new PlayerSheet(activity,"绑定 "+(char)('A'+activity.bank())+" 组输出");
        String key=c.effects.optString("boundRoute","");
        activity.hint(sheet.body,"设备缺席或系统未按指定路由输出时停止播放。USB 独占需先在设备页连接并授权。");
        sheet.option("跟随设备页","解除本组绑定",key.isEmpty(),()->bind(c,"",""));
        String usb=activity.bankUsbKey();
        if(!usb.isEmpty()){
            String name="USB 独占 · "+activity.bankUsbName();
            sheet.option(name,"仅在设备页选中同一台 DAC 时播放",usb.equals(key),()->bind(c,usb,name));
        }
        var manager=activity.getSystemService(android.media.AudioManager.class);
        for(var d:manager.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)){
            String id=OutputPolicy.key(d);
            String name=RoutedAudioDevice.update(RoutedAudioDevice.UNKNOWN,d).label();
            sheet.option(name,"Android · #"+d.getId(),key.equals(id),()->bind(c,id,name));
        }
        sheet.present();
    }
    private void bind(StudioBank c,String id,String label){
        JSONObject e=copy(c);
        if(id.isEmpty()){e.remove("boundRoute");e.remove("boundName");}
        else{put(e,"boundRoute",id);put(e,"boundName",label);}
        activity.saveBank(c.withPcm(c.multiplier,c.preset,e));
    }
    private void channels(StudioBank c){
        PlayerSheet s=new PlayerSheet(activity,"声道输出");
        boolean force=c.effects.optBoolean("stereoOnly");
        activity.hint(s.body,"原采样率的整数 PCM 可按设备输出多声道。设备不支持或启用双声道处理时折叠为立体声。微调只作用于最终输出声道，原生 DSD 不受影响。");
        s.option("自动识别","",!force,()->saveEffect(c,"stereoOnly",false));
        s.option("始终输出立体声","",force,()->saveEffect(c,"stereoOnly",true));
        String[] names={"前左","前右","中置","低音","后左","后右","侧左","侧右"};
        org.json.JSONArray values=c.effects.optJSONArray("channelDb");
        for(int i=0;i<8;i++){
            int ch=i;double old=values==null?0:values.optDouble(i,0);
            s.option(names[i],old+" dB",false,()->{
                LinearLayout body=editor(activity.ui());
                EditText f=numberField(body,"输出增益 · −30 至 0 dB",old);
                PlayerDialog d=activity.dialog().setTitle(names[ch]).setView(body).setNegativeButton("取消",null)
                        .setPositiveButton("保存",null).create();
                d.setOnShowListener(v->d.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(w->{
                    Double gain=number(f,-30,0,true);if(gain==null)return;
                    org.json.JSONArray db=new org.json.JSONArray();
                    for(int j=0;j<8;j++)db.put((Object)(j==ch?gain.doubleValue():values==null?0:values.optDouble(j,0)));
                    d.dismiss();saveEffect(c,"channelDb",db);
                }));
                d.show();
            });
        }
        s.option("重置全部声道","",false,()->saveEffect(c,"channelDb",null));s.present();
    }
    private void timing(StudioBank c){
        LinearLayout body=editor(activity.ui());
        EditText buffer=numberField(body,"Android 缓冲 · 20–500 ms，留空自动",c.effects.optDouble("bufferMs",Double.NaN));
        EditText fade=numberField(body,"PCM 淡入淡出 · 0–500 ms，优先于自动过渡",c.effects.optInt("fadeMs"));
        PlayerDialog d=activity.dialog().setTitle("输出缓冲与渐变").setView(body)
                .setNegativeButton("取消",null).setPositiveButton("保存",null).create();
        d.setOnShowListener(v->d.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(w->{
            Double a=number(buffer,20,500,true),b=number(fade,0,500,true);
            if(a==null||b==null)return;
            JSONObject e=copy(c);
            put(e,"bufferMs",a==0?null:Math.round(a));put(e,"fadeMs",b==0?null:Math.round(b));
            d.dismiss();activity.saveBank(c.withPcm(c.multiplier,c.preset,e));
        }));
        d.show();
    }
    private void clockRate(StudioBank c){
        PlayerSheet s=new PlayerSheet(activity,"PCM 目标采样率");
        activity.hint(s.body,"使用独立的采样率转换滤波器，先缓存整首。设备不支持时可能以较低采样率试听，实际值见信号链。");
        int current=c.effects.optInt("clockRate");
        s.option("切换 44.1 / 48 kHz 系列","保持原倍率",current==-1,()->saveClock(c,-1));
        for(int rate:OutputPolicy.rates)s.option(MainActivity.rate(rate),"固定",current==rate,()->saveClock(c,rate));
        s.present();
    }
    private void saveClock(StudioBank c,int rate){
        JSONObject e=copy(c);
        for(String field:new String[]{"twoStage","taps","phaseMix","firAtten","firTransition"})e.remove(field);
        put(e,"clockRate",rate);
        activity.saveBank(c.withPcm(1,c.preset,e));
    }
    private void editFilter(StudioBank c) {
        LinearLayout body=editor(activity.ui());
        body.addView(activity.ui().label("留空恢复预设。目标能否达到取决于窗函数与抽头数，请查看测量曲线。",13,activity.ui().muted,false));
        EditText atten=numberField(body,"阻带衰减 · 60–240 dB",c.effects.optDouble("firAtten",Double.NaN));
        EditText trans=numberField(body,"过渡带 · 0.5–30%",100*c.effects.optDouble("firTransition",Double.NaN));
        PlayerDialog d=activity.dialog().setTitle("滤波器细调").setView(body).setNegativeButton("取消",null)
                .setPositiveButton("保存",null).create();
        d.setOnShowListener(v->d.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(w->{
            Double a=number(atten,60,240,true),b=number(trans,.5,30,true);
            if(a==null||b==null)return;
            JSONObject e=copy(c);
            if(a==0)e.remove("firAtten");else put(e,"firAtten",a);
            if(b==0)e.remove("firTransition");else put(e,"firTransition",b/100);
            d.dismiss();activity.saveBank(c.withPcm(c.multiplier,c.preset,e));
        }));
        d.show();
    }
    private void editTaps(StudioBank config) {
        PlayerUi ui = activity.ui();
        LinearLayout body = editor(ui);
        body.addView(ui.label(UiStrings.t("抽头预算控制滤波器长度，各级实际系数随窗函数和倍率确定。"), 13, ui.muted, false));
        int current = config.effects.optInt("taps", 0);
        EditText field = numberField(body, UiStrings.t("整数 1024–4194304 · 留空由滤波器自动选择"), current == 0 ? Double.NaN : current);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        PlayerDialog dialog = activity.dialog().setTitle(UiStrings.t("原型抽头预算")).setView(body)
                .setNegativeButton(UiStrings.t("取消"), null).setPositiveButton(UiStrings.t("保存"), null).create();
        dialog.setOnShowListener(d -> dialog.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String text = field.getText().toString().trim();
            int taps = 0;
            if (!text.isEmpty()) {
                try { taps = Integer.parseInt(text); } catch (NumberFormatException ignored) {}
                if (taps < 1024 || taps > 4194304) { ui.inputError(field, UiStrings.t("请输入 1024–4194304 的整数或留空")); return; }
            }
            JSONObject next = copy(config);
            if (taps == 0) next.remove("taps"); else put(next, "taps", taps);
            dialog.dismiss();
            activity.saveBank(config.withPcm(config.multiplier, config.preset, next));
        }));
        dialog.show();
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
        // Finish and persist the one-time check even if the first activity is recreated.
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

    private String backendName(StudioBank config) {
        return "cpu".equals(config.effects.optString("pcmBackend", "cpu")) ? "CPU" : "CPU + GPU";
    }

    private void chooseBackend(StudioBank config) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("滤波加速"));
        boolean cpu = backendName(config).equals("CPU");
        boolean tested = android.os.Build.FINGERPRINT.equals(gpuPrefs().getString("testedBuild", ""));
        boolean supportsGpu = tested && gpuPrefs().getBoolean("supported", false);
        sheet.option("CPU", UiStrings.t("使用处理器完成滤波"), cpu, () -> saveEffect(config, "pcmBackend", "cpu"));
        sheet.option("CPU + GPU", supportsGpu ? UiStrings.t("由图形处理器协助适用的滤波级")
                : tested ? UiStrings.t("当前驱动未通过检测，使用 CPU") : UiStrings.t("正在后台检测驱动"), !cpu, () -> {
            if (supportsGpu) saveEffect(config, "pcmBackend", "adreno");
            else activity.toast(tested ? UiStrings.t("当前驱动使用 CPU 滤波") : UiStrings.t("首次驱动检测正在进行"));
        });
        sheet.present();
    }

    private void selectFactor(StudioBank config, int factor, String[] available) {
        if (available.length == 0) return;
        String preset = Arrays.asList(available).contains(config.preset) ? config.preset : available[0];
        JSONObject effects = copy(config);
        effects.remove("clockRate");
        if (config.multiplier != factor || !preset.equals(config.preset)) effects.remove("phaseMix");
        if (factor == 1) {effects.remove("taps");effects.remove("firAtten");effects.remove("firTransition");}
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
                    .append("\n").append(volumeSummary(config)).append(UiStrings.t(" · 交叉馈送 ")).append(crossName(config))
                    .append(UiStrings.t(" · 均衡 ")).append(eqSummary(config))
                    .append("\n").append(precisionSummary(config));
            if (config.effects.has("phaseMix")) output.append(UiStrings.t(" · 相位 ")).append(config.effects.optDouble("phaseMix"));
        }
        activity.dialog().setTitle(UiStrings.t("参数组对照")).setMessage(output).setPositiveButton(UiStrings.t("完成"), null).show();
    }

    private void volume(StudioBank config) {
        PlayerUi ui = activity.ui();
        LinearLayout editor = editor(ui);
        EditText volume = numberField(editor, UiStrings.t("音量（−60 至 0 dB）"), config.effects.optDouble("volumeDb", 0));
        EditText headroom = numberField(editor, UiStrings.t("预留余量（0 至 24 dB）"), config.effects.optDouble("headroomDb", 0));
        editor.addView(ui.label(UiStrings.t("预留余量会按设定值衰减音量。"), 12, ui.muted, false));
        PlayerDialog dialog = activity.dialog().setTitle(UiStrings.t("音量与余量")).setView(editor)
                .setNegativeButton(UiStrings.t("取消"), null).setPositiveButton(UiStrings.t("保存"), null).create();
        dialog.setOnShowListener(d -> dialog.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            Double db = number(volume, -60, 0, true), spare = number(headroom, 0, 24, true);
            if (db == null || spare == null) return;
            JSONObject copy = copy(config);
            put(copy, "volumeDb", db); put(copy, "headroomDb", spare);
            dialog.dismiss(); activity.saveBank(config.withPcm(config.multiplier, config.preset, copy));
        }));
        dialog.show();
    }

    private void crossfeed(StudioBank config) {
        int active = Math.max(0, Arrays.asList(CROSS_CODES).indexOf(config.effects.optString("crossfeed", "off")));
        activity.dialog().setTitle(UiStrings.t("耳机交叉馈送 · 双声道"))
                .setSingleChoiceItems(UiStrings.labels(CROSS_NAMES), active, (dialog, index) -> {
                    if (index == 3) { dialog.dismiss(); editTuning(config, true); return; }
                    JSONObject copy = copy(config); put(copy, "crossfeed", CROSS_CODES[index]);
                    dialog.dismiss(); activity.saveBank(config.withPcm(config.multiplier, config.preset, copy));
                }).setNegativeButton(UiStrings.t("取消"), null).show();
    }

    private void toggle(PlayerSheet sheet, StudioBank c, String key, String title, String note) {
        boolean on = c.effects.optBoolean(key);
        sheet.option(title, on ? "开启" : "关闭", false,
                () -> activity.dialog().setTitle(title).setMessage(note).setNegativeButton("取消", null)
                        .setPositiveButton(on ? "关闭" : "开启", (d, i) -> {
                            JSONObject e = copy(c);
                            if (on) e.remove(key); else put(e, key, true);
                            activity.saveBank(c.withPcm(c.multiplier, c.preset, e));
                        }).show());
    }

    private static String cleanupLabel(StudioBank c) {
        int mode = c.effects.optInt("cleanup");
        return mode == 1 ? "自动 · 最多 1 dB" : mode == 2 ? "手动 · 最多 " + c.effects.optDouble("noiseMax", 6) + " dB" : "关闭";
    }

    private void cleanup(StudioBank c) {
        activity.dialog().setTitle("老录音降噪").setSingleChoiceItems(
                new String[]{"关闭", "自动估算底噪 · 最多 1 dB", "手动设置"}, c.effects.optInt("cleanup"), (d, i) -> {
                    d.dismiss();
                    if (i == 2) { editTuning(c, false); return; }
                    JSONObject e = copy(c);
                    if (i == 0) e.remove("cleanup"); else put(e, "cleanup", 1);
                    activity.saveBank(c.withPcm(c.multiplier, c.preset, e));
                }).setNegativeButton("取消", null).show();
    }

    private void editTuning(StudioBank c, boolean cross) {
        LinearLayout body = editor(activity.ui());
        EditText a = numberField(body, cross ? "截止频率（300–1200 Hz）" : "噪声底（−144 至 −40 dBFS）",
                cross ? c.effects.optDouble("crossHz", 700) : c.effects.optDouble("noiseFloor", -101.1));
        EditText b = numberField(body, cross ? "对侧声道衰减（3–15 dB）" : "最大降噪（0.1–12 dB）",
                cross ? c.effects.optDouble("crossDb", 12) : c.effects.optDouble("noiseMax", 6));
        EditText strength = cross ? null : numberField(body, "降噪强度（1–100%）", c.effects.optDouble("noiseStrength", .5) * 100);
        PlayerDialog dialog = activity.dialog().setTitle(cross ? "自定义交叉馈送" : "手动降噪").setView(body)
                .setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            Double x = number(a, cross ? 300 : -144, cross ? 1200 : -40, false);
            Double y = number(b, cross ? 3 : .1, cross ? 15 : 12, false);
            if (x == null || y == null) return;
            JSONObject e = copy(c);
            if (cross) {
                put(e, "crossfeed", "custom"); put(e, "crossHz", x); put(e, "crossDb", y);
            } else {
                Double s = number(strength, 1, 100, false);
                if (s == null) return;
                put(e, "cleanup", 2); put(e, "noiseFloor", x); put(e, "noiseMax", y); put(e, "noiseStrength", s / 100);
            }
            dialog.dismiss(); activity.saveBank(c.withPcm(c.multiplier, c.preset, e));
        }));
        dialog.show();
    }

    private void chooseIr(StudioBank c) {
        PlayerSheet sheet = new PlayerSheet(activity, "耳机脉冲响应");
        sheet.option("关闭", "不使用响应文件", !c.effects.has("headphoneIr"), () -> {
            JSONObject e = copy(c); e.remove("headphoneIr");
            activity.saveBank(c.withPcm(c.multiplier, c.preset, e));
        });
        sheet.option("选择 WAV 文件", "须与歌曲采样率相同 · 最多 65536 点 · 自动预留余量",
                false, () -> activity.pickAudio(MainActivity.IR_IMPORT, false));
        sheet.present();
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

    private void phase(StudioBank config, int input) {
        double[] values = phaseValues(input, config);
        if (values.length == 0 && !config.effects.has("phaseMix")) {
            activity.dialog().setTitle(UiStrings.t("混合相位"))
                    .setMessage(input <= 0 ? UiStrings.t("先选择曲目，再查看该采样率组合可用的混合相位。")
                            : UiStrings.t("该采样率组合使用滤波预设的默认相位。"))
                    .setPositiveButton(UiStrings.t("完成"), null).show();
            return;
        }
        String[] labels = new String[values.length + 1]; labels[0] = UiStrings.t("预设默认");
        int selected = 0;
        for (int i = 0; i < values.length; i++) {
            labels[i + 1] = String.format(Locale.ROOT, "%.2f", values[i]);
            if (config.effects.has("phaseMix") && Math.abs(values[i] - config.effects.optDouble("phaseMix")) < 0.00001) selected = i + 1;
        }
        activity.dialog().setTitle(UiStrings.t("混合相位")).setSingleChoiceItems(labels, selected, (dialog, index) -> {
            JSONObject copy = copy(config);
            if (index == 0) copy.remove("phaseMix"); else put(copy, "phaseMix", values[index - 1]);
            dialog.dismiss(); activity.saveBank(config.withPcm(config.multiplier, config.preset, copy));
        }).setNegativeButton(UiStrings.t("取消"), null).show();
    }

    void importEq(android.net.Uri source) {
        int slot = activity.eqImportSlot();
        EqImport.previewReplacement(activity, source, activity.bankLabel(slot), result ->
                replaceEq(slot, result.bands, result.hasPreamp ? result.preampDb : 0));
    }

    private LinearLayout editor(PlayerUi ui) {
        LinearLayout root = ui.stack(); root.setPadding(ui.dp(17), ui.dp(5), ui.dp(17), ui.dp(6)); return root;
    }
    private EditText numberField(LinearLayout parent, String label, double value) {
        PlayerUi ui = activity.ui(); parent.addView(ui.label(label, 13, ui.ink, true));
        EditText input = numberInput(label, value); parent.addView(input); ui.gap(parent, 7); return input;
    }
    private EditText numberInput(String label, double value) {
        EditText input = activity.ui().input(""); input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setContentDescription(label); input.setSingleLine(true); input.setText(Double.isFinite(value)
                ? java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() : ""); return input;
    }
    private Double number(EditText input, double min, double max, boolean blankMeansZero) {
        String value = input.getText().toString().trim().replace(',', '.');
        if (value.isEmpty() && blankMeansZero) return 0.0;
        try {
            double parsed = Double.parseDouble(value);
            if (Double.isFinite(parsed) && parsed >= min && parsed <= max) return parsed;
        } catch (NumberFormatException ignored) {}
        activity.ui().inputError(input, UiStrings.f("请输入 %1$s 至 %2$s 的数值", min, max));
        return null;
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
        return UiStrings.f("%1$s · 抖动 %2$s · 整形 %3$s", (output == 0 ? UiStrings.t("位深随源") : UiStrings.f("%1$s 位 PCM", output))
                + (valid == 0 ? "" : UiStrings.f(" · 有效 %1$s 位", valid)), quantName(dither(config)), quantName(shaping(config)));
    }
    private static String[] shaperOptions(int bits) {
        try { return NativeDsp.supportedPcmShapers(bits); }
        catch (LinkageError error) { return new String[]{"none"}; }
    }

    private void bits(StudioBank c, MusicLibrary.Track track) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("输出位深"));
        int source = track == null ? 0 : track.bitsPerSample;
        int container = c.effects.optInt("outputBits", 0);
        sheet.option(UiStrings.t("PCM 容器"), container == 0 ? UiStrings.t("随源") : UiStrings.f("%1$s 位", container), false, () -> {
            PlayerSheet options = new PlayerSheet(activity, UiStrings.t("PCM 容器位深"));
            for (int bits : new int[] {0, 16, 24, 32})
                options.option(bits == 0 ? UiStrings.t("随源") : UiStrings.f("%1$s 位", bits), "", bits == container, () -> {
                    JSONObject next = copy(c);
                    if (bits == 0)
                        next.remove("outputBits");
                    else
                        put(next, "outputBits", bits);
                    int max = bits == 0 ? source : bits;
                    if (max > 0 && next.optInt("validBits") > max)
                        next.remove("validBits");
                    activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
                });
            options.present();
        });
        int max = container == 0 ? (source >= 16 ? source : 32) : container;
        String current = c.effects.optInt("validBits", 0) == 0 ? UiStrings.t("自动") : UiStrings.f("%1$s 位", c.effects.optInt("validBits"));
        sheet.option(UiStrings.t("DAC 有效位深"), current, false, () -> {
            PlayerSheet options = new PlayerSheet(activity, UiStrings.t("DAC 有效位深"));
            options.option(UiStrings.t("自动"), UiStrings.t("随 PCM 容器"), c.effects.optInt("validBits") == 0, () -> {
                JSONObject next = copy(c);
                next.remove("validBits");
                activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
            });
            for (int n = max; n >= 8; n--) {
                int depth = n;
                options.option(UiStrings.f("%1$s 位", depth), "", c.effects.optInt("validBits") == depth, () -> {
                    JSONObject next = copy(c);
                    put(next, "validBits", depth);
                    activity.saveBank(c.withPcm(c.multiplier, c.preset, next));
                });
            }
            options.present();
        });
        sheet.present();
    }

    private static String volumeSummary(StudioBank config) {
        return String.format(Locale.ROOT, UiStrings.t("音量 %+.1f dB · 余量 %.1f dB"), config.effects.optDouble("volumeDb", 0), config.effects.optDouble("headroomDb", 0));
    }
    private static String crossName(StudioBank config) {
        int index = Math.max(0, Arrays.asList(CROSS_CODES).indexOf(config.effects.optString("crossfeed", "off")));
        if (index == 3) return String.format(Locale.ROOT, "%.1f Hz · %.1f dB",
                config.effects.optDouble("crossHz", 700), config.effects.optDouble("crossDb", 12));
        return UiStrings.t(CROSS_NAMES[index]);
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
            for (int n; (n = input.read(buffer)) != -1;)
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
