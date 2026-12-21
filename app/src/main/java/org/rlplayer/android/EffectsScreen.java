package org.rlplayer.android;

import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Mobile Sound Effects (音效 / EQ 调音台) tab:
 * - 8 EQ preset slots (1..8)
 * - 20-band Parametric EQ with live curve preview, auto-headroom preamp, and full editor
 * - OPRA headphone calibration curve database & file import
 * - External calibration import (APO/REW/AutoEq .txt + JSON)
 * - RLE (人工耳) Mobile docking status & controls
 */
final class EffectsScreen {
    private final MainActivity activity;

    EffectsScreen(MainActivity activity) {
        this.activity = activity;
    }

    void render(LinearLayout container) {
        PlayerUi ui = activity.ui();
        int availableWidth = Math.max(1, activity.contentWidthDp() - 44);
        boolean wide = NowPlayingViewport.useColumns(activity.wide(), availableWidth);
        LinearLayout page = activity.scroll(container);
        if (wide) {
            LinearLayout centered = ui.stack();
            NowPlayingViewport.addWideContent(page, centered, ui, availableWidth, -2);
            page = centered;
        }

        StudioBank activeBank = currentEqTarget();
        JSONObject effects = activeBank.effects;
        String targetLabel = targetLabel();

        // 1. Header summary & master quick bar
        renderOverviewCard(page, ui, activeBank, effects, targetLabel);
        ui.gap(page, 12);

        // 2. 8 EQ Preset Slots
        renderPresetSlotsCard(page, ui, activeBank, effects, wide);
        ui.gap(page, 12);

        // 3 & 4. 20-Band PEQ + OPRA Headphone Curve (2 columns in wide, stacked in portrait)
        if (wide) {
            LinearLayout split = ui.row();
            split.setGravity(Gravity.TOP);
            LinearLayout left = ui.stack();
            LinearLayout right = ui.stack();
            renderPeqCard(left, ui, activeBank, effects, targetLabel);
            renderHeadphoneCard(right, ui, activeBank, effects, targetLabel);
            ui.gap(right, 12);
            renderCalibrationAndRleCard(right, ui, effects);
            split.addView(left, new LinearLayout.LayoutParams(0, -2, 1.15f));
            ui.gap(split, 12);
            split.addView(right, new LinearLayout.LayoutParams(0, -2, 1f));
            page.addView(split);
        } else {
            renderPeqCard(page, ui, activeBank, effects, targetLabel);
            ui.gap(page, 12);
            renderHeadphoneCard(page, ui, activeBank, effects, targetLabel);
            ui.gap(page, 12);
            renderCalibrationAndRleCard(page, ui, effects);
        }
    }

    private void renderOverviewCard(LinearLayout page, PlayerUi ui, StudioBank bank, JSONObject effects, String targetLabel) {
        LinearLayout card = ui.card();
        LinearLayout top = ui.row();
        LinearLayout titleCol = ui.stack();
        titleCol.addView(ui.label(UiStrings.t("音效 · 调音台"), 18, ui.ink, true));
        ui.gap(titleCol, 2);
        titleCol.addView(ui.label(UiStrings.f("作用目标：%1$s · 20 段参数均衡", targetLabel), 12, ui.muted, false));
        top.addView(titleCol, ui.weight());

        boolean hasAnyEq = countBands(effects) > 0 || Math.abs(effects.optDouble("eqPreampDb", 0)) > 0.01 || isHeadphoneEnabled(effects);
        top.addView(ui.badge(hasAnyEq ? UiStrings.t("均衡激活") : UiStrings.t("直通未加载"), hasAnyEq));
        card.addView(top);

        ui.gap(card, 10);
        LinearLayout badges = ui.row();
        String slotName = effects.optString("eqSlotName", "");
        badges.addView(ui.badge(slotName.isEmpty() ? UiStrings.t("当前：未命名曲线") : slotName, !slotName.isEmpty()));
        ui.gap(badges, 6);
        badges.addView(ui.badge(UiStrings.f("前级 %+.1f dB", effects.optDouble("eqPreampDb", 0)), false));
        ui.gap(badges, 6);
        badges.addView(ui.badge(UiStrings.f("耳机校正：%1$s", isHeadphoneEnabled(effects) ? UiStrings.t("开") : UiStrings.t("关")), isHeadphoneEnabled(effects)));
        card.addView(badges);

        if (ListeningMode.current(activity) == ListeningMode.BIT_PERFECT) {
            ui.gap(card, 8);
            activity.hint(card, UiStrings.t("提示：当前处于原音直通模式，EQ 参数将在切换到本机均衡 / 听音风格 / 音乐台时生效。"));
        }
        page.addView(card);
    }

    private void renderPresetSlotsCard(LinearLayout page, PlayerUi ui, StudioBank bank, JSONObject effects, boolean wide) {
        LinearLayout card = ui.card();
        LinearLayout head = ui.row();
        head.addView(ui.label(UiStrings.t("8 组 EQ 预设槽位"), 15, ui.ink, true), ui.weight());
        head.addView(ui.label(UiStrings.t("点击载入 · 长按管理"), 11, ui.muted, false));
        card.addView(head);
        ui.gap(card, 10);

        EqSlots store = new EqSlots(activity);
        String activeId = effects.optString("eqSlotId", "");
        int cols = wide ? 4 : 2;
        for (int rowIdx = 0; rowIdx < EqSlots.COUNT; rowIdx += cols) {
            if (rowIdx > 0) ui.gap(card, 8);
            LinearLayout row = ui.row();
            row.setGravity(Gravity.TOP);
            for (int c = 0; c < cols; c++) {
                final int slot = rowIdx + c;
                if (c > 0) ui.gap(row, 8);
                if (slot >= EqSlots.COUNT) {
                    row.addView(new View(activity), new LinearLayout.LayoutParams(0, ui.dp(1), 1));
                    continue;
                }
                boolean has = store.has(slot);
                String name = has ? store.title(slot) : UiStrings.t("空位");
                String src = has ? store.source(slot) : "";
                boolean selected = has && String.valueOf(slot + 1).equals(activeId);

                LinearLayout cell = ui.stack();
                cell.setTag("eq-slot-" + (slot + 1));
                cell.setPadding(ui.dp(11), ui.dp(9), ui.dp(11), ui.dp(9));
                android.graphics.drawable.GradientDrawable bg = ui.box(selected ? ui.tint : ui.field, 12, true);
                if (selected) bg.setStroke(ui.dp(1.5f), ui.accent);
                cell.setBackground(bg);

                LinearLayout topRow = ui.row();
                topRow.addView(ui.label(String.format(Locale.ROOT, "%02d", slot + 1), 12, selected ? ui.accent : ui.muted, true), ui.weight());
                if (has) {
                    String tag = "rle".equalsIgnoreCase(src) ? "RLE"
                            : "opra".equalsIgnoreCase(src) ? "OPRA"
                            : "file".equalsIgnoreCase(src) ? UiStrings.t("导入") : UiStrings.t("自定");
                    topRow.addView(ui.badge(tag, selected));
                }
                cell.addView(topRow);
                ui.gap(cell, 3);
                cell.addView(ui.oneLine(name, 13, has ? ui.ink : ui.muted, has));
                cell.addView(ui.oneLine(slotSummary(store, slot, has), 11, ui.muted, false));

                ui.click(cell, (slot + 1) + " " + name, () -> onSlotTap(store, slot, effects));
                cell.setOnLongClickListener(v -> {
                    onSlotActions(store, slot, effects);
                    return true;
                });
                row.addView(cell, new LinearLayout.LayoutParams(0, -2, 1));
            }
            card.addView(row);
        }
        page.addView(card);
    }

    private void renderPeqCard(LinearLayout page, PlayerUi ui, StudioBank bank, JSONObject effects, String targetLabel) {
        LinearLayout card = ui.card();
        LinearLayout head = ui.row();
        head.addView(ui.label(UiStrings.t("20 段参数均衡器 (PEQ)"), 15, ui.ink, true), ui.weight());
        int activeCount = countBands(effects);
        head.addView(ui.badge(UiStrings.f("%1$s / 20 段", activeCount), activeCount > 0));
        card.addView(head);
        ui.gap(card, 8);

        List<EqFrequencyResponse.Band> bands = parseBands(effects);
        double preamp = effects.optDouble("eqPreampDb", 0);
        int rate = sourceRate();

        EqResponseView graph = new EqResponseView(ui, new EqResponseView.Nodes() {
            @Override public boolean select(int band) { return false; }
            @Override public void move(int band, double frequency, double gain) {}
        });
        graph.update(bands, -1, preamp, true, rate);
        ui.click(graph, UiStrings.t("打开 20 段均衡器调节"), () -> openFullPeqEditor(effects, targetLabel, false));
        card.addView(graph, ui.size(-1, 168));
        ui.gap(card, 8);

        if (bands.isEmpty()) {
            card.addView(ui.label(UiStrings.t("尚未配置频段，点击下方按钮编辑 20 段 PEQ 或加载预设。"), 12, ui.muted, false));
        } else {
            StringBuilder preview = new StringBuilder();
            int shown = Math.min(4, bands.size());
            for (int i = 0; i < shown; i++) {
                EqFrequencyResponse.Band b = bands.get(i);
                if (i > 0) preview.append(" · ");
                preview.append(Math.round(b.hz)).append("Hz ")
                        .append(String.format(Locale.ROOT, "%+.1fdB", b.db));
            }
            if (bands.size() > shown) preview.append(" … (+").append(bands.size() - shown).append(")");
            card.addView(ui.oneLine(preview.toString(), 12, ui.copy, false));
        }

        ui.gap(card, 10);
        LinearLayout actions = ui.row();
        TextView openBtn = ui.chip(UiStrings.t("20 段精细调音"), true, () -> openFullPeqEditor(effects, targetLabel, false));
        openBtn.setTag("effects-open-peq");
        actions.addView(openBtn, ui.weight());
        ui.gap(actions, 6);
        TextView antiClip = ui.chip(UiStrings.t("防削波前级"), false, () -> applyAutoPreamp(effects));
        actions.addView(antiClip);
        ui.gap(actions, 6);
        TextView resetBtn = ui.chip(UiStrings.t("重置"), false, () -> resetMainEq(effects));
        actions.addView(resetBtn);
        card.addView(actions);
        page.addView(card);
    }

    private void renderHeadphoneCard(LinearLayout page, PlayerUi ui, StudioBank bank, JSONObject effects, String targetLabel) {
        LinearLayout card = ui.card();
        LinearLayout head = ui.row();
        head.addView(ui.label(UiStrings.t("耳机校准曲线 · OPRA"), 15, ui.ink, true), ui.weight());
        JSONObject hp = effects.optJSONObject("headphoneEq");
        boolean hpEnabled = hp != null && hp.optBoolean("enabled", false);
        head.addView(ui.badge(hpEnabled ? UiStrings.t("已启用") : UiStrings.t("未启用"), hpEnabled));
        card.addView(head);
        ui.gap(card, 6);

        if (hp != null && hp.optJSONArray("eq") != null && hp.optJSONArray("eq").length() > 0) {
            String hpName = hp.optString("name", UiStrings.t("自定义耳机曲线"));
            int len = hp.optJSONArray("eq").length();
            double hpPreamp = hp.optDouble("eqPreampDb", 0);
            card.addView(ui.oneLine(hpName, 14, ui.ink, true));
            card.addView(ui.label(UiStrings.f("%1$s 个校正段 · 前级 %+.2f dB", len, hpPreamp), 12, ui.muted, false));
        } else {
            card.addView(ui.label(UiStrings.t("内置 OPRA 数据库与个人测量曲线可叠加在主 PEQ 之后进行耳机频响补偿。"), 12, ui.muted, false));
        }

        ui.gap(card, 10);
        LinearLayout row1 = ui.row();
        TextView opraBtn = ui.chip(UiStrings.t("浏览 OPRA 库"), true, () -> openOpraCatalog(effects, targetLabel));
        opraBtn.setTag("effects-opra-btn");
        row1.addView(opraBtn, ui.weight());
        ui.gap(row1, 8);
        TextView importHpBtn = ui.chip(UiStrings.t("导入耳机文件"), false, () -> {
            activity.setEqImportSlot(activeTargetSlot());
            activity.pickAudio(MainActivity.HEADPHONE_IMPORT, false);
        });
        row1.addView(importHpBtn, ui.weight());
        card.addView(row1);

        if (hp != null && hp.optJSONArray("eq") != null && hp.optJSONArray("eq").length() > 0) {
            ui.gap(card, 8);
            LinearLayout row2 = ui.row();
            TextView toggleBtn = ui.chip(hpEnabled ? UiStrings.t("暂时停用") : UiStrings.t("开启曲线"), false, () -> toggleHeadphoneEq(effects, !hpEnabled));
            row2.addView(toggleBtn, ui.weight());
            ui.gap(row2, 8);
            TextView editHpBtn = ui.chip(UiStrings.t("调整曲线"), false, () -> openFullPeqEditor(effects, targetLabel, true));
            row2.addView(editHpBtn, ui.weight());
            ui.gap(row2, 8);
            TextView clearHpBtn = ui.chip(UiStrings.t("清除"), false, () -> clearHeadphoneEq(effects));
            row2.addView(clearHpBtn);
            card.addView(row2);
        }
        page.addView(card);
    }

    private void renderCalibrationAndRleCard(LinearLayout page, PlayerUi ui, JSONObject effects) {
        LinearLayout card = ui.card();
        card.addView(ui.label(UiStrings.t("校准文件导入与 RLE 人工耳对接"), 15, ui.ink, true));
        ui.gap(card, 4);
        card.addView(ui.label(UiStrings.t("支持 Equalizer APO / REW / AutoEq (.txt) 及 RLE JSON 校准格式，同时预留本机 HTTP 8899 与 Intent 对接接口供移动版人工耳项目直连。"), 12, ui.muted, false));
        ui.gap(card, 10);

        LinearLayout row1 = ui.row();
        TextView importFile = ui.chip(UiStrings.t("导入校准文件 (.txt/.json)"), true, () -> {
            activity.setEqImportSlot(activeTargetSlot());
            activity.pickAudio(MainActivity.EQ_IMPORT, false);
        });
        importFile.setTag("effects-import-calibration");
        row1.addView(importFile, ui.weight());
        ui.gap(row1, 8);
        TextView saveAsSlot = ui.chip(UiStrings.t("存到预设槽"), false, () -> saveCurrentToFreeSlot(effects));
        row1.addView(saveAsSlot);
        card.addView(row1);

        ui.gap(card, 12);
        ui.rule(card);
        ui.gap(card, 10);

        boolean enabled = RleBridge.isEnabled(activity);
        boolean listening = activity.rleBridge() != null && activity.rleBridge().isListening();
        LinearLayout rleRow = ui.row();
        LinearLayout rleInfo = ui.stack();
        rleInfo.addView(ui.label(UiStrings.t("RLE 移动版对接服务 (127.0.0.1:8899)"), 13, ui.ink, true));
        rleInfo.addView(ui.label(listening
                ? UiStrings.t("已就绪 · 等待人工耳 App 发送 /api/workbench/eqpresets 或 Intent")
                : enabled ? UiStrings.t("正在等待绑定本地端口 8899") : UiStrings.t("本地对接接口已暂停"), 11, ui.muted, false));
        rleRow.addView(rleInfo, ui.weight());
        TextView statusBadge = ui.badge(listening ? UiStrings.t("监听中") : enabled ? UiStrings.t("启动中") : UiStrings.t("已关闭"), listening);
        rleRow.addView(statusBadge);
        card.addView(rleRow);

        ui.gap(card, 8);
        LinearLayout rleActions = ui.row();
        TextView toggleBridge = ui.chip(enabled ? UiStrings.t("停用接口") : UiStrings.t("启用接口"), false, () -> {
            RleBridge.setEnabled(activity, !enabled);
            if (activity.rleBridge() != null) activity.rleBridge().syncState();
            activity.refreshEffects();
        });
        rleActions.addView(toggleBridge, ui.weight());
        ui.gap(rleActions, 8);
        TextView copySpec = ui.chip(UiStrings.t("复制对接接口规范"), false, () -> {
            RleBridge.copySpecToClipboard(activity);
            activity.toast(UiStrings.t("已复制 RLE HTTP / Intent 接口说明"));
        });
        rleActions.addView(copySpec, ui.weight());
        card.addView(rleActions);
        page.addView(card);
    }

    private void onSlotTap(EqSlots store, int slot, JSONObject currentEffects) {
        if (!store.has(slot)) {
            promptSaveSlot(store, slot, currentEffects, false);
            return;
        }
        try {
            JSONObject loaded = store.load(slot, currentEffects);
            loaded.put("eqSlotId", Integer.toString(slot + 1));
            loaded.put("eqSlotName", store.title(slot));
            applyEffectsUpdate(loaded, UiStrings.f("已加载 EQ 预设 #%1$s · %2$s", slot + 1, store.title(slot)));
        } catch (Exception e) {
            activity.toast(UiStrings.t("预设无效或总增益超出范围"));
        }
    }

    private void onSlotActions(EqSlots store, int slot, JSONObject currentEffects) {
        boolean has = store.has(slot);
        String title = (slot + 1) + " · " + (has ? store.title(slot) : UiStrings.t("空位"));
        List<String> ops = new ArrayList<>();
        if (has) ops.add(UiStrings.t("载入到当前输出"));
        ops.add(has ? UiStrings.t("用当前 20 段 EQ 覆盖") : UiStrings.t("保存当前 EQ 到此槽位"));
        if (has) {
            ops.add(UiStrings.t("重命名"));
            ops.add(UiStrings.t("清空此槽位"));
        }
        activity.dialog().setTitle(title).setItems(ops.toArray(new String[0]), (d, which) -> {
            int offset = has ? 0 : 1;
            int action = which + offset;
            if (action == 0) onSlotTap(store, slot, currentEffects);
            else if (action == 1) promptSaveSlot(store, slot, currentEffects, false);
            else if (action == 2) promptSaveSlot(store, slot, currentEffects, true);
            else if (action == 3) {
                store.remove(slot);
                activity.refreshEffects();
                activity.toast(UiStrings.t("已清空预设槽"));
            }
        }).show();
    }

    private void promptSaveSlot(EqSlots store, int slot, JSONObject effects, boolean renameOnly) {
        android.widget.EditText field = activity.ui().input(UiStrings.t("输入预设名称"));
        String initial = store.title(slot).isEmpty() ? UiStrings.f("预设 %1$s", slot + 1) : store.title(slot);
        field.setText(initial);
        field.setSelection(field.getText().length());
        activity.dialog().setTitle(renameOnly ? UiStrings.t("重命名预设") : UiStrings.f("保存到预设槽 %1$s", slot + 1))
                .setView(field)
                .setNegativeButton(UiStrings.t("取消"), null)
                .setPositiveButton(UiStrings.t("保存"), (d, w) -> {
                    String name = field.getText().toString().trim();
                    try {
                        if (renameOnly) store.rename(slot, name);
                        else store.save(slot, name, effects, "custom");
                        activity.refreshEffects();
                        activity.toast(UiStrings.t("已保存预设"));
                    } catch (Exception e) {
                        activity.toast(String.valueOf(e.getMessage()));
                    }
                }).show();
    }

    private void saveCurrentToFreeSlot(JSONObject effects) {
        EqSlots store = new EqSlots(activity);
        int target = 0;
        for (int i = 0; i < EqSlots.COUNT; i++) {
            if (!store.has(i)) { target = i; break; }
        }
        promptSaveSlot(store, target, effects, false);
    }

    private void openFullPeqEditor(JSONObject effects, String targetLabel, boolean headphone) {
        int rate = sourceRate();
        MusicLibrary.Track playing = activity.current();
        EqEditorDialog.show(activity, activity.ui(), effects, headphone, targetLabel, rate,
                updated -> applyEffectsUpdate(updated, UiStrings.t(headphone ? "已更新耳机校正曲线" : "已应用 20 段参数均衡")),
                draft -> {
                    if (playing == null) throw new IllegalStateException(UiStrings.t("请先播放曲目后再试听 EQ"));
                    activity.auditionEq(playing.id, draft);
                },
                activity::endEqPreview,
                () -> {
                    activity.setEqImportSlot(activeTargetSlot());
                    activity.pickAudio(headphone ? MainActivity.HEADPHONE_IMPORT : MainActivity.EQ_IMPORT, false);
                });
    }

    private void openOpraCatalog(JSONObject effects, String targetLabel) {
        HeadphoneCatalog.show(activity, effects, targetLabel, updated -> {
            applyEffectsUpdate(updated, UiStrings.t("已应用 OPRA 耳机校准曲线"));
        });
    }

    private void applyAutoPreamp(JSONObject effects) {
        List<EqFrequencyResponse.Band> bands = parseBands(effects);
        if (bands.isEmpty()) {
            activity.toast(UiStrings.t("当前没有开启的 PEQ 频段"));
            return;
        }
        int rate = sourceRate();
        EqFrequencyResponse.Curve curve = new EqFrequencyResponse.Curve(bands, 0.0, true, rate);
        double maxDb = 0.0;
        for (int i = 0; i <= 200; i++) {
            double hz = 20.0 * Math.pow(1000.0, i / 200.0);
            maxDb = Math.max(maxDb, curve.db(hz));
        }
        double suggested = maxDb <= 0.05 ? 0.0 : -Math.ceil(maxDb * 4.0) / 4.0;
        try {
            JSONObject next = new JSONObject(effects.toString());
            next.put("eqPreampDb", Math.max(-60.0, Math.min(24.0, suggested)));
            applyEffectsUpdate(next, UiStrings.f("已自动设置防削波前级：%+.2f dB", suggested));
        } catch (JSONException ignored) {}
    }

    private void resetMainEq(JSONObject effects) {
        activity.confirm(UiStrings.t("重置主 PEQ？"), UiStrings.t("将清空当前激活配置的 20 段 PEQ 与前级增益（不删除 8 组预设槽）。"), () -> {
            try {
                JSONObject next = new JSONObject(effects.toString());
                next.remove("eq");
                next.remove("eqPreampDb");
                next.remove("eqSlotId");
                next.remove("eqSlotName");
                applyEffectsUpdate(next, UiStrings.t("已重置主参数均衡"));
            } catch (JSONException ignored) {}
        });
    }

    private void toggleHeadphoneEq(JSONObject effects, boolean enable) {
        try {
            JSONObject next = new JSONObject(effects.toString());
            JSONObject hp = next.optJSONObject("headphoneEq");
            if (hp == null) return;
            hp.put("enabled", enable);
            next.put("headphoneEq", hp);
            applyEffectsUpdate(next, UiStrings.t(enable ? "已启用耳机校准曲线" : "已停用耳机校准曲线"));
        } catch (JSONException ignored) {}
    }

    private void clearHeadphoneEq(JSONObject effects) {
        try {
            JSONObject next = new JSONObject(effects.toString());
            next.remove("headphoneEq");
            applyEffectsUpdate(next, UiStrings.t("已清除耳机校准曲线"));
        } catch (JSONException ignored) {}
    }

    void importHeadphone(Uri source) {
        EqImport.previewHeadphone(activity, source, result -> {
            StudioBank current = currentEqTarget();
            JSONObject updated = result.headphoneEffects(current.effects);
            applyEffectsUpdate(updated, UiStrings.f("已导入耳机校准：%1$s", result.fileName));
        });
    }

    private StudioBank currentEqTarget() {
        return activity.studioModeActive() ? activity.studioSettings(activeTargetSlot()) : activity.listeningSettings();
    }

    private int activeTargetSlot() {
        return Math.max(0, Math.min(1, activity.bank()));
    }

    private String targetLabel() {
        if (activity.studioModeActive()) return activity.bankLabel(activeTargetSlot());
        return ListeningMode.current(activity).label();
    }

    private int sourceRate() {
        MusicLibrary.Track track = activity.current();
        return track != null && track.sampleRate > 0 ? track.sampleRate : 44100;
    }

    private void applyEffectsUpdate(JSONObject updatedEffects, String message) {
        StudioBank current = currentEqTarget();
        StudioBank next = current.withPcm(current.multiplier, current.preset, updatedEffects);
        if (activity.studioModeActive()) {
            activity.saveStudioBank(activeTargetSlot(), next);
        } else {
            activity.saveListeningEffects(updatedEffects);
        }
        if (message != null && !message.isEmpty()) activity.toast(message);
        activity.refreshEffects();
    }

    private static List<EqFrequencyResponse.Band> parseBands(JSONObject effects) {
        List<EqFrequencyResponse.Band> out = new ArrayList<>();
        JSONArray eq = effects == null ? null : effects.optJSONArray("eq");
        if (eq == null) return out;
        for (int i = 0; i < Math.min(20, eq.length()); i++) {
            JSONObject b = eq.optJSONObject(i);
            if (b == null) continue;
            out.add(new EqFrequencyResponse.Band(
                    EqPresetText.typeCode(b.optString("type", "PK")),
                    b.optDouble("hz", 1000),
                    b.optDouble("db", 0),
                    b.optDouble("q", 1),
                    b.optBoolean("enabled", true)));
        }
        return out;
    }

    private static int countBands(JSONObject effects) {
        JSONArray eq = effects == null ? null : effects.optJSONArray("eq");
        return eq == null ? 0 : eq.length();
    }

    private static boolean isHeadphoneEnabled(JSONObject effects) {
        JSONObject hp = effects == null ? null : effects.optJSONObject("headphoneEq");
        return hp != null && hp.optBoolean("enabled", false)
                && hp.optJSONArray("eq") != null && hp.optJSONArray("eq").length() > 0;
    }

    private static String slotSummary(EqSlots store, int slot, boolean has) {
        if (!has) return UiStrings.t("点击保存当前均衡");
        try {
            JSONObject raw = store.readRaw(slot);
            if (raw == null) return UiStrings.t("无参数");
            int n = countBands(raw);
            double preamp = raw.optDouble("eqPreampDb", 0);
            return UiStrings.f("%1$s 段 · 前级 %2$+.1f dB", n, preamp);
        } catch (Exception e) {
            return UiStrings.t("已存预设");
        }
    }
}
