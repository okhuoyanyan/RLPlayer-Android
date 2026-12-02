package org.rlplayer.android;

import android.app.Activity;
import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class EqImport {
    private static final int MAX_BYTES = 64 * 1024;
    private static final ExecutorService READER = Executors.newSingleThreadExecutor();

    interface Listener {
        void apply(int bank, Result result);
    }

    static final class Result {
        final String fileName;
        final boolean hasPreamp;
        final double preampDb;
        final JSONArray bands = new JSONArray();
        final EqPresetText parsed;

        Result(String fileName, EqPresetText parsed) throws JSONException {
            this.fileName = fileName;
            this.parsed = parsed;
            hasPreamp = parsed.hasPreamp;
            preampDb = parsed.preampDb;
            for (EqPresetText.Band band : parsed.bands) {
                bands.put(new JSONObject().put("type", band.type).put("hz", band.hz).put("db", band.db).put("q", band.q));
            }
        }

        JSONObject headphoneEffects(JSONObject current) {
            try {
                JSONObject saved = new JSONObject(current.toString());
                JSONObject prior = saved.optJSONObject("headphoneEq");
                JSONObject eq = new JSONObject().put("enabled", true).put("name", fileName).put("eq", bands)
                        .put("eqPreampDb", hasPreamp ? preampDb : prior == null ? 0.0 : prior.optDouble("eqPreampDb", 0.0));
                return saved.put("headphoneEq", eq);
            } catch (JSONException error) {
                throw new IllegalArgumentException(UiStrings.t("无法保存耳机校正曲线"), error);
            }
        }
    }

    static void preview(Activity host, Uri picked, Listener apply) {
        readPreview(host, picked, result -> show(host, result, apply));
    }

    static void previewReplacement(MainActivity host, Uri picked, String bank, Consumer<Result> apply) {
        readPreview(host, picked, result -> {
            String description = UiStrings.f("%1$s · %2$s 个频段", result.fileName, result.bands.length());
            host.confirm(UiStrings.f("覆盖 %1$s 的参数均衡器？", bank), UiStrings.f("%1$s。将替换这组现有的频段和前级增益。", description), () -> {
                try { apply.accept(result); }
                catch (IllegalArgumentException invalid) { host.toast(invalid.getMessage()); }
            });
        });
    }

    static void previewHeadphone(Activity host, Uri picked, Consumer<Result> apply) {
        readPreview(host, picked, result -> dialogFor(host).setTitle(UiStrings.t("导入耳机校正"))
                .setMessage(UiStrings.f("%1$s\n%2$s 个滤波段%3$s", result.fileName, result.bands.length(), (result.hasPreamp ? String.format(Locale.ROOT, UiStrings.t("\n前级 %+.2f dB"), result.preampDb) : "")))
                .setNegativeButton(UiStrings.t("取消"), null)
                .setPositiveButton(UiStrings.t("保存为耳机曲线"), (dialog, which) -> apply.accept(result)).show());
    }

    private static void readPreview(Activity host, Uri picked, Consumer<Result> preview) {
        if (picked == null) return;
        ContentResolver resolver = host.getContentResolver();
        READER.execute(() -> {
            try {
                Result result = new Result(fileName(resolver, picked), EqPresetText.parse(read(resolver, picked)));
                host.runOnUiThread(() -> {
                    if (!host.isFinishing() && !host.isDestroyed()) preview.accept(result);
                });
            } catch (IOException | JSONException | RuntimeException problem) {
                host.runOnUiThread(() -> {
                    if (!host.isFinishing() && !host.isDestroyed()) {
                        String reason = problem.getMessage();
                        dialogFor(host).setTitle(UiStrings.t("无法导入均衡预设"))
                                .setMessage(reason == null ? UiStrings.t("无法读取所选文本。") : reason)
                                .setPositiveButton(UiStrings.t("关闭"), null).show();
                    }
                });
            }
        });
    }

    private static void show(Activity host, Result result, Listener apply) {
        PlayerUi ui = host instanceof MainActivity ? ((MainActivity) host).ui() : new PlayerUi(host, true, false);
        LinearLayout content = ui.stack();
        content.setPadding(ui.dp(3), ui.dp(8), ui.dp(3), ui.dp(4));
        TextView info = ui.label("", 14, ui.copy, false);
        info.setLineSpacing(ui.dp(3), 1);
        StringBuilder text = new StringBuilder(result.fileName).append('\n');
        if (result.hasPreamp) text.append(String.format(Locale.ROOT, UiStrings.t("EQ 前级 %+.2f dB%n"), result.preampDb));
        else text.append(UiStrings.t("保留所选参数组原有 EQ 前级。\n"));
        if (result.parsed.disabled > 0) text.append(UiStrings.t("跳过 ")).append(result.parsed.disabled).append(UiStrings.t(" 个已关闭的滤波段。\n"));
        if (result.bands.length() > 0) text.append(UiStrings.t("已启用的滤波段将替换所选参数组的 EQ。\n"));
        for (EqPresetText.Band band : result.parsed.bands) {
            text.append(String.format(Locale.ROOT, "%s  %.2f Hz  %+.2f dB  Q %.3f%n", band.type, band.hz, band.db, band.q));
        }
        text.append(UiStrings.t("选择保存到的参数组"));
        info.setText(text.toString());
        content.addView(info);
        LinearLayout banks = ui.row();
        int[] selected = {-1};
        TextView[] choices = new TextView[4];
        content.addView(banks);
        TextView error = ui.label("", 13, ui.ink, false);
        content.addView(error);
        ScrollView scroll = new ScrollView(host);
        scroll.addView(content);
        PlayerDialog dialog = dialogFor(host).setTitle(UiStrings.t("预览 REW / AutoEQ")).setView(scroll)
                .setNegativeButton(UiStrings.t("取消"), null).setPositiveButton(UiStrings.t("保存到参数组"), null).create();
        dialog.setOnShowListener(ignored -> {
            TextView save = dialog.getButton(PlayerDialog.BUTTON_POSITIVE);
            save.setEnabled(false);
            for (int i = 0; i < choices.length; i++) {
                final int index = i;
                TextView bank = ui.chip(String.valueOf((char) ('A' + i)), false, () -> {
                    selected[0] = index;
                    for (int j = 0; j < choices.length; j++) {
                        boolean on = j == index;
                        choices[j].setSelected(on);
                        choices[j].setTextColor(on ? ui.onAccent : ui.copy);
                        choices[j].setBackground(ui.box(on ? ui.accent : ui.field, 8, !on));
                    }
                    save.setEnabled(true); save.setAlpha(1f); error.setText("");
                });
                choices[i] = bank;
                if (i > 0) ui.gap(banks, 6);
                banks.addView(bank, ui.weight());
            }
            save.setAlpha(.5f);
            save.setOnClickListener(view -> {
                try {
                    int bank = selected[0];
                    if (bank < 0) return;
                    apply.apply(bank, result);
                    dialog.dismiss();
                } catch (IllegalArgumentException invalid) {
                    error.setText(invalid.getMessage());
                }
            });
        });
        dialog.show();
    }

    private static PlayerDialog.Builder dialogFor(Activity host) {
        return host instanceof MainActivity ? ((MainActivity) host).dialog() : new PlayerDialog.Builder(host, new PlayerUi(host, true, false));
    }

    static void validateGain(JSONObject previous, Result result) {
        double preamp = result.hasPreamp ? result.preampDb : previous.optDouble("eqPreampDb", 0);
        EqPresetText.nativeGain(previous.optDouble("volumeDb", 0), previous.optDouble("headroomDb", 0), preamp);
    }

    private static String read(ContentResolver resolver, Uri picked) throws IOException {
        try (InputStream input = resolver.openInputStream(picked)) {
            if (input == null) throw new IOException(UiStrings.t("所选文件无法打开。"));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            for (int count; (count = input.read(buffer)) >= 0; ) {
                if (bytes.size() + count > MAX_BYTES) throw new IOException(UiStrings.t("预设文本超过 64 KiB。"));
                bytes.write(buffer, 0, count);
            }
            byte[] data = bytes.toByteArray();
            Charset charset = StandardCharsets.UTF_8;
            if (data.length >= 2 && ((data[0] == (byte) 0xff && data[1] == (byte) 0xfe)
                    || (data[0] == (byte) 0xfe && data[1] == (byte) 0xff))) charset = StandardCharsets.UTF_16;
            String value = charset.newDecoder().decode(ByteBuffer.wrap(data)).toString();
            if (value.indexOf(0) >= 0) throw new IOException(UiStrings.t("请使用 UTF-8 或带 BOM 的 UTF-16 文本。"));
            return value;
        }
    }

    private static String fileName(ContentResolver resolver, Uri picked) {
        try (Cursor row = resolver.query(picked, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) {
                String name = row.getString(0);
                return name.substring(0, Math.min(160, name.length()));
            }
        } catch (RuntimeException ignored) {
            // Some document providers expose a stream without a display name.
        }
        return UiStrings.t("所选文本");
    }
}
