package org.rlplayer.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

final class EqEditorDialog {
    private static final String[] TYPES = {"PK", "LS", "HS"};
    private static final String[] LABELS = {"峰值", "低架", "高架"};
    private static final int MAX_BANDS = 20;
    private static final String AUDITION = "原采样率 PCM 试听";

    static void show(Activity host, JSONObject effects, Consumer<JSONObject> save) {
        show(host, new PlayerUi(host, true, false), effects, false, save);
    }

    static void show(Activity host, PlayerUi ui, JSONObject effects, boolean headphone, Consumer<JSONObject> save) {
        show(host, ui, effects, headphone, "", 0, save, null, null, null);
    }

    static Dialog show(Activity host, PlayerUi ui, JSONObject effects, boolean headphone, String bankLabel, int sourceRate,
                       Consumer<JSONObject> save, Consumer<JSONObject> audition, Runnable stopAudition, Runnable importPreset) {
        return new Editor(host, new PlayerUi(host, true, ui.lightTheme), effects, headphone, bankLabel,
                sourceRate, save, audition, stopAudition, importPreset).show();
    }

    private static final class Editor {
        final Activity host;
        final PlayerUi ui;
        final JSONObject effects;
        final boolean headphone, wide;
        final String bankLabel;
        final int rate, sourceRate;
        final Consumer<JSONObject> save, audition;
        final Runnable stopAudition, importPreset;
        final List<EqFrequencyResponse.Band> bands = new ArrayList<>();
        final Dialog dialog;
        final EqResponseView graph;
        final LinearLayout chipRow, typeRow, bandEditor, bandActions, toggleRow, footer;
        final TextView selection, error, notice, auditionButton;
        final EditText hz, db, q, preamp;
        int selected;
        boolean enabled, binding, previewing;

        Editor(Activity host, PlayerUi ui, JSONObject effects, boolean headphone, String bankLabel, int sourceRate,
               Consumer<JSONObject> save, Consumer<JSONObject> audition, Runnable stopAudition, Runnable importPreset) {
            this.host = host;
            this.ui = ui;
            this.effects = effects;
            this.headphone = headphone;
            this.bankLabel = bankLabel;
            this.sourceRate = sourceRate;
            rate = sourceRate > 0 ? sourceRate : 44100;
            this.save = save;
            this.audition = audition;
            this.stopAudition = stopAudition;
            this.importPreset = importPreset;
            wide = host.getResources().getConfiguration().screenWidthDp >= 660;
            Context themed = host instanceof MainActivity ? ((MainActivity) host).dialogContext() : host;
            dialog = new PhysicalRemote.KeyDialog(themed);
            JSONObject existing = headphone ? effects.optJSONObject("headphoneEq") : effects;
            if (existing == null) existing = new JSONObject();
            enabled = !headphone || existing.optBoolean("enabled");
            JSONArray prior = existing.optJSONArray("eq");
            for (int i = 0; prior != null && i < Math.min(MAX_BANDS, prior.length()); i++) {
                JSONObject band = prior.optJSONObject(i);
                if (band != null) bands.add(new EqFrequencyResponse.Band(EqPresetText.typeCode(band.optString("type", "PK")),
                        band.optDouble("hz", 1000), band.optDouble("db"), band.optDouble("q", 1), band.optBoolean("enabled", true)));
            }
            selected = bands.isEmpty() ? -1 : 0;
            graph = new EqResponseView(ui, new EqResponseView.Nodes() {
                @Override public boolean select(int band) { return choose(band); }
                @Override public void move(int band, double frequency, double gain) {
                    if (band != selected || band >= bands.size()) return;
                    EqFrequencyResponse.Band entry = bands.get(band);
                    entry.hz = frequency;
                    entry.db = gain;
                    binding = true;
                    hz.setText(decimal(frequency));
                    db.setText(decimal(gain));
                    binding = false;
                    refreshCurve();
                }
            });
            chipRow = ui.row();
            typeRow = ui.row();
            bandEditor = ui.stack();
            bandActions = ui.row();
            toggleRow = ui.row();
            footer = ui.row();
            selection = ui.label("", 15, ui.ink, true);
            error = ui.label("", 12, ui.ink, false);
            notice = ui.label("", 11, ui.muted, false);
            auditionButton = audition == null ? null : ui.chip(UiStrings.t(AUDITION), false, this::togglePreview);
            hz = number(themed, UiStrings.t("频率 Hz"));
            db = number(themed, UiStrings.t("增益 dB"));
            q = number(themed, UiStrings.t("Q 值"));
            preamp = number(themed, UiStrings.t("前级增益 dB"));
            lastPreamp = existing.optDouble("eqPreampDb", 0);
            preamp.setText(decimal(lastPreamp));
            listen(hz);
            listen(db);
            listen(q);
            listen(preamp);
        }

        Dialog show() {
            if (host.isFinishing() || host.isDestroyed()) return null;
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            LinearLayout panel = ui.stack();
            panel.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(9));
            panel.setBackground(ui.box(ui.panel, 16, true));
            panel.setFocusableInTouchMode(true);
            LinearLayout heading = ui.row();
            heading.addView(ui.label(headphone ? UiStrings.t("耳机校正 EQ") : UiStrings.t("参数均衡"), 21, ui.ink, true), ui.weight());
            if (!bankLabel.isEmpty()) heading.addView(ui.label(UiStrings.f("%1$s · 参数草稿", bankLabel), 11, ui.muted, false));
            heading.addView(ui.iconButton("close", UiStrings.t("关闭均衡编辑"), dialog::dismiss), ui.size(44, 44));
            panel.addView(heading);
            ui.rule(panel);

            LinearLayout body = wide ? ui.row() : ui.stack();
            body.setGravity(Gravity.TOP);
            LinearLayout plots = ui.stack();
            LinearLayout title = ui.row();
            title.addView(ui.label(UiStrings.t("频率响应"), 13, ui.ink, true), ui.weight());
            title.addView(ui.label((sourceRate > 0 ? "" : UiStrings.t("参考 ")) + rate + " Hz", 11, ui.muted, false));
            plots.addView(title);
            ui.gap(plots, 5);
            int availableHeight = host.getResources().getConfiguration().screenHeightDp;
            int graphHeight = wide ? Math.max(150, Math.min(250, availableHeight - 245)) : 212;
            plots.addView(graph, ui.size(-1, graphHeight));
            plots.addView(notice);
            ui.gap(plots, 7);
            HorizontalScrollView strip = new HorizontalScrollView(host);
            strip.setHorizontalScrollBarEnabled(false);
            strip.addView(chipRow);
            plots.addView(strip);

            LinearLayout controls = ui.stack();
            if (headphone) controls.addView(toggleRow);
            LinearLayout top = ui.row();
            top.addView(selection, ui.weight());
            TextView add = ui.chip(UiStrings.t("＋ 频段"), false, this::addBand);
            add.setContentDescription(UiStrings.t("添加滤波段"));
            top.addView(add);
            controls.addView(top);
            ui.gap(controls, 5);
            controls.addView(typeRow);
            LinearLayout numeric = ui.row();
            field(numeric, UiStrings.t("频率 Hz"), hz);
            field(numeric, UiStrings.t("增益 dB"), db);
            field(numeric, UiStrings.t("Q 值"), q);
            bandEditor.addView(numeric);
            ui.gap(bandEditor, 5);
            bandEditor.addView(bandActions);
            controls.addView(bandEditor);
            ui.gap(controls, 6);
            LinearLayout gain = ui.row();
            TextView preampLabel = ui.label(UiStrings.t("前级增益"), 13, ui.copy, true);
            preampLabel.setLabelFor(preamp.getId());
            gain.addView(preampLabel, ui.weight());
            gain.addView(preamp, ui.size(90, 41));
            gain.addView(ui.label(" dB", 11, ui.muted, false));
            controls.addView(gain);
            if (importPreset != null) controls.addView(ui.chip(UiStrings.t("导入预设"), false, () -> {
                dismissAndRestore();
                importPreset.run();
            }));
            controls.addView(error);
            if (wide) {
                body.addView(plots, new LinearLayout.LayoutParams(0, -2, 1.44f));
                ui.gap(body, 15);
                body.addView(controls, new LinearLayout.LayoutParams(0, -2, 1));
            } else {
                body.addView(plots);
                ui.gap(body, 11);
                body.addView(controls);
            }
            body.setPadding(0, ui.dp(8), 0, ui.dp(6));
            ScrollView scroll = new ScrollView(host);
            scroll.addView(body);
            panel.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
            ui.rule(panel);
            if (!bankLabel.isEmpty()) {
                boolean remote = host instanceof MainActivity && ((MainActivity) host).remoteMode();
                TextView applyHint = ui.label(remote ? UiStrings.t("电脑正在使用的组保存后立即生效，其他组切换时生效。")
                        : UiStrings.t("保存到参数组。音乐台模式下，当前组会立即生效。"), 11, ui.muted, false);
                applyHint.setPadding(0, ui.dp(5), 0, 0);
                panel.addView(applyHint);
            }
            footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            footer.setMinimumHeight(ui.dp(49));
            footer.addView(ui.chip(UiStrings.t("取消"), false, dialog::dismiss));
            if (auditionButton != null) {
                auditionButton.setTextSize(12);
                ui.gap(footer, 7);
                footer.addView(auditionButton);
            }
            ui.gap(footer, 7);
            TextView saveButton = ui.chip(bankLabel.isEmpty() ? UiStrings.t("保存") : UiStrings.f("保存到 %1$s", bankLabel), true, this::save);
            saveButton.setTextSize(12);
            footer.addView(saveButton);
            panel.addView(footer);
            bindSelection();
            dialog.setContentView(panel);
            dialog.setOnDismissListener(ignored -> restorePreview());
            dialog.show();
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                window.setDimAmount(.54f);
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                int width = host.getResources().getConfiguration().screenWidthDp;
                window.setLayout(ui.dp(Math.min(wide ? 960 : 515, width - 18)),
                        ui.dp(Math.min(wide ? 555 : 680, Math.max(240, availableHeight - 20))));
            }
            panel.requestFocus();
            return dialog;
        }

        private void field(LinearLayout holder, String label, EditText edit) {
            if (holder.getChildCount() > 0) ui.gap(holder, 6);
            LinearLayout column = ui.stack();
            TextView caption = ui.label(label, 11, ui.muted, false);
            caption.setLabelFor(edit.getId());
            column.addView(caption);
            column.addView(edit, ui.size(-1, 42));
            holder.addView(column, ui.weight());
        }

        private EditText number(Context context, String label) {
            EditText edit = new EditText(context);
            edit.setId(View.generateViewId());
            edit.setSingleLine();
            edit.setTextColor(ui.ink);
            edit.setTextSize(15);
            edit.setPadding(ui.dp(8), 0, ui.dp(4), 0);
            edit.setGravity(Gravity.CENTER_VERTICAL);
            edit.setContentDescription(label);
            edit.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            edit.setBackground(ui.box(ui.field, 7, true));
            return edit;
        }

        private void listen(EditText edit) {
            edit.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                    if (!binding && capture(false)) refreshCurve();
                }
                @Override public void afterTextChanged(Editable text) { }
            });
        }

        private boolean choose(int index) {
            if (selected == index) return true;
            if (!capture(true)) return false;
            selected = index;
            bindSelection();
            return true;
        }

        private void addBand() {
            if (!capture(true)) return;
            if (bands.size() >= MAX_BANDS) { error.setText(UiStrings.t("每组最多 20 段。")); return; }
            double nextHz = selected < 0 ? 1000 : Math.min(14000, Math.max(25, bands.get(selected).hz * 1.6));
            bands.add(new EqFrequencyResponse.Band(0, Math.rint(nextHz), 0, 1, true));
            selected = bands.size() - 1;
            bindSelection();
        }

        private void bindSelection() {
            binding = true;
            chipRow.removeAllViews();
            for (int i = 0; i < bands.size(); i++) {
                int index = i;
                EqFrequencyResponse.Band band = bands.get(i);
                TextView chip = ui.chip(Integer.toString(i + 1), i == selected, () -> choose(index));
                chip.setAlpha(band.enabled || i == selected ? 1 : .65f);
                chip.setContentDescription(UiStrings.f("频段 %1$s，%2$s", (i + 1), (band.enabled ? UiStrings.t("启用") : UiStrings.t("停用"))));
                if (i != 0) ui.gap(chipRow, 5);
                chipRow.addView(chip);
            }
            toggleRow.removeAllViews();
            if (headphone) toggleRow.addView(ui.chip(enabled ? UiStrings.t("耳机校正已启用") : UiStrings.t("耳机校正已停用"), enabled, () -> {
                if (!capture(true)) return;
                enabled = !enabled;
                bindSelection();
            }));
            typeRow.removeAllViews();
            bandActions.removeAllViews();
            bandEditor.setVisibility(selected < 0 ? View.GONE : View.VISIBLE);
            selection.setText(selected < 0 ? UiStrings.t("还没有频段") : UiStrings.f("频段 %1$s / %2$s", (selected + 1), bands.size()));
            if (selected >= 0) {
                EqFrequencyResponse.Band band = bands.get(selected);
                hz.setText(decimal(band.hz));
                db.setText(decimal(band.db));
                q.setText(decimal(band.q));
                for (int type = 0; type < TYPES.length; type++) {
                    int value = type;
                    TextView choice = ui.chip(UiStrings.t(LABELS[type]), band.type == type, () -> {
                        if (!capture(true)) return;
                        band.type = value;
                        bindSelection();
                    });
                    choice.setContentDescription(UiStrings.f("滤波类型 %1$s", UiStrings.t(LABELS[type])));
                    if (type > 0) ui.gap(typeRow, 6);
                    typeRow.addView(choice);
                }
                TextView toggle = ui.chip(band.enabled ? UiStrings.t("停用此段") : UiStrings.t("启用此段"), band.enabled, () -> {
                    if (!capture(true)) return;
                    band.enabled = !band.enabled;
                    bindSelection();
                });
                bandActions.addView(toggle);
                ui.gap(bandActions, 6);
                bandActions.addView(ui.chip(UiStrings.t("移除此段"), false, () -> {
                    bands.remove(selected);
                    selected = Math.min(selected, bands.size() - 1);
                    bindSelection();
                }));
            }
            binding = false;
            error.setText("");
            refreshCurve();
        }

        private double lastPreamp;

        private boolean capture(boolean explain) {
            try {
                double nextPreamp = read(preamp, -60, 24, UiStrings.t("前级增益"));
                if (selected >= 0) {
                    double nextHz = read(hz, 10, 20000, UiStrings.t("频率"));
                    double nextDb = read(db, -24, 24, UiStrings.t("增益"));
                    double nextQ = read(q, .1, 20, "Q");
                    EqFrequencyResponse.Band band = bands.get(selected);
                    band.hz = nextHz;
                    band.db = nextDb;
                    band.q = nextQ;
                }
                lastPreamp = nextPreamp;
                error.setText("");
                return true;
            } catch (IllegalArgumentException invalid) {
                if (explain) error.setText(invalid.getMessage());
                return false;
            }
        }

        private void refreshCurve() {
            graph.update(bands, selected, lastPreamp, enabled, rate);
            notice.setText(previewing ? UiStrings.t("正以原采样率 PCM 试听上一次提交")
                    : UiStrings.t("曲线含前级增益 · 节点拖动频率／增益"));
        }

        private JSONObject snapshot() throws Exception {
            JSONObject result = new JSONObject(effects.toString());
            JSONObject existing = result.optJSONObject("headphoneEq");
            JSONObject layer = headphone ? (existing == null ? new JSONObject() : existing).put("enabled", enabled) : result;
            JSONArray eq = new JSONArray();
            for (EqFrequencyResponse.Band band : bands) {
                eq.put(new JSONObject().put("enabled", band.enabled).put("type", TYPES[band.type])
                        .put("hz", band.hz).put("db", band.db).put("q", band.q));
            }
            layer.put("eq", eq).put("eqPreampDb", lastPreamp);
            if (headphone) result.put("headphoneEq", layer);
            return result;
        }

        private void save() {
            if (!capture(true)) return;
            try {
                JSONObject next = snapshot();
                restorePreview();
                save.accept(next);
                dialog.dismiss();
            } catch (Exception failure) { showError(failure); }
        }

        private void togglePreview() {
            if (previewing) { restorePreview(); return; }
            if (!capture(true)) return;
            try {
                if (sourceRate > 0 && enabled) for (EqFrequencyResponse.Band band : bands) {
                    if (band.enabled && band.hz > .49 * sourceRate) throw new IllegalArgumentException(UiStrings.t("有频段超过当前音源支持的频率。"));
                }
                audition.accept(snapshot());
                previewing = true;
                auditionButton.setText(UiStrings.t("结束试听"));
                notice.setText(UiStrings.t("正在以原采样率 PCM 试听。编辑后可结束并重新试听。"));
            } catch (Exception failure) { showError(failure); }
        }

        private void restorePreview() {
            if (!previewing) return;
            previewing = false;
            auditionButton.setText(UiStrings.t(AUDITION));
            if (stopAudition != null) stopAudition.run();
            refreshCurve();
        }

        private void dismissAndRestore() {
            restorePreview();
            dialog.dismiss();
        }

        private void showError(Exception failure) {
            String message = failure.getMessage();
            error.setText(message == null || message.isEmpty() ? UiStrings.t("请检查滤波段参数。") : message);
        }
    }

    private static double read(EditText field, double min, double max, String label) {
        try {
            double value = Double.parseDouble(field.getText().toString().trim().replace(',', '.'));
            if (Double.isFinite(value) && value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException(UiStrings.f("%1$s范围为 %2$s 至 %3$s。", label, decimal(min), decimal(max)));
    }

    private static String decimal(double value) {
        return value == Math.rint(value) ? Long.toString((long) value) : Double.toString(value);
    }
}

