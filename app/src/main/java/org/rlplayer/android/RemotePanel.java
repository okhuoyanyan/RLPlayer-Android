package org.rlplayer.android;

import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

final class RemotePanel {
    private interface Command { void send(PcRemote client) throws Exception; }
    private final MainActivity activity;
    private final SharedPreferences preferences;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private PcRemote remote;
    private JSONObject state, queue;
    private PlayerDialog panel;
    private EditText address;
    private TextView feedback, connect, refresh, resume, pause, stop, handoffButton, transfer, console;
    private ListView tracks;
    private boolean busy;
    private AtomicBoolean handoff;
    private String handoffDiagnostic = "";
    private String notice = "";

    RemotePanel(MainActivity activity) {
        this.activity = activity;
        preferences = activity.getSharedPreferences("pc-remote", MainActivity.MODE_PRIVATE);
    }

    void close() {
        cancelHandoff();
        worker.shutdownNow();
    }

    String summary() {
        if (remote == null) return UiStrings.t("连接电脑并操作真实播放队列");
        return UiStrings.f("电脑曲库 → 电脑播放 · %1$s · %2$s", remote.address(), stateName());
    }

    void show(PlayerUi ui) {
        if (panel != null && panel.isShowing()) return;
        LinearLayout body = ui.stack();
        body.setPadding(ui.dp(15), ui.dp(2), ui.dp(15), ui.dp(5));
        body.addView(ui.label(UiStrings.t("电脑曲库 → 电脑播放"), 15, ui.ink, true)); ui.gap(body, 5);
        body.addView(ui.label(UiStrings.t("同一局域网 · 电脑版需启用局域网访问 · 默认端口 8899"), 12, ui.muted, false));
        address = ui.input(UiStrings.t("例如 192.168.1.20:8899"));
        address.setTextColor(ui.ink); address.setHintTextColor(ui.muted);
        address.setHint(UiStrings.t("例如 192.168.1.20:8899")); address.setSingleLine(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setText(preferences.getString("address", activity.getPreferences(MainActivity.MODE_PRIVATE).getString("pc", "")));
        body.addView(address, ui.size(-1, -2));
        LinearLayout connection = ui.row();
        connect = ui.chip(UiStrings.t("连接"), true, this::connect);
        refresh = ui.chip(UiStrings.t("刷新状态"), false, () -> run(remote, null, null, ""));
        connection.addView(connect, ui.weight()); ui.gap(connection, 5); connection.addView(refresh, ui.weight()); body.addView(connection);
        ui.gap(body, 8);
        feedback = ui.label("", 12, ui.muted, false); body.addView(feedback);
        ui.gap(body, 6);
        LinearLayout controls = ui.row();
        resume = ui.chip(UiStrings.t("继续"), false, () -> run(remote, client -> client.pause(false), s -> s.optBoolean("playing") && !s.optBoolean("paused"), UiStrings.t("继续请求已发送")));
        pause = ui.chip(UiStrings.t("暂停"), false, () -> run(remote, client -> client.pause(true), s -> s.optBoolean("paused"), UiStrings.t("暂停请求已发送")));
        stop = ui.chip(UiStrings.t("停止"), false, () -> run(remote, PcRemote::stop, s -> !s.optBoolean("playing") && !s.optBoolean("paused"), UiStrings.t("停止请求已发送")));
        controls.addView(resume, ui.weight()); ui.gap(controls, 4); controls.addView(pause, ui.weight()); ui.gap(controls, 4); controls.addView(stop, ui.weight());
        body.addView(controls);
        ui.gap(body, 6);
        handoffButton = ui.chip(UiStrings.t("接续到电脑当前曲目"), false, this::handoff);
        body.addView(handoffButton);
        ui.gap(body, 5);
        transfer = ui.chip(UiStrings.t("整首传歌到电脑并入队"), false, () -> activity.pickAudio(MainActivity.TRANSFER, false));
        body.addView(transfer);
        ui.gap(body, 5);
        console = ui.chip(UiStrings.t("打开电脑版完整控制台"), false, this::openConsole);
        body.addView(console);
        ui.gap(body, 9);
        body.addView(ui.label(UiStrings.t("电脑队列"), 15, ui.ink, true));
        tracks = new ListView(activity);
        tracks.setNestedScrollingEnabled(true);
        int listHeight = Math.min(216, Math.max(96, activity.getResources().getConfiguration().screenHeightDp * 2 / 5));
        body.addView(tracks, ui.size(-1, listHeight));
        android.widget.ScrollView scroller = new android.widget.ScrollView(activity);
        scroller.setFillViewport(false);
        scroller.addView(body);
        panel = activity.dialog().setTitle(UiStrings.t("遥控电脑版")).setView(scroller)
                .setNegativeButton(UiStrings.t("返回"), null).create();
        panel.setOnDismissListener(dialog -> {
            cancelHandoff();
            panel = null;
            activity.refreshDevice();
        });
        panel.show();
        update();
        if (remote != null && !busy) run(remote, null, null, "");
    }

    private void connect() {
        try { run(new PcRemote(address.getText().toString()), null, null, ""); }
        catch (Exception error) { notice = UiStrings.f("无法使用此地址 · %1$s", MainActivity.message(error)); update(); }
    }

    private String stateName() {
        if (state == null) return UiStrings.t("状态待更新");
        return state.optBoolean("paused") ? UiStrings.t("已暂停") : state.optBoolean("playing") ? UiStrings.t("正在播放") : UiStrings.t("已停止");
    }

    private void cancelHandoff() {
        if (handoff != null) handoff.set(false);
    }

    private void handoff() {
        if (handoff != null) {
            cancelHandoff();
            notice = UiStrings.t("正在取消交接…");
            update();
            return;
        }
        PcRemote target = remote;
        PlaybackService service = activity.outputService();
        if (target == null || busy || service == null) return;
        PlaybackService.State playback = service.state();
        MusicLibrary.Track track = playback.track;
        if (track == null || !playback.playing || playback.preparing || playback.buffering) {
            notice = UiStrings.t("请先在手机上播放要交接的曲目");
            update();
            return;
        }
        PcHandoff.Source source = new PcHandoff.Source(track.sourceName, track.durationMs,
                track.cueStart75, track.cueEnd75);
        long revision = service.handoffRevision();
        AtomicBoolean active = new AtomicBoolean(true);
        handoff = active;
        handoffDiagnostic = "";
        busy = true;
        notice = UiStrings.t("正在核对电脑当前曲目与播放进度…");
        update();
        worker.execute(() -> {
            JSONObject verified = null;
            String failure = "";
            String diagnostic = "";
            try {
                verified = PcHandoff.transfer(target, source, playback.positionMs,
                        () -> active.get() && service.handoffRevision() == revision);
            } catch (Exception error) {
                failure = MainActivity.message(error);
                if (error.getCause() != null) diagnostic = MainActivity.message(error.getCause());
            }
            JSONObject completion = verified;
            String detail = failure;
            String trace = diagnostic;
            activity.runOnUiThread(() -> {
                if (activity.closed() || handoff != active) return;
                boolean proceed = active.get() && activity.outputService() == service;
                handoff = null;
                busy = false;
                handoffDiagnostic = trace;
                if (!proceed || service.handoffRevision() != revision) {
                    notice = UiStrings.t("交接已取消 · 手机播放由你控制");
                } else if (completion != null) {
                    state = completion;
                    PlaybackService.State phone = service.state();
                    double pcSeconds = completion.optDouble("pos", Double.NaN);
                    if (!samePosition(phone, track, pcSeconds)) {
                        notice = UiStrings.f("交接未确认 · 手机与电脑进度已不同步（手机 %1$s，电脑 %2$s）", MainActivity.time(phone.positionMs), MainActivity.time(Math.round(pcSeconds * 1000.0)));
                    } else if (service.pauseForHandoff(revision)) {
                        notice = UiStrings.t("电脑已从交接位置继续播放 · 手机已暂停");
                    } else {
                        notice = UiStrings.t("交接已取消 · 手机播放由你控制");
                    }
                } else {
                    notice = UiStrings.f("交接未确认 · %1$s", detail);
                }
                update();
                activity.refreshDevice();
            });
        });
    }

    private static boolean samePosition(PlaybackService.State phone, MusicLibrary.Track track, double pcSeconds) {
        return phone.track != null && track.id.equals(phone.track.id) && !phone.buffering
                && Math.abs(phone.positionMs / 1000.0 - pcSeconds) <= 1.5;
    }

    private void run(PcRemote target, Command command, Predicate<JSONObject> expected, String success) {
        if (target == null || busy) return;
        busy = true; notice = command == null ? UiStrings.t("正在读取电脑状态…") : UiStrings.t("正在向电脑发送请求…"); update();
        worker.execute(() -> {
            String result = success;
            boolean accepted = false;
            if (command != null) {
                try { command.send(target); accepted = true; }
                catch (Exception error) { result = UiStrings.f("操作失败 · %1$s", MainActivity.message(error)); }
            }
            try {
                JSONObject status = accepted && expected != null ? target.awaitStatus(expected, 2200) : target.status();
                JSONObject playlist = target.queue();
                String completion = accepted && expected != null && !expected.test(status)
                        ? UiStrings.f("%1$s · 电脑尚未确认，请刷新状态。", result) : result;
                activity.runOnUiThread(() -> {
                    if (activity.closed()) return;
                    remote = target; state = status; queue = playlist; busy = false; notice = completion;
                    preferences.edit().putString("address", target.address()).apply(); update(); activity.refreshDevice();
                });
            } catch (Exception error) {
                String completion = UiStrings.f("无法读取电脑状态 · %1$s%2$s", MainActivity.message(error), (result.isEmpty() ? "" : "\n" + result));
                activity.runOnUiThread(() -> {
                    if (activity.closed()) return;
                    remote = null; state = null; queue = null; busy = false; notice = completion;
                    update(); activity.refreshDevice();
                });
            }
        });
    }

    private void update() {
        if (panel == null || !panel.isShowing()) return;
        boolean connected = remote != null;
        boolean enabled = !busy && connected;
        boolean playing = state != null && state.optBoolean("playing");
        boolean paused = state != null && state.optBoolean("paused");
        String name = state == null ? "" : basename(state.optString("current"));
        String history = connected ? UiStrings.f("已连接 %1$s · %2$s", remote.address(), stateName()) : UiStrings.t("尚未连接");
        if ((!name.isEmpty()) && (playing || paused)) history += "\n" + name;
        if (state != null && !state.optString("error").isEmpty()) history += UiStrings.f("\n电脑报告 · %1$s", state.optString("error"));
        if (!notice.isEmpty()) history += "\n" + notice;
        feedback.setText(history);
        connect.setEnabled(!busy); refresh.setEnabled(enabled); resume.setEnabled(enabled && paused);
        pause.setEnabled(enabled && playing && !paused); stop.setEnabled(enabled && (playing || paused));
        handoffButton.setText(handoff == null ? UiStrings.t("接续到电脑当前曲目") : UiStrings.t("取消交接"));
        handoffButton.setEnabled(enabled || handoff != null && handoff.get());
        transfer.setEnabled(enabled); console.setEnabled(enabled);
        JSONArray items = queue == null ? null : queue.optJSONArray("items");
        ArrayList<String> names = new ArrayList<>();
        if (items != null) for (int i = 0; i < items.length(); i++) {
            String row = (queue.optInt("index", -1) == i ? "● " : "") + basename(items.optString(i));
            JSONArray cues = queue.optJSONArray("cues");
            JSONArray cue = cues == null ? null : cues.optJSONArray(i);
            if (cue != null && cue.optDouble(0, -1) >= 0) {
                row += cue.optDouble(1) < 0 ? String.format(Locale.ROOT, UiStrings.t(" · %.1f 秒至结尾"), cue.optDouble(0))
                        : String.format(Locale.ROOT, UiStrings.t(" · %.1f–%.1f 秒"), cue.optDouble(0), cue.optDouble(1));
            }
            names.add(row);
        }
        if (names.isEmpty()) names.add(connected ? UiStrings.t("电脑版队列为空") : UiStrings.t("连接后读取队列"));
        PlayerUi ui = activity.ui();
        tracks.setDivider(new android.graphics.drawable.ColorDrawable(ui.line)); tracks.setDividerHeight(1);
        tracks.setAdapter(new BaseAdapter() {
            public int getCount() { return names.size(); }
            public Object getItem(int index) { return names.get(index); }
            public long getItemId(int index) { return index; }
            public View getView(int index, View old, android.view.ViewGroup parent) {
                TextView row = ui.oneLine(names.get(index), 14, ui.copy, false);
                row.setMinHeight(ui.dp(43)); row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setPadding(ui.dp(6), 0, ui.dp(5), 0); return row;
            }
        });
        tracks.setOnItemClickListener((parent, view, index, id) -> {
            if (!enabled || items == null || index >= items.length()) return;
            JSONObject snapshot = queue;
            run(remote, client -> client.play(snapshot, index), PcRemote.matchingTrack(snapshot, index), UiStrings.t("播放请求已发送"));
        });
    }

    void transfer(Uri uri) {
        PcRemote target = remote;
        if (target == null) { activity.toast(UiStrings.t("请重新连接电脑后传歌。")); return; }
        activity.confirm(UiStrings.t("整首传歌到电脑"), UiStrings.f("把所选音频完整发送到 %1$s，再加入电脑播放队列。", target.address()), () ->
                run(target, client -> {
                    String name;
                    try (Cursor metadata = activity.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                        if (metadata == null || !metadata.moveToFirst()) throw new IOException(UiStrings.t("无法读取所选文件名"));
                        name = basename(metadata.getString(0));
                    }
                    if (name.lastIndexOf('.') <= 0) throw new IOException(UiStrings.t("音频文件需要有扩展名"));
                    File staged = activity.localAudio().stage(uri, PcRemote.MAX_UPLOAD);
                    try {
                        String path = client.upload(staged, name);
                        try { client.add(path); }
                        catch (Exception error) { throw new IOException(UiStrings.f("文件已传到电脑，加入队列失败 · %1$s", MainActivity.message(error)), error); }
                    } finally { staged.delete(); }
                }, null, UiStrings.t("整首文件已上传并加入电脑队列")));
    }

    private void openConsole() {
        if (remote == null) return;
        try { activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(remote.address() + "/"))); }
        catch (android.content.ActivityNotFoundException error) { activity.toast(UiStrings.t("设备上没有可打开电脑版控制台的浏览器。")); }
    }

    private static String basename(String value) {
        return value == null ? "" : value.substring(Math.max(value.lastIndexOf('\\'), value.lastIndexOf('/')) + 1);
    }
}
