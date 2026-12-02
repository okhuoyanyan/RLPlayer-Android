package org.rlplayer.android;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** Keeps browsing a design independent of committing it to a studio bank. */
final class FilterPicker {
    private static final float PORTRAIT_CATALOG_WEIGHT = .86f;
    private final MainActivity activity;
    private final StudioBank config;
    private final boolean dsd;
    private final MusicLibrary.Track track;
    private final String[] choices;
    private final String original;
    private final Consumer<String> use;
    private final PlayerUi ui;
    private final Dialog dialog;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<String> visible = new ArrayList<>();
    private final Runnable inspect = this::inspectSelection;
    private final BaseAdapter adapter;
    private String selected, searchTerm = "";
    private JSONObject curves, profiles;
    private LocalAudio.PcmSource source;
    private boolean inspectedSource;
    private LinearLayout detail;
    private ListView list;
    private TextView status, plan;
    private View confirm;
    private Future<?> previous;

    FilterPicker(MainActivity activity, StudioBank config, String original, MusicLibrary.Track track, String[] choices,
                 JSONObject curves, JSONObject profiles, Consumer<String> use) {
        this(activity, config, config.dsdMode, original, track, choices, curves, profiles, use);
    }

    private FilterPicker(MainActivity activity, StudioBank config, boolean dsd, String original, MusicLibrary.Track track,
                         String[] choices, JSONObject curves, JSONObject profiles, Consumer<String> use) {
        this.activity = activity;
        this.config = config;
        this.dsd = dsd;
        this.track = track;
        this.choices = choices;
        this.curves = curves;
        this.profiles = profiles;
        this.use = use;
        ui = activity.ui();
        this.original = original;
        selected = java.util.Arrays.asList(choices).contains(original) ? original : choices[0];
        dialog = new PhysicalRemote.KeyDialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setOnDismissListener(d -> {
            main.removeCallbacks(inspect);
            worker.shutdownNow();
        });
        adapter = new BaseAdapter() {
            @Override public int getCount() { return visible.size(); }
            @Override public Object getItem(int p) { return visible.get(p); }
            @Override public long getItemId(int p) { return p; }
            @Override public View getView(int p, View old, ViewGroup group) {
                String name = visible.get(p);
                boolean current = name.equals(selected);
                LinearLayout row = ui.row();
                row.setMinimumHeight(ui.dp(49));
                row.setPadding(ui.dp(9), ui.dp(5), ui.dp(5), ui.dp(5));
                if (current) row.setBackground(ui.box(ui.tint, 7, false));
                LinearLayout text = ui.stack();
                text.addView(ui.oneLine(displayName(name), 14, current ? ui.accent : ui.ink, current));
                String phase = profile(name).optString("phase");
                if (!phase.isEmpty()) text.addView(ui.oneLine(UiStrings.t(phase), 11, ui.muted, false));
                row.addView(text, ui.weight());
                if (original.equals(name)) row.addView(ui.icon("check", ui.accent), ui.size(24, 27));
                row.setSelected(current);
                return row;
            }
        };
    }

    static void showRemote(MainActivity activity, boolean dsd, String original, String[] catalog, Consumer<String> use) {
        java.util.LinkedHashSet<String> choices = new java.util.LinkedHashSet<>();
        choices.add("auto");
        if (!original.isEmpty()) choices.add(original);
        java.util.Collections.addAll(choices, catalog);
        FilterPicker picker = new FilterPicker(activity, null, dsd, original.isEmpty() ? "auto" : original, null,
                choices.toArray(new String[0]), null, null, use);
        picker.show();
        picker.worker.execute(() -> {
            JSONObject responses = StudioScreen.readFilterAsset(activity, "dsp_reference_44k1_4x.json");
            JSONObject descriptions = StudioScreen.readFilterAsset(activity, "filter_design_340.json");
            picker.main.post(() -> { if (picker.dialog.isShowing()) picker.designsLoaded(responses, descriptions); });
        });
    }

    private static String displayName(String name) { return "auto".equals(name) ? UiStrings.t("自动") : name; }

    void show() {
        build();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setDimAmount(.53f);
            window.setWindowAnimations(0);
        }
        dialog.show();
        windowSize();
        refreshDetails();
    }

    void relayout() {
        if (!dialog.isShowing()) return;
        build();
        windowSize();
        refreshDetails();
    }
    void designsLoaded(JSONObject curves, JSONObject profiles) {
        this.curves = curves;
        this.profiles = profiles;
        if (dialog.isShowing()) { filter(searchTerm); refreshDetails(); }
    }
    void dismiss() { dialog.dismiss(); }

    private void windowSize() {
        var size = activity.getResources().getConfiguration();
        Window window = dialog.getWindow();
        if (window == null) return;
        window.setGravity(activity.wide() ? Gravity.CENTER : Gravity.BOTTOM);
        window.setLayout(ui.dp(Math.min(860, size.screenWidthDp - 12)), ui.dp(Math.min(740, size.screenHeightDp - 14)));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    }

    private void build() {
        boolean wide = activity.wide();
        LinearLayout panel = ui.stack();
        panel.setFocusableInTouchMode(true);
        panel.setPadding(ui.dp(16), ui.dp(7), ui.dp(16), ui.dp(9));
        panel.setBackground(ui.box(ui.panel, 16, true));
        LinearLayout heading = ui.row();
        heading.addView(ui.label(dsd ? UiStrings.t("SDM 滤波") : UiStrings.t("PCM 滤波"), 21, ui.ink, true), ui.weight());
        heading.addView(ui.iconButton("close", UiStrings.t("关闭"), this::dismiss), ui.size(44, 44));
        panel.addView(heading);
        if (config != null && !java.util.Arrays.asList(choices).contains(original)) {
            String target = config.dsdMode ? "DSD" + config.dsdMultiple + " · "
                    + SdmCompatibility.stageName(config.effects.optInt("twoStage")) : config.multiplier + "× PCM";
            TextView explanation = ui.label(UiStrings.f("%1$s 不支持 %2$s。请选择并预览兼容滤波器。", original, target), 12, ui.copy, false);
            explanation.setPadding(ui.dp(3), 0, 0, ui.dp(7));
            panel.addView(explanation);
        }
        ui.rule(panel);
        LinearLayout panes = wide ? ui.row() : ui.stack();
        panel.addView(panes, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout browser = ui.stack();
        panes.addView(browser, wide ? new LinearLayout.LayoutParams(0, -1, .88f)
                : new LinearLayout.LayoutParams(-1, 0, PORTRAIT_CATALOG_WEIGHT));
        EditText search = new EditText(activity);
        search.setSingleLine(); search.setTextSize(14); search.setTextColor(ui.ink); search.setHintTextColor(ui.muted);
        search.setHint(UiStrings.t("搜索滤波器")); search.setContentDescription(UiStrings.t("搜索滤波器"));
        search.setPadding(ui.dp(11), 0, ui.dp(8), 0);
        search.setBackground(ui.box(ui.field, 8, true)); search.setText(searchTerm);
        ui.gap(browser, 6); browser.addView(search, ui.size(-1, 39));
        status = ui.label("", 11, ui.muted, false);
        status.setPadding(ui.dp(5), ui.dp(3), 0, ui.dp(3)); browser.addView(status);
        list = new ListView(activity); list.setTag("filter-list");
        list.setDivider(new ColorDrawable(ui.line)); list.setDividerHeight(1); list.setAdapter(adapter);
        browser.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setOnItemClickListener((parent, row, p, id) -> {
            selected = visible.get(p); adapter.notifyDataSetChanged(); refreshDetails();
            ((android.view.inputmethod.InputMethodManager) activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(search.getWindowToken(), 0);
        });
        if (wide) ui.gap(panes, 15); else ui.rule(panes);
        ScrollView scroll = new ScrollView(activity); scroll.setFillViewport(true);
        detail = ui.stack(); detail.setPadding(ui.dp(5), ui.dp(8), ui.dp(6), ui.dp(8));
        scroll.addView(detail);
        panes.addView(scroll, wide ? new LinearLayout.LayoutParams(0, -1, 1.3f) : new LinearLayout.LayoutParams(-1, 0, 1.15f));
        ui.rule(panel);
        LinearLayout foot = ui.row(); ui.gap(panel, 5);
        foot.addView(ui.oneLine(UiStrings.f("当前 · %1$s", displayName(original)), 12, ui.muted, false), ui.weight());
        confirm = ui.chip(UiStrings.t("采用此滤波"), true, () -> { String name = selected; dismiss(); use.accept(name); });
        foot.addView(confirm, ui.size(-2, 44)); panel.addView(foot);
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) { filter(s.toString()); }
            public void afterTextChanged(Editable s) {}
        });
        filter(searchTerm);
        list.setSelection(Math.max(0, visible.indexOf(selected)));
        dialog.setContentView(panel);
    }

    private JSONObject profile(String name) {
        JSONObject item = profiles == null ? null : profiles.optJSONObject(name);
        return item == null ? new JSONObject() : item;
    }

    private void filter(String term) {
        searchTerm = term;
        String key = term.toLowerCase(Locale.ROOT).trim();
        visible.clear();
        for (String name : choices) {
            String phase = profile(name).optString("phase");
            String searchable = name + " " + displayName(name) + " " + phase + " " + UiStrings.t(phase);
            if (searchable.toLowerCase(Locale.ROOT).contains(key)) visible.add(name);
        }
        status.setText(visible.isEmpty() ? UiStrings.t("没有匹配的滤波器") : UiStrings.f("%1$s 款可选", visible.size()));
        boolean hasMatch = !visible.isEmpty();
        boolean previewChanged = hasMatch && !visible.contains(selected);
        if (previewChanged) selected = visible.get(0);
        adapter.notifyDataSetChanged();
        if (!activity.wide()) {
            LinearLayout browser = (LinearLayout) list.getParent();
            boolean compact = visible.size() <= 2;
            LinearLayout.LayoutParams area = (LinearLayout.LayoutParams) browser.getLayoutParams();
            if (compact != (area.weight == 0)) {
                int height = compact ? ViewGroup.LayoutParams.WRAP_CONTENT : 0;
                browser.setLayoutParams(new LinearLayout.LayoutParams(-1, height, compact ? 0 : PORTRAIT_CATALOG_WEIGHT));
                list.setLayoutParams(new LinearLayout.LayoutParams(-1, height, compact ? 0 : 1));
            }
        }
        detail.setVisibility(hasMatch ? View.VISIBLE : View.INVISIBLE);
        confirm.setEnabled(hasMatch);
        confirm.setAlpha(hasMatch ? 1f : .5f);
        if (previewChanged) refreshDetails();
    }

    private void refreshDetails() {
        main.removeCallbacks(inspect);
        if (previous != null) previous.cancel(true);
        confirm.setEnabled(visible.contains(selected));
        confirm.setAlpha(confirm.isEnabled() ? 1f : .5f);
        detail.removeAllViews();
        JSONObject p = profile(selected);
        detail.addView(ui.label(displayName(selected), 19, ui.ink, true)); ui.gap(detail, 3);
        if (p.length() > 0) {
            detail.addView(ui.label(UiStrings.f("%1$s · %2$s 窗", UiStrings.t(p.optString("phase")),
                    UiStrings.t(p.optString("window"))), 13, ui.accent, true));
            ui.gap(detail, 5);
            String transition = java.math.BigDecimal.valueOf(p.optDouble("transitionPercent", 0)).stripTrailingZeros().toPlainString();
            detail.addView(ui.label(UiStrings.f("目标阻带衰减 %1$s dB   ·   过渡带 %2$s%%", p.optInt("designAttenuationDb"), transition), 12, ui.copy, false));
        }
        JSONArray points = curves == null ? null : curves.optJSONArray(selected);
        if (points != null && points.length() > 1) {
            ui.gap(detail, 7); detail.addView(new StudioScreen.Curve(activity, ui, points), ui.size(-1, 67));
            detail.addView(ui.label(config == null ? UiStrings.t("目录参考脉冲 · PCM 44.1 → 176.4 kHz 示例")
                    : UiStrings.t("参考脉冲 · PCM 44.1 → 176.4 kHz"), 11, ui.muted, false));
        }
        if (config == null) {
            String note = "auto".equals(selected) ? UiStrings.t("采用电脑端的自动滤波设置。")
                    : UiStrings.t("电脑滤波目录参考。实际分级与抽头以电脑播放时的信号链为准。");
            detail.addView(ui.label(note, 12, ui.copy, false));
            return;
        }
        ui.gap(detail, 8); ui.rule(detail); ui.gap(detail, 6);
        plan = ui.label(UiStrings.t("正在读取滤波分级…"), 13, ui.copy, false);
        plan.setLineSpacing(ui.dp(2), 1); detail.addView(plan);
        main.postDelayed(inspect, 100);
    }

    private void inspectSelection() {
        String candidate = selected;
        TextView target = plan;
        previous = worker.submit(() -> {
            String result;
            try {
                if (!inspectedSource && track != null) {
                    source = activity.localAudio().sourcePcm(track.uri);
                    inspectedSource = true;
                }
                int rate = source != null ? source.rate : track != null && track.sampleRate > 0 ? track.sampleRate : 44100;
                int channels = source == null ? 2 : source.channels;
                int bits = source == null ? 16 : source.bits;
                int stages = config.effects.optInt("twoStage");
                if (!config.dsdMode && config.multiplier == 1) result = UiStrings.t("当前使用源采样率。选择 2× 或更高倍率即可启用滤波。");
                else {
                    JSONObject facts = new JSONObject(config.dsdMode
                            ? NativeDsp.sdmFilterInfoWithStages(rate, config.dsdMultiple, channels, bits, candidate, stages)
                            : NativeDsp.pcmFilterInfoWithStages(rate, rate * config.multiplier, channels, bits, candidate, config.effects.optInt("taps"), stages));
                    String description = FilterFacts.describe(facts);
                    String context = source == null ? UiStrings.t("参考设计 · ") : UiStrings.t("当前音源 · ");
                    result = description.isEmpty() ? facts.optString("error", UiStrings.t("当前组合没有分级资料")) : context + MainActivity.rate(rate) + "\n" + description;
                }
            } catch (Exception | LinkageError error) { result = UiStrings.f("分级资料暂不可用 · %1$s", MainActivity.message(error)); }
            String text = result;
            main.post(() -> { if (dialog.isShowing() && target == plan) target.setText(text); });
        });
    }
}
