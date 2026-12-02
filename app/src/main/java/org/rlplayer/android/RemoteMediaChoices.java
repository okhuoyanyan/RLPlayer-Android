package org.rlplayer.android;

import android.widget.ImageView;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;

final class RemoteMediaChoices {
    private final MainActivity host;
    private final RemoteModeController remote;
    private final BiConsumer<String, Boolean> changed;
    private final BiConsumer<LinearLayout, JSONObject> trackMenu;
    private PlayerSheet active, lyricPreview;
    private BooleanSupplier context;
    private int session;

    RemoteMediaChoices(MainActivity host, RemoteModeController remote, BiConsumer<String, Boolean> changed,
                       BiConsumer<LinearLayout, JSONObject> trackMenu) {
        this.host = host; this.remote = remote; this.changed = changed;
        this.trackMenu = trackMenu;
    }

    boolean available() {
        RemoteModeController.Snapshot state = remote.snapshot();
        return state != null && state.online && state.endpoint.mediaChoices;
    }

    static String revision(JSONObject status, String kind) {
        return status.optString(kind + "Revision", status.optString("mediaRevision"));
    }

    void close() {
        dismissPreview();
        if (active != null) active.dismiss();
        active = null;
    }

    void refresh() {
        if (active != null && !live(active)) close();
    }

    private PlayerSheet open(String title, BooleanSupplier valid) {
        close();
        PlayerSheet sheet = new PlayerSheet(host, title);
        active = sheet;
        context = valid;
        session = remote.sessionRevision();
        sheet.onDismiss(() -> {
            if (active == sheet) {
                active = null;
                dismissPreview();
            }
        });
        sheet.present();
        return sheet;
    }

    private boolean live(PlayerSheet sheet) {
        return sheet == active && sheet.showing() && session == remote.sessionRevision()
                && available() && context.getAsBoolean();
    }

    void select(String id, boolean cover, BooleanSupplier valid) {
        if (!available() || id.isEmpty() || !valid.getAsBoolean()) return;
        PlayerSheet sheet = open(cover ? UiStrings.t("选择电脑封面") : UiStrings.t("选择电脑歌词"), valid);
        host.hint(sheet.body, cover ? UiStrings.t("正在查找封面…") : UiStrings.t("正在查找歌词…"));
        options(sheet, id, cover, android.os.SystemClock.elapsedRealtime() + 30000);
    }

    private void options(PlayerSheet sheet, String id, boolean cover, long deadline) {
        if (!live(sheet)) return;
        String kind = cover ? "cover" : "lyrics";
        remote.request("GET", "/media/options?id=" + RemoteModeTransport.encode(id) + "&kind=" + kind, null, (reply, error) -> {
            if (!live(sheet)) return;
            if (reply == null) {
                failure(sheet, UiStrings.t("暂时无法读取候选"), () -> options(sheet, id, cover, newDeadline()));
                return;
            }
            if (reply.optBoolean("pending") && android.os.SystemClock.elapsedRealtime() < deadline) {
                sheet.body.postDelayed(() -> options(sheet, id, cover, deadline),
                        Math.max(300, Math.min(2000, reply.optInt("retryAfterMs", 750))));
                return;
            }
            sheet.updateBody(() -> {
                sheet.body.removeAllViews();
                String selected = reply.optString("selected");
                sheet.keepOpenOption(UiStrings.t("自动"), "", selected.isEmpty() || "auto".equals(selected),
                        () -> choose(sheet, id, kind, "auto"));
                JSONArray items = reply.optJSONArray("items");
                int count = 0;
                boolean listedSelection = false;
                for (int i = 0; items != null && i < Math.min(items.length(), 15); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) continue;
                    String choice = item.optString("id");
                    if (choice.isEmpty() || "auto".equals(choice)) continue;
                    listedSelection |= choice.equals(selected);
                    String detail = credit(item);
                    String label = cover ? UiStrings.f("封面 %1$d", ++count) : UiStrings.f("歌词 %1$d", ++count);
                    if (cover) cover(sheet, id, choice, label, detail, choice.equals(selected));
                    else {
                        String preview = item.optString("preview");
                        String excerpt = preview.substring(0, Math.min(240, preview.length()));
                        String caption = detail + (excerpt.isEmpty() ? "" : (detail.isEmpty() ? "" : "\n") + excerpt);
                        sheet.keepOpenOption(label, caption, choice.equals(selected),
                                () -> previewLyrics(sheet, id, choice, label, detail, preview));
                    }
                }
                if (!listedSelection && !selected.isEmpty() && !"auto".equals(selected))
                    host.hint(sheet.body, UiStrings.t("当前使用已选版本"));
                if (reply.optBoolean("pending")) {
                    host.line(sheet.body, null, UiStrings.t("重新查找"), UiStrings.t("电脑仍在查找候选"), () -> options(sheet, id, cover, newDeadline()));
                } else if (count == 0) {
                    host.hint(sheet.body, cover ? UiStrings.t("暂无可选封面") : UiStrings.t("暂无可选歌词"));
                }
            });
        });
    }

    private static long newDeadline() { return android.os.SystemClock.elapsedRealtime() + 30000; }

    private void cover(PlayerSheet sheet, String id, String choice, String label, String detail, boolean selected) {
        LinearLayout preview = host.ui().stack();
        sheet.body.addView(preview);
        host.hint(preview, label + " · " + UiStrings.t("正在查找封面…"));
        remote.mediaPreview(id, choice, (picture, error) -> {
            if (!live(sheet) || !preview.isAttachedToWindow()) {
                if (picture != null) picture.recycle();
                return;
            }
            preview.removeAllViews();
            if (picture == null) {
                host.hint(preview, label + " · " + UiStrings.t("暂时无法读取候选"));
                return;
            }
            ImageView image = new ImageView(host);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setContentDescription(UiStrings.f("%1$s预览", label));
            image.setImageBitmap(picture);
            preview.addView(image, host.ui().size(-1, 112));
            host.line(preview, null, label + (selected ? UiStrings.t(" · 已选") : ""), detail,
                    () -> choose(sheet, id, "cover", choice));
        });
    }

    private void previewLyrics(PlayerSheet options, String track, String choice, String label,
                               String detail, String text) {
        if (!live(options)) return;
        dismissPreview();
        PlayerSheet preview = new PlayerSheet(host, UiStrings.t("歌词预览"));
        lyricPreview = preview;
        PhysicalRemote.Anchor origin = PhysicalRemote.remember(options.body, options.body.findFocus());
        preview.onDismiss(() -> {
            if (lyricPreview == preview) lyricPreview = null;
            if (origin != null && live(options)) origin.restore(options.body);
        });
        host.section(preview.body, label, null, null);
        if (!detail.isEmpty()) host.hint(preview.body, detail);
        preview.keepOpenOption(UiStrings.t("使用这版歌词"), "", false, () -> {
            if (lyricPreview != preview || !live(options)) return;
            dismissPreview();
            choose(options, track, "lyrics", choice);
        });
        if (!text.isEmpty()) host.hint(preview.body, text);
        preview.present();
    }

    private void dismissPreview() {
        PlayerSheet preview = lyricPreview;
        lyricPreview = null;
        if (preview != null) preview.dismiss();
    }

    private void choose(PlayerSheet sheet, String id, String kind, String choice) {
        if (!live(sheet) || !sheet.body.isEnabled()) return;
        sheet.body.setEnabled(false);
        remote.request("POST", "/media/select", form(id, kind, choice), (reply, error) -> {
            sheet.body.setEnabled(true);
            if (reply != null) {
                changed.accept(id, "cover".equals(kind));
                if (live(sheet)) sheet.dismiss();
            } else if (live(sheet)) host.toast("cover".equals(kind) ? UiStrings.t("无法保存封面选择") : UiStrings.t("无法保存歌词选择"));
        });
    }

    void album(String id) {
        if (!available() || id.isEmpty()) return;
        PlayerSheet sheet = open(UiStrings.t("电脑专辑"), () -> true);
        host.hint(sheet.body, UiStrings.t("正在读取电脑专辑…"));
        loadAlbum(sheet, id);
    }

    private void loadAlbum(PlayerSheet sheet, String id) {
        remote.request("GET", "/media/album?id=" + RemoteModeTransport.encode(id), null, (reply, error) -> {
            if (!live(sheet)) return;
            if (reply == null) { failure(sheet, UiStrings.t("无法读取电脑专辑"), () -> loadAlbum(sheet, id)); return; }
            showAlbum(sheet, id, reply, 0);
        });
    }

    private void showAlbum(PlayerSheet sheet, String id, JSONObject reply, int offset) {
        sheet.body.removeAllViews();
        String title = reply.optString("title", UiStrings.t("电脑专辑"));
        int count = reply.optInt("count");
        host.section(sheet.body, title, null, null);
        ImageView artwork = new ImageView(host);
        artwork.setTag("remote-album-cover:" + id);
        artwork.setContentDescription(UiStrings.t("电脑专辑封面"));
        artwork.setScaleType(ImageView.ScaleType.FIT_CENTER);
        artwork.setVisibility(android.view.View.GONE);
        sheet.body.addView(artwork, host.ui().size(-1, 160));
        remote.cover(id, (bitmap, ignored) -> {
            if (bitmap == null) return;
            if (!live(sheet) || !artwork.isAttachedToWindow()) { bitmap.recycle(); return; }
            artwork.setImageBitmap(bitmap);
            artwork.setVisibility(android.view.View.VISIBLE);
        });
        if (count > 0) sheet.keepOpenOption(UiStrings.t("继承封面"), UiStrings.f("%1$s 首", count), false, () -> host.confirm(UiStrings.t("继承专辑封面？"),
                UiStrings.f("使用《%1$s》的专辑封面覆盖这 %2$s 首曲目的当前封面。", title, count), () -> inherit(sheet, id)));
        JSONArray items = reply.optJSONArray("items");
        if (items == null) return;
        int limit = 30;
        for (int i = offset; i < Math.min(offset + limit, items.length()); i++) {
            JSONObject track = items.optJSONObject(i);
            if (track == null) continue;
            String trackId = track.optString("id");
            PlayerUi ui = host.ui();
            LinearLayout row = ui.row(), words = ui.stack();
            String trackTitle = track.optString("title");
            host.line(words, "music", trackTitle, track.optString("artist"),
                    trackId.isEmpty() ? null : () -> remote.request("POST", "/command", play(trackId),
                            (result, failed) -> { if (result != null) sheet.dismiss(); else host.toast(failed); }));
            row.addView(words, ui.weight());
            if (!trackId.isEmpty()) row.addView(ui.iconButton("more", UiStrings.f("%1$s · 更多操作", trackTitle),
                    () -> trackMenu.accept(sheet.body, track)), ui.size(46, 48));
            sheet.body.addView(row);
        }
        if (offset > 0) host.line(sheet.body, null, UiStrings.t("上一页"), "", () -> showAlbum(sheet, id, reply, offset - limit));
        if (offset + limit < items.length()) host.line(sheet.body, null, UiStrings.t("下一页"), "", () -> showAlbum(sheet, id, reply, offset + limit));
    }

    private void inherit(PlayerSheet sheet, String id) {
        if (!live(sheet) || !sheet.body.isEnabled()) return;
        sheet.body.setEnabled(false);
        remote.request("POST", "/media/inherit", form(id, null, null), (result, error) -> {
            sheet.body.setEnabled(true);
            if (result != null) {
                changed.accept("", true);
                if (live(sheet)) host.toast(UiStrings.t("已继承电脑专辑封面"));
            } else if (live(sheet)) host.toast(UiStrings.t("无法保存专辑封面"));
        });
    }

    private void failure(PlayerSheet sheet, String error, Runnable retry) {
        sheet.updateBody(() -> {
            sheet.body.removeAllViews();
            host.hint(sheet.body, error);
            host.line(sheet.body, null, UiStrings.t("重试"), "", retry);
        });
    }

    private static JSONObject form(String id, String kind, String choice) {
        JSONObject fields = new JSONObject();
        try {
            fields.put("id", id);
            if (kind != null) fields.put("kind", kind).put("choice", choice);
            return fields;
        } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }

    private static JSONObject play(String id) {
        try { return form(id, null, null).put("action", "play"); }
        catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }

    private static String credit(JSONObject item) {
        StringBuilder result = new StringBuilder();
        for (String field : new String[]{"title", "artist", "album"}) {
            String value = item.optString(field);
            if (value.isEmpty()) continue;
            if (result.length() > 0) result.append(" · ");
            result.append(value);
        }
        double seconds = item.optDouble("duration", 0);
        if (Double.isFinite(seconds) && seconds > 0 && seconds <= 86400) {
            if (result.length() > 0) result.append(" · ");
            result.append(MainActivity.time(Math.round(seconds * 1000)));
        }
        return result.toString();
    }
}
