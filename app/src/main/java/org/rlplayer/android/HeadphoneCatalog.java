package org.rlplayer.android;

import android.content.res.AssetManager;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class HeadphoneCatalog {
    private static final ExecutorService DISK = Executors.newSingleThreadExecutor();
    private static volatile List<HeadphoneCatalogData.Model> index;

    static void show(MainActivity host, JSONObject effects, Consumer<JSONObject> save) {
        show(host, effects, host.bankLabel(host.bank()), save);
    }

    static void show(MainActivity host, JSONObject effects, String targetLabel, Consumer<JSONObject> save) {
        PlayerUi ui = host.ui();
        PlayerSheet dialog = new PlayerSheet(host, UiStrings.t("OPRA 耳机数据库"), false);
        LinearLayout pane = dialog.body;
        TextView status = ui.label(UiStrings.t("正在读取内置 OPRA 耳机目录…"), 13, ui.copy, false);
        pane.addView(status);
        EditText query = new EditText(host);
        query.setTextColor(ui.ink);
        query.setHintTextColor(ui.copy);
        query.setHint(UiStrings.t("搜索品牌或型号"));
        query.setSingleLine(true);
        query.setEnabled(false);
        query.setBackground(ui.box(ui.field, 10, true));
        query.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        ui.gap(pane, 8);
        pane.addView(query, ui.size(-1, 45));
        ui.gap(pane, 5);
        ListView models = new ListView(host);
        ModelRows rows = new ModelRows(ui);
        models.setAdapter(rows);
        pane.addView(models, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight(host, ui)));
        TextView credits = ui.chip(UiStrings.t("来源与许可"), false, () -> {
            dialog.dismiss();
            license(host, () -> show(host, effects, targetLabel, save));
        });
        pane.addView(credits, ui.size(-1, 40));
        dialog.present();
        pane.setFocusableInTouchMode(true);
        pane.requestFocus();
        models.setOnItemClickListener((parent, view, position, id) -> {
            HeadphoneCatalogData.Model selected = rows.getItem(position);
            dialog.dismiss();
            profiles(host, selected, effects, targetLabel, save);
        });
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int count, int after) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                filter(rows, status, models, value.toString());
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        AssetManager assets = host.getAssets();
        DISK.execute(() -> {
            try {
                if (index == null) index = HeadphoneCatalogData.readIndex(assets.open(HeadphoneCatalogData.ASSET + "index.json"));
                host.runOnUiThread(() -> {
                    if (!dialog.showing() || host.isDestroyed()) return;
                    query.setEnabled(true);
                    filter(rows, status, models, query.getText().toString());
                });
            } catch (Exception error) {
                host.runOnUiThread(() -> { if (dialog.showing()) status.setText(UiStrings.t("无法读取内置 OPRA 目录。")); });
            }
        });
    }

    private static void filter(ModelRows rows, TextView status, ListView list, String query) {
        if (index == null) return;
        String folded = HeadphoneCatalogData.folded(query);
        ArrayList<HeadphoneCatalogData.Model> matches = new ArrayList<>();
        int count = 0;
        for (HeadphoneCatalogData.Model model : index) {
            if (!model.matches(folded)) continue;
            count++;
            if (matches.size() < 150) matches.add(model);
        }
        rows.items = matches;
        rows.notifyDataSetChanged();
        if (!matches.isEmpty()) list.setSelection(0);
        status.setText(count == 0 ? UiStrings.t("未找到匹配型号") : UiStrings.f("内置离线目录 · %1$s 个型号%2$s", count, (count > matches.size() ? UiStrings.f("，显示前 %1$s 项，可输入品牌或型号缩小范围", matches.size()) : "")));
    }

    private static int listHeight(MainActivity host, PlayerUi ui) {
        return ui.dp(Math.max(116, Math.min(380, host.getResources().getConfiguration().screenHeightDp - 212)));
    }

    private static void profiles(MainActivity host, HeadphoneCatalogData.Model model,
                                 JSONObject effects, String targetLabel, Consumer<JSONObject> save) {
        PlayerUi ui = host.ui();
        PlayerSheet dialog = new PlayerSheet(host, model.label());
        LinearLayout list = dialog.body;
        TextView status = ui.label(UiStrings.t("正在读取离线测量配置…"), 13, ui.copy, false);
        list.addView(status);
        dialog.present();
        AssetManager assets = host.getAssets();
        DISK.execute(() -> {
            try {
                List<HeadphoneCatalogData.Profile> profiles = HeadphoneCatalogData.readProfiles(assets.open(HeadphoneCatalogData.asset(model)), model);
                host.runOnUiThread(() -> {
                    if (!dialog.showing() || host.isDestroyed()) return;
                    status.setText(profiles.isEmpty() ? UiStrings.t("该型号没有收录测量配置。")
                            : UiStrings.f("%1$s 套测量配置 · 请根据作者与目标曲线挑选", profiles.size()));
                    for (HeadphoneCatalogData.Profile profile : profiles) {
                        host.line(list, null, profile.label(), profile.supported() ? "" : profile.unavailable,
                                () -> preview(host, model, profile, effects, targetLabel, save, dialog));
                    }
                    dialog.option(UiStrings.t("返回型号"), "", false, () -> show(host, effects, targetLabel, save));
                });
            } catch (Exception error) {
                host.runOnUiThread(() -> { if (dialog.showing()) status.setText(UiStrings.t("无法读取该型号的内置配置。")); });
            }
        });
    }

    private static void preview(MainActivity host, HeadphoneCatalogData.Model model, HeadphoneCatalogData.Profile profile,
                                JSONObject effects, String targetLabel, Consumer<JSONObject> save, PlayerSheet previous) {
        PlayerUi ui = host.ui();
        PlayerSheet sheet = new PlayerSheet(host, model.label());
        LinearLayout body = sheet.body;
        ui.gap(body, 6);
        body.addView(ui.label(profile.label(), 17, ui.ink, true));
        body.addView(ui.label("OPRA · CC BY-SA 4.0", 12, ui.muted, false));
        ui.gap(body, 10);
        if (!profile.supported()) {
            body.addView(ui.label(profile.unavailable, 14, ui.copy, false));
        } else {
            try {
                JSONArray bands = profile.bands();
                JSONObject correction = profile.into(model, effects);
                body.addView(ui.label(String.format(Locale.ROOT, UiStrings.t("前级 %+.2f dB  ·  %d 段校正"),
                        profile.gain(), bands.length()), 19, ui.accent, true));
                TextView feedback = ui.label("", 13, ui.copy, false);
                feedback.setVisibility(View.GONE);
                body.addView(feedback);
                if (profile.gain() > 0) host.hint(body, UiStrings.t("此配置提高前级增益，强信号可留出额外音量余量。"));
                ui.gap(body, 9);
                body.addView(ui.chip(UiStrings.t("导入到参数均衡器"), true, () -> host.confirm(UiStrings.f("覆盖 %1$s 的参数均衡器？", targetLabel),
                        UiStrings.t("将使用这套耳机曲线替换现有频段和前级增益。"), () -> {
                    try {
                        save.accept(correction);
                        sheet.dismiss();
                        previous.dismiss();
                    } catch (IllegalArgumentException error) {
                        feedback.setText(error.getMessage());
                        feedback.setVisibility(View.VISIBLE);
                    }
                })), ui.size(-1, 43));
                PlaybackService.State playback = host.remoteMode() ? null : host.playback();
                int rate = playback == null || playback.track == null ? 0 : playback.track.sampleRate;
                boolean outOfBand = false;
                ui.gap(body, 9);
                for (int i = 0; i < bands.length(); i++) {
                    JSONObject band = bands.getJSONObject(i);
                    outOfBand |= rate > 0 && band.getDouble("hz") > .49 * rate;
                    String code = band.getString("type");
                    String type = "PK".equals(code) ? UiStrings.t("峰值") : "LS".equals(code) ? UiStrings.t("低架") : UiStrings.t("高架");
                    LinearLayout row = ui.row();
                    row.setMinimumHeight(ui.dp(38));
                    row.addView(ui.label(type + "  ·  " + band.get("hz") + " Hz", 14, ui.ink, false), ui.weight());
                    row.addView(ui.label(String.format(Locale.ROOT, "%+.2f dB    Q %s",
                            band.getDouble("db"), band.get("q")), 13, ui.copy, false));
                    body.addView(row);
                    ui.rule(body);
                }
                if (outOfBand) host.hint(body, UiStrings.t("当前曲目的采样率不足以应用全部频段，可保存供其他曲目使用。"));
            } catch (Exception error) {
                host.hint(body, UiStrings.f("这套配置无法应用 · %1$s", MainActivity.message(error)));
            }
        }
        if (!profile.sourceLink.isEmpty()) {
            TextView source = ui.label(profile.sourceLink, 12, ui.muted, false);
            source.setTextIsSelectable(true);
            body.addView(source);
        }
        sheet.option(UiStrings.t("返回测量配置"), "", false, () -> {});
        sheet.present();
    }

    private static void license(MainActivity host, Runnable back) {
        PlayerUi ui = host.ui();
        TextView notice = ui.label("", 14, ui.ink, false);
        try { notice.setText(HeadphoneCatalogData.utf8(host.getAssets().open(HeadphoneCatalogData.ASSET + "NOTICE.txt"))); }
        catch (Exception error) { notice.setText("Open Profiles for Revealing Audio · CC BY-SA 4.0\nhttps://github.com/opra-project/OPRA"); }
        notice.setTextIsSelectable(true);
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("OPRA 来源与许可"));
        sheet.body.addView(notice);
        sheet.option(UiStrings.t("返回目录"), "", false, back);
        sheet.present();
    }

    private static final class ModelRows extends BaseAdapter {
        final PlayerUi ui;
        List<HeadphoneCatalogData.Model> items = Collections.emptyList();
        ModelRows(PlayerUi ui) { this.ui = ui; }
        @Override public int getCount() { return items.size(); }
        @Override public HeadphoneCatalogData.Model getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View old, ViewGroup parent) {
            TextView row = old == null ? ui.label("", 15, ui.ink, false) : (TextView) old;
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setMinHeight(ui.dp(44));
            row.setText(getItem(position).label());
            return row;
        }
    }
}
