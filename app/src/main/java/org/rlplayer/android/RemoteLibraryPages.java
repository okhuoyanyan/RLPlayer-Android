package org.rlplayer.android;

import android.view.View;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

final class RemoteLibraryPages {
    private static final int PAGE_SIZE = 30;
    private final MainActivity host;
    private final RemoteModeController remote;
    private PlayerSheet pane;
    private Runnable reload;
    private int pageGeneration, session = -1;
    private boolean reachable, writing;
    private String owner = "";
    private LinearLayout home;
    private JSONObject homeLists;
    private int homeSession = -1, homeGeneration;
    private boolean homeOnline;

    RemoteLibraryPages(MainActivity host, RemoteModeController remote) {
        this.host = host;
        this.remote = remote;
    }

    void close() {
        if (pane != null) pane.dismiss();
    }

    void refresh() {
        refreshHome(false);
        if (pane == null || !pane.showing()) return;
        RemoteModeController.Snapshot snapshot = remote.snapshot();
        boolean online = snapshot != null && snapshot.online;
        int next = remote.sessionRevision();
        if (online && !owner.isEmpty() && !owner.equals(snapshot.endpoint.address)) {
            if (reload == null) return;
            ++pageGeneration;
            writing = false;
            reload = null;
            failed(UiStrings.t("电脑已切换，请从当前电脑曲库重新打开"));
            return;
        }
        if (online != reachable || next != session) {
            reachable = online;
            if (online && owner.isEmpty()) owner = snapshot.endpoint.address;
            session = next;
            writing = false;
            if (reload != null) reload.run();
        }
    }

    void playlists() { open(UiStrings.t("电脑歌单")); list(0, ""); }
    void addTrack(String id) { open(UiStrings.t("加入电脑歌单")); list(0, id); }

    void home(LinearLayout section) {
        home = section;
        homeLists = null;
        ++homeGeneration;
        if (section != null) refreshHome(true);
    }

    private void refreshHome(boolean force) {
        if (home == null) return;
        RemoteModeController.Snapshot snapshot = remote.snapshot();
        boolean connected = snapshot != null && snapshot.online;
        int connection = remote.sessionRevision();
        if (!force && connection == homeSession && connected == homeOnline) return;
        homeSession = connection;
        homeOnline = connected;
        homeLists = null;
        int generation = ++homeGeneration;
        showHome(connected ? UiStrings.t("正在读取电脑资料…") : UiStrings.t("电脑未连接"));
        if (!connected) return;
        remote.request("GET", "/playlists?offset=0&limit=4", null, (reply, error) -> {
            if (home == null || generation != homeGeneration || connection != remote.sessionRevision()) return;
            homeLists = reply;
            showHome(reply == null ? explanation(error) : "");
        });
    }

    private void showHome(String hint) {
        home.removeAllViews();
        JSONObject lists = homeLists;
        String revision = lists == null ? "" : lists.optString("revision");
        JSONArray items = lists == null ? null : lists.optJSONArray("playlists");
        boolean more = items != null && lists.optInt("total", items.length()) > items.length();
        host.listeningHeading(home, UiStrings.t("我的歌单"), more ? this::playlists : null,
                UiStrings.t("新建电脑歌单"), revision.isEmpty() ? null : () -> {
                    open(UiStrings.t("电脑歌单"));
                    editName(UiStrings.t("新建电脑歌单"), "", "create", "", revision, () -> list(0, ""));
                });
        if (!hint.isEmpty()) { host.hint(home, hint); return; }
        if (items == null || items.length() == 0) { host.hint(home, UiStrings.t("暂无歌单")); return; }
        for (int index = 0; index < items.length(); index++) {
            JSONObject playlist = items.optJSONObject(index);
            if (playlist == null || playlist.optString("id").isEmpty()) continue;
            String id = playlist.optString("id");
            host.line(home, "queue", playlist.optString("name"), UiStrings.f("%1$s 首", playlist.optInt("count")), () -> {
                open(UiStrings.t("电脑歌单"));
                details(id, 0);
            });
        }
    }

    private void open(String title) {
        if (pane != null && pane.showing()) pane.dismiss();
        PlayerSheet opened = new PlayerSheet(host, title);
        pane = opened;
        RemoteModeController.Snapshot snapshot = remote.snapshot();
        reachable = snapshot != null && snapshot.online;
        owner = snapshot == null ? "" : snapshot.endpoint.address;
        session = remote.sessionRevision();
        opened.onDismiss(() -> {
            if (pane != opened) return;
            pane = null;
            reload = null;
            writing = false;
            pageGeneration++;
        });
        opened.present();
    }

    private int loading(Runnable retry) {
        reload = retry;
        writing = false;
        pane.body.removeAllViews();
        host.hint(pane.body, UiStrings.t("正在读取电脑资料…"));
        return ++pageGeneration;
    }

    private boolean live(int page) { return pane != null && pane.showing() && page == pageGeneration; }
    private void failed(String error) {
        pane.body.removeAllViews();
        host.hint(pane.body, explanation(error));
        if (reload != null) host.line(pane.body, null, UiStrings.t("重试"), "", reload);
    }

    static String explanation(String error) {
        if (error == null || error.isEmpty()) return UiStrings.t("电脑资料暂时不可用");
        return error.contains("端点不存在") || error.contains("（404）")
                ? UiStrings.t("电脑版本可能未提供此功能，或资料已移除。可升级电脑版后重新打开。") : error;
    }

    private void list(int offset, String trackId) {
        int page = loading(() -> list(offset, trackId));
        remote.request("GET", "/playlists?offset=" + offset + "&limit=" + PAGE_SIZE, null, (reply, error) -> {
            if (!live(page)) return;
            if (reply == null) { failed(error); return; }
            pane.body.removeAllViews();
            String revision = reply.optString("revision");
            if (!revision.isEmpty())
                host.line(pane.body, null, UiStrings.t("新建电脑歌单"), "", () -> editName(UiStrings.t("新建电脑歌单"), "", "create", "", revision,
                        () -> list(0, trackId)));
            JSONArray playlists = reply.optJSONArray("playlists");
            for (int i = 0; playlists != null && i < playlists.length(); i++) {
                JSONObject row = playlists.optJSONObject(i);
                if (row == null) continue;
                String id = row.optString("id"), name = row.optString("name");
                host.line(pane.body, "queue", name, UiStrings.f("%1$s 首", row.optInt("count")),
                        () -> {
                            if (trackId.isEmpty()) details(id, 0);
                            else mutate(form("append", id, revision, "trackId", trackId), () -> list(offset, trackId),
                                    saved -> { host.toast(UiStrings.t("已加入电脑歌单")); if (pane != null) pane.dismiss(); });
                        });
            }
            if (playlists == null || playlists.length() == 0) host.hint(pane.body, UiStrings.t("电脑还没有歌单"));
            paging(offset, reply.optInt("total"), next -> list(next, trackId));
        });
    }

    private void details(String id, int offset) {
        int page = loading(() -> details(id, offset));
        remote.request("GET", "/playlists?id=" + RemoteModeTransport.encode(id) + "&offset=" + offset + "&limit=" + PAGE_SIZE,
                null, (reply, error) -> {
                    if (!live(page)) return;
                    if (reply == null) { failed(error); return; }
                    JSONObject item = reply.optJSONObject("playlist");
                    if (item == null) { failed(UiStrings.t("电脑未返回歌单信息")); return; }
                    pane.body.removeAllViews();
                    String name = item.optString("name"), revision = reply.optString("revision");
                    int count = item.optInt("count");
                    host.line(pane.body, "back", UiStrings.t("返回电脑歌单"), "", () -> list(0, ""));
                    host.section(pane.body, name, null, null);
                    if (count > 0) host.line(pane.body, "play", UiStrings.t("在电脑播放整张歌单"), UiStrings.f("%1$s 首", count), () -> play(id, revision, 0));
                    host.line(pane.body, null, UiStrings.t("重命名"), "", () -> editName(UiStrings.t("重命名电脑歌单"), name, "rename", id, revision,
                            () -> details(id, offset)));
                    host.line(pane.body, null, UiStrings.t("删除电脑歌单"), "", () ->
                            host.confirm(UiStrings.t("删除电脑歌单？"), name, () -> mutate(form("delete", id, revision, null, null),
                                    () -> details(id, offset), saved -> list(0, ""))));
                    JSONArray tracks = reply.optJSONArray("tracks");
                    for (int i = 0; tracks != null && i < tracks.length(); i++) {
                        JSONObject track = tracks.optJSONObject(i);
                        if (track == null) continue;
                        int from = offset + i;
                        String title = track.optString("title");
                        View row = host.line(pane.body, "music", title, credit(track), () -> playlistTrack(id, offset, revision, from, count, title));
                        row.setContentDescription(UiStrings.f("%1$s · 歌单操作", title));
                    }
                    if (count == 0) host.hint(pane.body, UiStrings.t("歌单为空"));
                    paging(offset, reply.optInt("total"), next -> details(id, next));
                });
    }

    private void playlistTrack(String id, int offset, String revision, int index, int count, String title) {
        PlayerSheet deck = new PlayerSheet(host, title);
        deck.option(UiStrings.t("从这首开始播放电脑歌单"), "", false, () -> play(id, revision, index));
        if (index > 0) deck.option(UiStrings.t("上移一位"), "", false, () -> move(id, offset, revision, index, index - 1));
        if (index + 1 < count) deck.option(UiStrings.t("下移一位"), "", false, () -> move(id, offset, revision, index, index + 1));
        deck.option(UiStrings.t("从电脑歌单移除"), "", false, () -> host.confirm(UiStrings.t("从电脑歌单移除？"), title, () ->
                mutate(form("remove", id, revision, "from", Integer.toString(index)), () -> details(id, offset),
                        saved -> details(id, offset))));
        deck.present();
    }

    private void play(String id, String revision, int index) {
        host.confirm(UiStrings.t("在电脑播放此歌单？"), UiStrings.t("会替换电脑当前播放队列。"),
                () -> mutate(form("play", id, revision, "from", Integer.toString(index)), reload,
                        saved -> { host.toast(UiStrings.t("电脑已接收播放请求")); if (pane != null) pane.dismiss(); }));
    }

    private void move(String id, int offset, String revision, int index, int target) {
        JSONObject request = form("move", id, revision, "from", Integer.toString(index));
        put(request, "to", Integer.toString(target));
        mutate(request, () -> details(id, offset), saved -> details(id, offset));
    }

    private void editName(String title, String initial, String action, String id, String revision, Runnable retry) {
        PlayerSheet name = new PlayerSheet(host, title);
        EditText field = host.ui().input(UiStrings.t("电脑歌单名称"));
        field.setContentDescription(UiStrings.t("电脑歌单名称"));
        field.setSingleLine(true);
        field.setText(initial);
        name.body.addView(field);
        host.line(name.body, null, UiStrings.t("保存电脑歌单"), "", () -> {
            String text = field.getText().toString().trim();
            if (text.isEmpty() || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 120) {
                host.ui().inputError(field, UiStrings.t("请输入不超过 120 字节的歌单名称")); return;
            }
            name.dismiss();
            mutate(form(action, id, revision, "name", text), retry, saved -> {
                JSONObject item = saved.optJSONObject("playlist");
                if ("rename".equals(action) && item != null) details(item.optString("id"), 0);
                else retry.run();
            });
        });
        name.present();
    }

    private void mutate(JSONObject fields, Runnable retry, java.util.function.Consumer<JSONObject> done) {
        if (pane == null || !pane.showing() || writing) return;
        RemoteModeController.Snapshot snapshot = remote.snapshot();
        if (snapshot == null || !snapshot.online || session != remote.sessionRevision()
                || !owner.equals(snapshot.endpoint.address)) {
            host.toast(UiStrings.t("电脑连接已变动，请刷新后重试"));
            refresh();
            return;
        }
        if (fields.optString("ifRevision").isEmpty()) { failed(UiStrings.t("电脑歌单版本未知，请刷新后重试")); return; }
        int page = pageGeneration;
        writing = true;
        remote.request("POST", "/playlists", fields, (reply, error) -> {
            if (!live(page)) return;
            writing = false;
            if (reply == null) {
                host.toast(explanation(error));
                if (retry != null) retry.run();
            } else {
                done.accept(reply);
                refreshHome(true);
            }
        });
    }

    void artist(String trackId, String name) {
        open(UiStrings.t("电脑艺人资料"));
        artistPage(trackId, name, 0);
    }

    private void artistPage(String id, String name, int attempt) {
        int page = loading(() -> artistPage(id, name, 0));
        remote.request("GET", "/artist?id=" + RemoteModeTransport.encode(id), null, (reply, error) -> {
            if (!live(page)) return;
            if (reply == null || (reply.has("id") && !id.equals(reply.optString("id")))) {
                pane.body.removeAllViews();
                host.hint(pane.body, reply == null ? explanation(error) : UiStrings.t("电脑返回了其他曲目的艺人资料"));
                return;
            }
            pane.body.removeAllViews();
            String identity = reply.optString("name", name), text = reply.optString("description");
            PlayerUi ui = host.ui();
            String displayName = identity.isEmpty() ? name : identity;
            LinearLayout header = ui.row();
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(0, ui.dp(10), 0, ui.dp(12));
            FrameLayout frame = new FrameLayout(host);
            frame.setBackground(ui.box(ui.tint, 38, false));
            frame.setClipToOutline(true);
            String initial = displayName.isEmpty() ? "♪" : displayName.substring(0, displayName.offsetByCodePoints(0, 1));
            TextView monogram = ui.label(initial, 27, ui.accent, true);
            monogram.setGravity(Gravity.CENTER);
            monogram.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            frame.addView(monogram, new FrameLayout.LayoutParams(-1, -1));
            header.addView(frame, ui.size(72, 72));
            ui.gap(header, 15);
            TextView artist = ui.label(displayName, 24, ui.ink, true);
            header.addView(artist, ui.weight());
            pane.body.addView(header);
            if (reply.optBoolean("hasImage")) {
                ImageView image = new ImageView(host);
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                image.setVisibility(View.GONE);
                frame.addView(image, new FrameLayout.LayoutParams(-1, -1));
                remote.portrait(id, (picture, failed) -> {
                    if (!live(page)) return;
                    if (picture != null) {
                        image.setImageBitmap(picture);
                        image.setContentDescription(UiStrings.t("电脑艺人头像"));
                        image.setVisibility(View.VISIBLE);
                    }
                });
            }
            if (!text.isEmpty()) {
                ui.rule(pane.body);
                TextView biography = ui.label(text, 15, ui.copy, false);
                biography.setLineSpacing(ui.dp(4), 1);
                biography.setPadding(0, ui.dp(13), 0, ui.dp(6));
                pane.body.addView(biography);
            }
            boolean pending = reply.optBoolean("pending");
            if (text.isEmpty() && !reply.optBoolean("hasImage"))
                host.hint(pane.body, pending ? UiStrings.t("电脑正在查找艺人资料…") : UiStrings.t("电脑没有可用的艺人资料"));
            if (pending && attempt < 3) pane.body.postDelayed(() -> {
                if (live(page)) artistPage(id, name, attempt + 1);
            }, 1800);
        });
    }

    private void paging(int offset, int total, java.util.function.IntConsumer next) {
        if (offset > 0) host.line(pane.body, null, UiStrings.t("上一页"), "", () -> next.accept(Math.max(0, offset - PAGE_SIZE)));
        if (offset + PAGE_SIZE < total) host.line(pane.body, null, UiStrings.t("下一页"), "", () -> next.accept(offset + PAGE_SIZE));
    }

    private static String credit(JSONObject track) {
        return String.join(" · ", java.util.Arrays.asList(track.optString("artist"), track.optString("album"))).replaceFirst("^( · )|( · )$", "");
    }

    private static JSONObject form(String action, String id, String revision, String key, String value) {
        JSONObject result = new JSONObject();
        put(result, "action", action); put(result, "ifRevision", revision);
        if (!id.isEmpty()) put(result, "id", id);
        if (key != null) put(result, key, value);
        return result;
    }

    private static void put(JSONObject result, String key, String value) {
        try { result.put(key, value); }
        catch (org.json.JSONException malformed) { throw new IllegalArgumentException(malformed); }
    }
}
