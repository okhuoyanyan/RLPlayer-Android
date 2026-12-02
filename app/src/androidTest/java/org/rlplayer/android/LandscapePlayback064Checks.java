package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.ListView;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class LandscapePlayback064Checks {
    private static final int RATE = 44100, DURATION = 20000;

    static String run(Instrumentation test, String option) throws Exception {
        if ("follow".equals(option)) return captureFollowing(test);
        if (!"current".equals(option)) return run(test);
        Context context = test.getTargetContext();
        require(ListeningMode.current(context) != ListeningMode.REMOTE, "先返回本机聆听");
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        int orientation = activity.getRequestedOrientation();
        try {
            waitFor(() -> main(test, () -> activity.playback() != null), "本机服务就绪");
            PlaybackService.State before = main(test, activity::playback);
            require(before.track != null && !before.playing && !before.preparing, "请选择并暂停一首真实本机歌曲");
            SignalChainChecks.orient(test, activity, true);
            StudioListenChecks.press(test, activity, UiStrings.t("展开正在播放"));
            waitFor(() -> main(test, () -> visible(activity.getWindow().getDecorView().findViewWithTag("now-action-lyrics"))
                    && bars(activity, false) && nearWindowTop(activity)), "横屏播放器已稳定且靠近窗口顶部");
            Uri cover = MetadataRepository.get(context).cover(before.track);
            if (cover != null) waitFor(() -> main(test, () -> {
                android.widget.ImageView image = activity.getWindow().getDecorView().findViewById(NowPlayingViewport.COVER_VIEW_ID);
                return image != null && cover.equals(image.getTag());
            }), "现有个人封面已选定");
            SystemClock.sleep(550);
            String now = capture(test, context, "playback");
            openInlineLyrics(test, activity);
            waitFor(() -> !ExperienceUiChecks.has(test, UiStrings.t("正在读取歌词…"))
                    && !ExperienceUiChecks.has(test, UiStrings.t("正在查找歌词…")), "歌词读完后再截图");
            String lyrics = capture(test, context, "lyrics");
            PlaybackService.State after = main(test, activity::playback);
            require(after.track != null && before.track.id.equals(after.track.id) && !after.playing
                    && before.positionMs == after.positionMs, "截图不改变用户歌曲或暂停位置");
            return "LANDSCAPE_PLAYBACK_064_CURRENT\nNOW_PNG=" + now + "\nLYRICS_PNG=" + lyrics;
        } finally {
            main(test, () -> {
                activity.setRequestedOrientation(orientation);
                activity.finish();
                return null;
            });
            test.waitForIdleSync();
        }
    }

    private static String captureFollowing(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        require(ListeningMode.current(context) != ListeningMode.REMOTE, "先返回本机聆听");
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        int orientation = activity.getRequestedOrientation();
        PlaybackTestIsolation isolation = null;
        PlaybackService player = null;
        boolean isolated = false;
        try {
            waitFor(() -> main(test, () -> activity.playback() != null), "本机服务就绪");
            PlaybackService.State original = main(test, activity::playback);
            require(original.track != null && !original.playing && !original.preparing && !original.buffering,
                    "请选择并暂停《不由己》");
            PlaybackService output = activity.outputService();
            player = output;
            MusicLibrary.Track track = original.track;
            SignalChainChecks.orient(test, activity, true);
            StudioListenChecks.press(test, activity, UiStrings.t("展开正在播放"));
            openInlineLyrics(test, activity);
            java.lang.reflect.Field lyricsField = MainActivity.class.getDeclaredField("lyrics");
            lyricsField.setAccessible(true);
            LyricsScreen screen = (LyricsScreen) lyricsField.get(activity);
            java.lang.reflect.Field document = LyricsScreen.class.getDeclaredField("document");
            java.lang.reflect.Field active = LyricsScreen.class.getDeclaredField("active");
            document.setAccessible(true);
            active.setAccessible(true);
            waitFor(() -> main(test, () -> {
                LocalLyrics lines = (LocalLyrics) document.get(screen);
                return lines != null && lines.timed && lines.lines.size() > 2;
            }), "当前个人歌曲已有真实时间标签");
            LocalLyrics timed = main(test, () -> (LocalLyrics) document.get(screen));
            int target = lyricTransitionNearMiddle(timed, track.durationMs);
            require(target > 0, "在 58–80 秒演唱段找到相邻歌词时间标签");
            LocalLyrics.Line previous = timed.lines.get(target - 1), next = timed.lines.get(target);
            isolation = new PlaybackTestIsolation(context);
            isolation.begin(test, player);
            isolated = true;
            org.json.JSONObject quiet = new org.json.JSONObject().put("volumeDb", -60).put("headroomDb", 24);
            main(test, () -> { output.setQueue(Collections.singletonList(track), 0, "", 1, quiet); return null; });
            waitFor(() -> main(test, () -> output.state().playing && output.state().presentedFrames > 0),
                    "真实曲目已在诊断队列以低电平输出");
            long start = Math.max(previous.timeMs + 60, next.timeMs - 1350);
            main(test, () -> { output.seekTo(start); return null; });
            waitFor(() -> main(test, () -> active.getInt(screen) == target - 1), "跳到演唱段前一句");
            waitFor(() -> main(test, () -> {
                PlaybackService.State state = output.state();
                return state.playing && state.positionMs >= next.timeMs && active.getInt(screen) == target;
            }) && ExperienceUiChecks.has(test, UiStrings.f("当前歌词 · %1$s", next.text)), "真实播放自然跨到下一句");
            String image = capture(test, context, "follow");
            long at = main(test, () -> output.state().positionMs);
            return "LANDSCAPE_PLAYBACK_064_FOLLOW\nFOLLOW_PNG=" + image + "\nTRACK=" + track.title
                    + "\nPREVIOUS_MS=" + previous.timeMs + "\nNEXT_MS=" + next.timeMs + "\nREADHEAD_MS=" + at;
        } finally {
            try {
                if (isolated) isolation.restoreBeforeUnbind(test, player);
            } finally {
                main(test, () -> { activity.setRequestedOrientation(orientation); activity.finish(); return null; });
                test.waitForIdleSync();
                if (isolated) isolation.saveAndVerify();
            }
        }
    }

    private static int lyricTransitionNearMiddle(LocalLyrics timed, long duration) {
        int chosen = -1;
        long distance = Long.MAX_VALUE;
        for (int i = 1; i + 1 < timed.lines.size(); i++) {
            long at = timed.lines.get(i).timeMs;
            if (at < 58000 || at > 80000 || at + 1000 >= duration) continue;
            if (at - timed.lines.get(i - 1).timeMs < 1400 || timed.lines.get(i + 1).timeMs - at < 1200) continue;
            long offset = Math.abs(at - 66000);
            if (offset < distance) { distance = offset; chosen = i; }
        }
        return chosen;
    }

    private static String capture(Instrumentation test, Context context, String name) throws Exception {
        test.waitForIdleSync();
        android.graphics.Bitmap frame = test.getUiAutomation().takeScreenshot();
        require(frame != null, "获取窗口截图 " + name);
        File screenshot = File.createTempFile("landscape-064-" + name + "-", ".png", context.getCacheDir());
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(screenshot)) {
            require(frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out), "写入截图 " + name);
        } finally { frame.recycle(); }
        return screenshot.getAbsolutePath();
    }

    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        require(NowPlayingViewport.wideCoverSize(820, 989, 14) == 792
                && NowPlayingViewport.wideCoverSize(440, 521, 8) == 424
                && NowPlayingViewport.wideCoverSize(600, 245, 8) == 229,
                "1080p @1×、车机和矮掌机的封面随有效栏宽/高改变");
        require(ListeningMode.current(context) != ListeningMode.REMOTE, "先返回本机聆听");
        File source = File.createTempFile("landscape-playback-", ".wav", context.getCacheDir());
        MusicLibrary.Track timed = track(source, "正在播放横屏 · 时间歌词");
        MusicLibrary.Track plain = track(source, "正在播放横屏 · 纯文本");
        File timedLyrics = MetadataLocalLyrics.boundFile(context, timed).getBaseFile();
        File plainLyrics = MetadataLocalLyrics.boundFile(context, plain).getBaseFile();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service());
                connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { service.set(null); }
        };
        boolean bound = false, diagnostic = false;
        MainActivity launched = null;
        int orientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        try {
            Files.write(source.toPath(), wave());
            Files.createDirectories(timedLyrics.getParentFile().toPath());
            Files.write(timedLyrics.toPath(), ("[00:00.00]开篇\n[00:04.00]四秒句\n[00:09.00]九秒句\n"
                    + "[00:15.00]末段").getBytes(StandardCharsets.UTF_8));
            Files.write(plainLyrics.toPath(), "无时间标签的测试文字\n另一行纯文本".getBytes(StandardCharsets.UTF_8));
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(8, TimeUnit.SECONDS), "真实本机服务已绑定");
            PlaybackService player = service.get();
            isolation.begin(test, player);
            diagnostic = true;
            stage(test, player, timed);
            launched = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity activity = launched;
            orientation = activity.getRequestedOrientation();
            SignalChainChecks.orient(test, activity, true);
            StudioListenChecks.press(test, activity, UiStrings.t("展开正在播放"));
            waitFor(() -> main(test, () -> {
                View root = activity.getWindow().getDecorView();
                return root.findViewWithTag("shell-header") == null && root.findViewWithTag("navigation-" + MainActivity.LISTEN) == null
                        && visible(root.findViewWithTag("now-back")) && visible(root.findViewWithTag("now-more"))
                        && visible(root.findViewWithTag("now-transport")) && bars(activity, false)
                        && fillsPlaybackWidth(activity, root) && nearWindowTop(activity);
            }), "横屏进入沉浸式播放器，保留返回、更多和播控");
            openInlineLyrics(test, activity);
            waitFor(() -> main(test, () -> {
                View root = activity.getWindow().getDecorView();
                ListView list = root.findViewWithTag("now-lyric-lines");
                return activity.showingNowLyrics() && visible(list) && list.getChildCount() >= 2
                        && root.findViewWithTag("now-transport") == null && visible(root.findViewWithTag("now-change-lyrics"))
                        && visible(root.findViewById(NowPlayingViewport.COVER_VIEW_ID));
            }), "原位歌词出现多行，时间轴与传输被替换，封面与更换入口保留");
            waitFor(() -> main(test, () -> {
                ListView list = activity.getWindow().getDecorView().findViewWithTag("now-lyric-lines");
                int rowIndex = 1 - list.getFirstVisiblePosition();
                View row = rowIndex < 0 ? null : list.getChildAt(rowIndex);
                return row != null && list.performItemClick(row, 1, list.getItemIdAtPosition(1));
            }), "点选真实带时间标签的歌词行");
            waitFor(() -> main(test, () -> Math.abs(player.state().positionMs - 4000) < 100)
                    && ExperienceUiChecks.has(test, UiStrings.f("当前歌词 · %1$s", "四秒句")), "跳到四秒并高亮当前行");
            int escape = main(test, () -> {
                View root = activity.getWindow().getDecorView();
                ListView list = root.findViewWithTag("now-lyric-lines");
                if (!list.requestFocusFromTouch()) return -1;
                return list.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
            });
            require(escape >= 0, "方向键可以聚焦歌词列表");
            test.sendKeyDownUpSync(escape);
            waitFor(() -> main(test, () -> activity.getCurrentFocus() != null
                    && activity.getCurrentFocus().getId() == NowPlayingViewport.LYRIC_ACTION_ID), "方向键可横向退出逐行列表");
            SignalChainChecks.orient(test, activity, false);
            waitFor(() -> ExperienceUiChecks.has(test, UiStrings.t("收起歌词"))
                    && ExperienceUiChecks.has(test, UiStrings.t("歌词播放进度")), "旋转到竖屏保留原来的独立歌词页");
            SignalChainChecks.orient(test, activity, true);
            waitFor(() -> main(test, () -> activity.showingNowLyrics()
                    && visible(activity.getWindow().getDecorView().findViewWithTag("now-inline-lyrics"))), "再次横屏回到原位歌词");
            stage(test, player, plain);
            waitFor(() -> ExperienceUiChecks.has(test, "另一行纯文本")
                    && ExperienceUiChecks.has(test, UiStrings.t("歌词没有时间标签，无法同步")), "换曲后读取纯文本并退出逐行同步");
            click(test, activity, "now-back");
            waitFor(() -> main(test, () -> activity.onNowPage() && !activity.showingNowLyrics()
                    && visible(activity.getWindow().getDecorView().findViewWithTag("now-transport"))), "屏幕返回只收起原位歌词");
            openInlineLyrics(test, activity);
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            waitFor(() -> main(test, () -> activity.onNowPage() && !activity.showingNowLyrics()
                    && visible(activity.getWindow().getDecorView().findViewWithTag("now-transport"))), "系统返回只收起原位歌词");
            click(test, activity, "now-back");
            waitFor(() -> main(test, () -> !activity.onNowPage() && bars(activity, true)), "退出播放页恢复系统栏");
            require(main(test, () -> !player.state().playing && plain.id.equals(player.state().track.id)),
                    "旋转及切换显示没有启动播放");
            return "LANDSCAPE_PLAYBACK_064_PASS immersion, inline timed seek, plain lyrics, rotation, back and restored bars";
        } finally {
            try {
                if (diagnostic) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                try {
                    if (launched != null) {
                        MainActivity activity = launched;
                        int initial = orientation;
                        main(test, () -> { activity.setRequestedOrientation(initial); activity.finish(); return null; });
                    }
                    if (bound) context.unbindService(connection);
                    test.waitForIdleSync();
                    if (diagnostic) isolation.saveAndVerify();
                } finally {
                    Files.deleteIfExists(plainLyrics.toPath());
                    Files.deleteIfExists(timedLyrics.toPath());
                    Files.deleteIfExists(source.toPath());
                }
            }
        }
    }

    private static boolean bars(MainActivity activity, boolean visible) {
        if (android.os.Build.VERSION.SDK_INT < 30) return true;
        WindowInsets insets = activity.getWindow().getDecorView().getRootWindowInsets();
        return insets != null && insets.isVisible(WindowInsets.Type.statusBars()) == visible;
    }

    private static boolean visible(View view) {
        return view != null && view.getGlobalVisibleRect(new android.graphics.Rect());
    }

    private static boolean nearWindowTop(MainActivity activity) {
        if (android.os.Build.VERSION.SDK_INT < 30) return true;
        android.view.View decor = activity.getWindow().getDecorView();
        View corner = decor.findViewWithTag("now-back");
        WindowInsets insets = decor.getRootWindowInsets();
        if (corner == null || insets == null) return false;
        android.graphics.Insets cutout = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
        int[] onscreen = new int[2];
        corner.getLocationOnScreen(onscreen);
        int top = activity.getWindowManager().getCurrentWindowMetrics().getBounds().top;
        return onscreen[1] >= top + cutout.top && onscreen[1] <= top + cutout.top + activity.ui().dp(12);
    }

    private static boolean fillsPlaybackWidth(MainActivity activity, View root) {
        if (!NowPlayingViewport.usePlayerColumns(activity.wide(), activity.contentWidthDp())) return true;
        View columns = root.findViewWithTag("now-wide-columns");
        View cover = root.findViewById(NowPlayingViewport.COVER_VIEW_ID);
        View art = root.findViewWithTag("now-artwork-space");
        View back = root.findViewWithTag("now-back");
        View more = root.findViewWithTag("now-more");
        if (columns == null || cover == null || art == null || back == null || more == null
                || !(columns.getParent() instanceof View parent) || columns.getWidth() != parent.getWidth()) return false;
        int edge = activity.ui().dp(activity.largeScreen() ? 14 : 8);
        int size = NowPlayingViewport.wideCoverSize(art.getWidth(), art.getHeight(), edge);
        if (cover.getWidth() != size || cover.getHeight() != size) return false;
        android.graphics.Rect coverBounds = new android.graphics.Rect(), backBounds = new android.graphics.Rect(), moreBounds = new android.graphics.Rect();
        if (!cover.getGlobalVisibleRect(coverBounds) || !back.getGlobalVisibleRect(backBounds)
                || !more.getGlobalVisibleRect(moreBounds) || android.graphics.Rect.intersects(coverBounds, backBounds)
                || android.graphics.Rect.intersects(coverBounds, moreBounds)) return false;
        return !activity.expansiveNowPlaying() || columns.getWidth() > activity.ui().dp(1080)
                && cover.getWidth() >= activity.ui().dp(550);
    }

    private static void stage(Instrumentation test, PlaybackService player, MusicLibrary.Track track) throws Exception {
        main(test, () -> {
            player.setQueue(Collections.emptyList(), 0, "", 1, new org.json.JSONObject());
            player.enqueue(track);
            return null;
        });
    }

    private static MusicLibrary.Track track(File file, String title) {
        return new MusicLibrary.Track("landscape-playback-" + UUID.randomUUID(), Uri.fromFile(file), title,
                "RLPlayer QA", "", DURATION, RATE, 16, "audio/wav", null);
    }

    private static byte[] wave() {
        int bytes = RATE * DURATION / 1000 * 4;
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(RATE).putInt(RATE * 4).putShort((short) 4).putShort((short) 16)
                .putInt(0x61746164).putInt(bytes).array();
    }

    private static void click(Instrumentation test, MainActivity activity, String tag) throws Exception {
        require(main(test, () -> {
            View action = activity.getWindow().getDecorView().findViewWithTag(tag);
            return visible(action) && action.performClick();
        }), "可点击 " + tag);
    }

    private static void openInlineLyrics(Instrumentation test, MainActivity activity) throws Exception {
        try {
            waitFor(() -> main(test, () -> {
                if (!activity.onNowPage() || !activity.wide() || activity.showingNowLyrics() || !activity.hasWindowFocus()
                        || !bars(activity, false) || !nearWindowTop(activity)) return false;
                View decor = activity.getWindow().getDecorView();
                View action = decor.findViewWithTag("now-action-lyrics");
                if (action == null || !action.isShown() || !action.isEnabled() || !action.isClickable()) return false;
                if (!visible(action))
                    action.requestRectangleOnScreen(new android.graphics.Rect(0, 0, action.getWidth(), action.getHeight()), false);
                return visible(action) && action.performClick();
            }), "从横屏正在播放打开原位歌词");
            waitFor(() -> main(test, () -> activity.showingNowLyrics()
                    && visible(activity.getWindow().getDecorView().findViewWithTag("now-inline-lyrics"))),
                    "歌词按钮点击完成并显示播放页内的歌词区域");
        } catch (AssertionError timeout) {
            String actual = main(test, () -> {
                View decor = activity.getWindow().getDecorView();
                View action = decor.findViewWithTag("now-action-lyrics");
                android.graphics.Rect bounds = new android.graphics.Rect();
                boolean visible = action != null && action.getGlobalVisibleRect(bounds);
                return "now=" + activity.onNowPage() + " wide=" + activity.wide()
                        + " focus=" + activity.hasWindowFocus() + " barsHidden=" + bars(activity, false)
                        + " nearTop=" + nearWindowTop(activity) + " reader=" + activity.showingNowLyrics()
                        + " content=" + activity.contentWidthDp() + "x" + activity.contentHeightDp()
                        + " action=" + (action == null ? "missing" : action.isShown() + "/" + action.isEnabled()
                        + "/" + action.isClickable() + " visible=" + visible + " bounds=" + bounds);
            });
            throw new AssertionError(timeout.getMessage() + " [" + actual + "]", timeout);
        }
    }

    private static <T> T main(Instrumentation test, Callable<T> work) throws Exception {
        FutureTask<T> action = new FutureTask<>(work);
        test.runOnMainSync(action);
        return action.get();
    }

    private static void waitFor(Callable<Boolean> ready, String step) throws Exception {
        long end = SystemClock.uptimeMillis() + 10000;
        while (SystemClock.uptimeMillis() < end) {
            if (ready.call()) return;
            SystemClock.sleep(60);
        }
        throw new AssertionError(step);
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
