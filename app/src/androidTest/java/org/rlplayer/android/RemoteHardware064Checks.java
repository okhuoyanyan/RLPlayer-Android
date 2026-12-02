package org.rlplayer.android;

import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.widget.GridView;
import android.widget.ListView;

import org.json.JSONObject;

import static org.rlplayer.android.PhysicalRemote064Checks.await;
import static org.rlplayer.android.PhysicalRemote064Checks.longPressCenter;
import static org.rlplayer.android.PhysicalRemote064Checks.move;
import static org.rlplayer.android.PhysicalRemote064Checks.onMain;
import static org.rlplayer.android.PhysicalRemote064Checks.press;
import static org.rlplayer.android.PhysicalRemote064Checks.require;
import static org.rlplayer.android.PhysicalRemote064Checks.stage;
import static org.rlplayer.android.PhysicalRemote064Checks.tagged;

final class RemoteHardware064Checks {
    private static final String GRID = "remote-library-grid-landscape";
    private static final String ENTRY = "remote-now-entry";
    private static final String SEEK = "now-seek";
    private static final String LYRICS = "now-action-lyrics";
    private static final String LINES = "now-lyric-lines";

    static String run(Instrumentation test, MainActivity activity, String address, JSONObject access, String title,
                      boolean capture) throws Exception {
        require(onMain(test, activity::wide), "需要横屏实际电脑曲库窗口");
        stage(test, "remote-library");
        if (onMain(test, activity::getCurrentFocus) == null) press(test, KeyEvent.KEYCODE_DPAD_DOWN);
        move(test, activity::getCurrentFocus, tagged("navigation-" + MainActivity.LIBRARY));
        press(test, KeyEvent.KEYCODE_DPAD_CENTER);
        await(() -> onMain(test, () -> grid(activity) != null && grid(activity).getCount() > 0), "电脑曲库实体网格已经显示");
        move(test, activity::getCurrentFocus, tagged(GRID));
        int target = onMain(test, () -> trackIndex(grid(activity), title));
        require(target >= 0, "当前电脑曲库页没有指定的真曲夹具");
        aimGrid(test, activity, target, title);
        RemotePlaybackViews.BrowseTile intended = onMain(test, () -> selectedTrack(grid(activity)));
        require(intended != null && !intended.focusKey().isEmpty(), "网格选中项提供真实电脑曲目 ID");
        String expectedId = intended.focusKey();

        stage(test, "remote-long-confirm");
        longPressCenter(test);
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("在电脑播放"))
                && ExperienceUiChecks.has(test, UiStrings.t("电脑曲目资料")), "长按确认打开电脑曲目选项");
        press(test, KeyEvent.KEYCODE_BACK);
        await(() -> onMain(test, () -> selectedGrid(activity, expectedId))
                        && !ExperienceUiChecks.has(test, UiStrings.t("电脑曲目资料")),
                "返回电脑曲库后等待前台获得输入焦点，并确认同一个曲目 ID");
        JSONObject previous = RemoteLyricsFollowChecks.status(address, access);
        stage(test, "remote-confirm-ready " + onMain(test, () -> describeGrid(activity))
                + " previousPc=" + previous.optString("title") + " playing=" + previous.optBoolean("playing"));
        press(test, KeyEvent.KEYCODE_DPAD_CENTER);
        stage(test, "remote-confirm-sent " + onMain(test, () -> describeGrid(activity)));
        JSONObject playing = awaitPc(address, access, state -> state.optBoolean("playing")
                && title.equals(state.optString("title")) && expectedId.equals(state.optString("id"))
                && RemoteSignalFacts.position(state) != null, "确认点播匹配的电脑曲目 id=" + expectedId);
        String id = playing.getString("id");
        move(test, activity::getCurrentFocus, tagged(ENTRY));
        press(test, KeyEvent.KEYCODE_DPAD_CENTER);
        await(() -> onMain(test, () -> find(activity, SEEK) != null && find(activity, SEEK).isEnabled()),
                "电脑正在播放进度条可用");

        stage(test, "remote-seek-keys");
        move(test, activity::getCurrentFocus, tagged(SEEK));
        JSONObject beforeBar = RemoteLyricsFollowChecks.status(address, access);
        double before = beforeBar.getDouble("pos");
        boolean forward = before < beforeBar.getDouble("dur") - 10;
        boolean rtl = onMain(test, () -> activity.getCurrentFocus().getLayoutDirection()) == View.LAYOUT_DIRECTION_RTL;
        int arrow = forward != rtl ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;
        long barAt = SystemClock.elapsedRealtime();
        press(test, arrow);
        press(test, arrow);
        JSONObject bar = awaitPc(address, access, state -> id.equals(state.optString("id")) && state.optBoolean("playing")
                && (forward ? state.optDouble("pos", -1) >= before + (SystemClock.elapsedRealtime() - barAt) / 1000.0 + .55
                        : state.optDouble("pos", 1000) <= before + (SystemClock.elapsedRealtime() - barAt) / 1000.0 - .55),
                "电脑回读进度键的实际定位");
        require(onMain(test, () -> tagged(SEEK).test(activity.getCurrentFocus())), "电脑状态刷新保留进度条焦点");

        stage(test, "remote-lyric-keys");
        move(test, activity::getCurrentFocus, tagged(LYRICS));
        press(test, KeyEvent.KEYCODE_DPAD_CENTER);
        await(() -> onMain(test, () -> lines(activity) != null && lines(activity).isShown() && lines(activity).getCount() >= 20),
                "真实电脑时间轴歌词已内嵌显示");
        move(test, activity::getCurrentFocus, tagged(LINES));
        JSONObject lyricData = RemoteModeUiChecks.request(address, access, "GET",
                "/lyrics?id=" + RemoteModeTransport.encode(id), null);
        double offset = lyricData.optDouble("timeOffset", 0);
        double current = RemoteLyricsFollowChecks.status(address, access).getDouble("pos");
        int count = onMain(test, () -> lines(activity).getCount());
        int lineTarget = current < 28 ? count * 2 / 3 : count / 3;
        aimLines(test, activity, lineTarget);
        LocalLyrics.Line selected = onMain(test, () -> (LocalLyrics.Line) lines(activity).getSelectedItem());
        double targetSecond = selected.timeMs / 1000.0 - offset;
        require(Math.abs(targetSecond - current) > 5, "所选歌词行与真实播放游标有明显差距");
        long lyricKeyAt = SystemClock.elapsedRealtime();
        press(test, KeyEvent.KEYCODE_DPAD_CENTER);
        JSONObject lineStatus = awaitPc(address, access, state -> id.equals(state.optString("id"))
                && state.optBoolean("playing") && state.optDouble("pos", -1) >= targetSecond - .6
                && state.optDouble("pos", 1000) <= targetSecond + (SystemClock.elapsedRealtime() - lyricKeyAt) / 1000.0 + .7,
                "电脑回读歌词行对应的实际定位");
        if (capture) RemoteModeUiChecks.screenshot(test, activity, "remote-064-physical-lyrics");
        android.widget.ListAdapter closedRows = onMain(test, () -> lines(activity).getAdapter());
        int closedIndex = onMain(test, () -> lines(activity).getSelectedItemPosition());
        Object closedLine = onMain(test, () -> closedRows.getItem(closedIndex));
        require(closedLine instanceof LocalLyrics.Line, "关闭前实体焦点落在有效歌词行");
        press(test, KeyEvent.KEYCODE_BACK);
        await(() -> onMain(test, () -> find(activity, "now-inline-lyrics") == null
                && tagged(LYRICS).test(activity.getCurrentFocus())), "退出内嵌电脑歌词后还焦歌词键");
        require(onMain(test, () -> closedIndex < closedRows.getCount() && closedRows.getItem(closedIndex) == closedLine
                && closedRows.getItem(closedRows.getCount()) == null), "离开后的旧歌词列表仍提供一致的行快照");
        press(test, KeyEvent.KEYCODE_BACK);
        await(() -> onMain(test, () -> tagged(ENTRY).test(activity.getCurrentFocus())), "退出电脑正在播放后还焦曲库播放条");
        return String.format(java.util.Locale.ROOT,
                "REMOTE_HARDWARE_064_PASS track=%s grid=%d seek=%.2f→%.2fs lyricLine=%d lyricSeek=%.2fs",
                title, target + 1, before, bar.getDouble("pos"), lineTarget + 1, lineStatus.getDouble("pos"));
    }

    private static JSONObject awaitPc(String address, JSONObject access,
                                      java.util.function.Predicate<JSONObject> acceptable, String label) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 8000;
        JSONObject last;
        do {
            last = RemoteLyricsFollowChecks.status(address, access);
            if (acceptable.test(last)) return last;
            SystemClock.sleep(90);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(label + " title=" + last.optString("title") + " position=" + last.optDouble("pos")
                + " duration=" + last.optDouble("dur") + " playing=" + last.optBoolean("playing"));
    }

    private static void aimGrid(Instrumentation test, MainActivity activity, int target, String title) throws Exception {
        for (int tries = 0; tries < 24; tries++) {
            int at = onMain(test, () -> grid(activity).getSelectedItemPosition());
            if (at == target) {
                require(onMain(test, () -> {
                    RemotePlaybackViews.BrowseTile selected = selectedTrack(grid(activity));
                    return selected != null && title.equals(selected.title());
                }), "网格确实聚焦目标录音");
                return;
            }
            int columns = onMain(test, () -> grid(activity).getNumColumns());
            int key;
            if (at < 0 || at / columns != target / columns) key = at < target ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP;
            else {
                boolean rtl = onMain(test, () -> grid(activity).getLayoutDirection()) == View.LAYOUT_DIRECTION_RTL;
                key = (at < target) != rtl ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;
            }
            press(test, key);
        }
        throw new AssertionError("方向键未移动到目标电脑曲目");
    }

    private static void aimLines(Instrumentation test, MainActivity activity, int target) throws Exception {
        for (int steps = 0; steps < 32; steps++) {
            int at = onMain(test, () -> lines(activity).getSelectedItemPosition());
            require(onMain(test, () -> tagged(LINES).test(activity.getCurrentFocus())), "逐行选择时歌词列表应保留焦点");
            if (at == target) return;
            press(test, at < target ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP);
        }
        throw new AssertionError("方向键未选到指定时轴行");
    }

    private static boolean selectedGrid(MainActivity activity, String id) {
        GridView grid = grid(activity);
        if (grid == null || !grid.hasFocus() || !grid.hasWindowFocus() || !activity.hasWindowFocus()) return false;
        RemotePlaybackViews.BrowseTile selected = selectedTrack(grid);
        return selected != null && id.equals(selected.focusKey());
    }

    private static String describeGrid(MainActivity activity) {
        GridView grid = grid(activity);
        View focus = activity.getCurrentFocus();
        RemotePlaybackViews.BrowseTile selected = selectedTrack(grid);
        return "windowFocused=" + activity.hasWindowFocus() + " focus=" + (focus == null ? "none" : focus.getTag())
                + " gridFocused=" + (grid != null && grid.hasFocus())
                + " position=" + (grid == null ? -1 : grid.getSelectedItemPosition())
                + " item=" + (selected == null ? "none" : selected.title() + " id=" + selected.focusKey());
    }

    private static int trackIndex(GridView grid, String title) {
        for (int index = 0; index < grid.getCount(); index++) {
            if (grid.getItemAtPosition(index) instanceof RemotePlaybackViews.BrowseTile item
                    && title.equals(item.title()) && !item.focusKey().isEmpty()) return index;
        }
        return -1;
    }

    private static RemotePlaybackViews.BrowseTile selectedTrack(GridView grid) {
        if (grid == null || grid.getSelectedItemPosition() == GridView.INVALID_POSITION) return null;
        return grid.getSelectedItem() instanceof RemotePlaybackViews.BrowseTile tile ? tile : null;
    }

    private static View find(MainActivity activity, String tag) { return activity.getWindow().getDecorView().findViewWithTag(tag); }
    private static GridView grid(MainActivity activity) { return (GridView) find(activity, GRID); }
    private static ListView lines(MainActivity activity) { return (ListView) find(activity, LINES); }
}
