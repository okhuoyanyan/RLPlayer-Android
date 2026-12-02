package org.rlplayer.android;

import android.app.Instrumentation;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class RemoteHome061Checks {
    static void useHistory(MainActivity activity, RemoteListeningHistory history) throws ReflectiveOperationException {
        Field views = MainActivity.class.getDeclaredField("remoteViews");
        Field source = RemotePlaybackViews.class.getDeclaredField("listeningHistory");
        views.setAccessible(true);
        source.setAccessible(true);
        source.set(views.get(activity), history);
    }

    static String run(Instrumentation test, MainActivity activity, RemoteListeningHistory history,
                      String address, JSONObject fixture, String song) throws Exception {
        List<String> localHistory = activity.library().recent().stream().map(track -> track.id).collect(java.util.stream.Collectors.toList());
        int localLists = activity.library().playlists().size();
        RemoteModeController controller = controller(activity);
        String computer = RemoteListeningHistory.computer(controller.snapshot());
        require(!computer.isEmpty(), "已连接隔离电脑");
        JSONObject off = status(address, fixture);
        require(!off.optBoolean("playing") && !off.optBoolean("paused") && history.tracks(computer, 128).isEmpty(),
                "真实隔离电脑从停止状态开始，未虚造历史");
        String name = "00 Android QA " + UUID.randomUUID().toString().substring(0, 8);
        try {
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("新建电脑歌单")), "电脑歌单创建入口已加载");
            StudioListenChecks.press(test, activity, UiStrings.t("新建电脑歌单"));
            RemoteModeUiChecks.field(test, UiStrings.t("电脑歌单名称"), name);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("保存电脑歌单"));
            JSONObject list;
            JSONObject created = null;
            for (int attempt = 0; attempt < 35; attempt++) {
                list = request(address, fixture, "GET", "/playlists?offset=0&limit=30", null);
                created = find(list, name);
                if (created != null) break;
                SystemClock.sleep(150);
            }
            require(created != null && created.optInt("count", -1) == 0, "从远控首页建空歌单后隔离电脑回读真实零首");
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("电脑歌单")) && ExperienceUiChecks.has(test, name),
                    "保存后真实电脑歌单页回读新建内容");
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("关闭"));
            await(() -> !ExperienceUiChecks.has(test, UiStrings.t("电脑歌单")) && ExperienceUiChecks.has(test, name),
                    "关闭电脑歌单页后首页刷新预览");

            RemoteModeUiChecks.navigate(test, activity, MainActivity.LIBRARY);
            await(() -> ExperienceUiChecks.has(test, song), "电脑曲库显示真实测试曲");
            StudioListenChecks.press(test, activity, song);
            JSONObject played = waitStatus(address, fixture, song, true, false);
            String track = played.optString("id");
            RemoteModeUiChecks.navigate(test, activity, MainActivity.LISTEN);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("本机遥控记录"))
                    && history.tracks(computer, 128).size() == 1, "播放推进后远控首页记录同一首真实电脑曲目");
            require(track.equals(history.tracks(computer, 1).get(0).id()), "记录与电脑实际播放 ID 一致");
            require(history.tracks("qa-other-computer", 128).isEmpty(), "另一电脑标识不会继承当前历史");
            JSONObject paused = new JSONObject(played.toString()).put("paused", true).put("id", "qa-paused");
            require(!history.observe("qa-other-computer", paused) && history.tracks("qa-other-computer", 128).isEmpty(),
                    "另一电脑的暂停占位也不会入历史");

            request(address, fixture, "POST", "/command", new JSONObject().put("action", "pause"));
            waitStatus(address, fixture, song, true, true);
            require(history.tracks(computer, 128).size() == 1, "实际电脑暂停不会多记一次");
            request(address, fixture, "POST", "/command", new JSONObject().put("action", "stop"));
            waitStatus(address, fixture, "", false, false);
            StudioListenChecks.press(test, activity, song);
            require(track.equals(waitStatus(address, fixture, song, true, false).optString("id")), "点远程历史仍在电脑点播同一首");
            require(!StudioListenChecks.read(test, activity.outputService()).playing, "远控历史未启动本机播放");

            StudioListenChecks.press(test, activity, UiStrings.t("设置"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("聆听模式"));
            ExperienceUiChecks.selectSheetOption(test, ListeningMode.BALANCED.label());
            await(() -> ListeningMode.current(test.getTargetContext()) == ListeningMode.BALANCED
                    && !ExperienceUiChecks.has(test, UiStrings.t("本机遥控记录")), "退出遥控后显示独立本机聆听页");
            require(localLists == activity.library().playlists().size()
                            && localHistory.equals(activity.library().recent().stream().map(item -> item.id).collect(java.util.stream.Collectors.toList())),
                    "本机歌单和历史完全没有被远控验收改动");
            return "REMOTE_HOME_061_PASS pcPlaylistCreated=1 pcPlaylistSongs=0 pcHistory=1 pcReplayed=1 localHistoryChanged=0";
        } finally {
            JSONObject current = request(address, fixture, "GET", "/playlists?offset=0&limit=30", null);
            JSONObject created = find(current, name);
            if (created != null) {
                request(address, fixture, "POST", "/playlists", new JSONObject().put("action", "delete")
                        .put("id", created.getString("id")).put("ifRevision", current.getString("revision")));
                require(find(request(address, fixture, "GET", "/playlists?offset=0&limit=30", null), name) == null,
                        "清理隔离电脑测试歌单");
            }
        }
    }

    private static RemoteModeController controller(MainActivity activity) throws Exception {
        Field field = MainActivity.class.getDeclaredField("remoteController");
        field.setAccessible(true);
        return (RemoteModeController) field.get(activity);
    }

    private static JSONObject waitStatus(String address, JSONObject access, String title, boolean playing, boolean paused)
            throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 9000;
        do {
            JSONObject state = status(address, access);
            if (state.optBoolean("playing") == playing && state.optBoolean("paused") == paused
                    && (title.isEmpty() || title.equals(state.optString("title")))
                    && (!playing || paused || state.optDouble("pos", 0) > 0)) return state;
            SystemClock.sleep(120);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("隔离电脑未达到期望的实际播放状态");
    }

    private static JSONObject status(String address, JSONObject fixture) throws Exception {
        return RemoteLyricsFollowChecks.status(address, fixture);
    }

    private static JSONObject find(JSONObject reply, String name) {
        JSONArray rows = reply.optJSONArray("playlists");
        for (int index = 0; rows != null && index < rows.length(); index++) {
            JSONObject playlist = rows.optJSONObject(index);
            if (playlist != null && name.equals(playlist.optString("name"))) return playlist;
        }
        return null;
    }

    private static JSONObject request(String address, JSONObject fixture, String method, String path, JSONObject fields) throws Exception {
        return RemoteModeUiChecks.request(address, fixture, method, path, fields);
    }

    private static void await(BooleanSupplier check, String detail) {
        long deadline = SystemClock.elapsedRealtime() + 9000;
        do {
            if (check.getAsBoolean()) return;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(detail);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
