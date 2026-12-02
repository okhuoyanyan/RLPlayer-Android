package org.rlplayer.android;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.SeekBar;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class ExperienceUiChecks {
    static String run(Instrumentation test, String cachePrefix) throws Exception {
        return new ExperienceUiChecks(test, cachePrefix).run();
    }

    static String runCurrentTrack(Instrumentation test) throws Exception {
        ExperienceUiChecks checks = new ExperienceUiChecks(test, null);
        require(!NowPlayingViewport.useColumns(true, 509) && NowPlayingViewport.useColumns(true, 510)
                && !NowPlayingViewport.useColumns(false, 720)
                && !NowPlayingViewport.pinActions(244) && NowPlayingViewport.pinActions(245)
                && NowPlayingViewport.pinActions(380) && !NowPlayingViewport.pinActions(381)
                && NowPlayingViewport.largeRecentLimit(410) == 4 && NowPlayingViewport.largeRecentLimit(730) == 7
                && NowPlayingViewport.largeRecentLimit(975) == 8
                && NowPlayingViewport.largeRecentRowDp(730) > NowPlayingViewport.largeRecentRowDp(410),
                "窄、矮、横屏与竖屏使用各自安全的布局边界");
        require(ListeningMode.current(checks.context) != ListeningMode.REMOTE, "请先回到本机聆听模式");
        checks.activity = (MainActivity) test.startActivitySync(new Intent(checks.context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        int orientation = checks.activity.getRequestedOrientation();
        try {
            waitFor(() -> checks.ui(() -> checks.activity.playback() != null), "等待本机播放服务");
            PlaybackService.State before = checks.ui(checks.activity::playback);
            require(before.track != null && !before.playing && !before.preparing && !before.buffering,
                    "请保留一首已暂停的本机歌曲");
            checks.orient(true);
            waitFor(() -> checks.ui(checks::verifyListenGeometry), "横屏首页最近播放与歌单分栏且迷你播放可用");
            checks.pressMain(UiStrings.t("展开正在播放"));
            checks.awaitNowGeometry("横屏播放的封面、运输与快捷操作有独立空间");
            boolean artwork = checks.verifyKnownArtwork(before.track);
            checks.verifyNowFocus();
            checks.orient(false);
            checks.awaitNowGeometry("旋转后竖屏恢复单栏，三键保持统一中轴");
            checks.verifyNowActions(true);
            PlaybackService.State after = checks.ui(checks.activity::playback);
            require(after.track != null && before.track.id.equals(after.track.id)
                    && !after.playing && !after.preparing && !after.buffering && after.positionMs == before.positionMs,
                    "检查后当前歌曲与暂停位置保持原样");
            return "LOCAL_NOW_ACTIONS_PASS wide and portrait geometry, D-pad order, direct cover and lyrics, return, stale context, paused playback retained"
                    + " artwork=" + (artwork ? "loadedPixelsVerified" : "noExistingArtwork");
        } finally {
            checks.ui(() -> {
                checks.activity.setRequestedOrientation(orientation);
                checks.activity.finish();
                return null;
            });
        }
    }

    private boolean verifyListenGeometry() {
        View decor = activity.getWindow().getDecorView();
        if (find(decor, UiStrings.t("展开正在播放")) == null) return false;
        boolean wide = NowPlayingViewport.useColumns(activity.wide(), activity.contentWidthDp() - 44);
        View sections = decor.findViewWithTag("listen-wide-sections");
        if (!wide) return sections == null;
        View recent = find(decor, UiStrings.t("最近播放"));
        View playlists = find(decor, UiStrings.t("我的歌单"));
        if (sections == null || sections.getWidth() <= 0 || recent == null || playlists == null) return false;
        int[] a = new int[2], b = new int[2];
        recent.getLocationInWindow(a);
        playlists.getLocationInWindow(b);
        if (a[0] == b[0] || Math.abs(a[1] - b[1]) > activity.ui().dp(12)
                || sections.getWidth() > activity.ui().dp(NowPlayingViewport.MAX_WIDE_CONTENT_DP)) return false;
        if (!activity.largeScreen()) return true;
        ViewGroup recentRows = decor.findViewWithTag("listen-wide-recents");
        if (recentRows == null) return false;
        int count = 0;
        for (int index = 0; index < recentRows.getChildCount(); index++) {
            View row = recentRows.getChildAt(index);
            if (!(row.getTag() instanceof String key) || !key.startsWith("listen-recent-")) continue;
            if (row.getHeight() < activity.ui().dp(74)) return false;
            count++;
        }
        return count == activity.library().recent(NowPlayingViewport.largeRecentLimit(activity.contentHeightDp())).size();
    }

    private boolean verifyNowGeometry() {
        View decor = activity.getWindow().getDecorView();
        View cover = decor.findViewById(NowPlayingViewport.COVER_VIEW_ID);
        View pane = decor.findViewWithTag("now-wide-columns");
        boolean wide = NowPlayingViewport.usePlayerColumns(activity.wide(), activity.contentWidthDp());
        if (cover == null || cover.getWidth() <= 1 || wide != (pane != null)
                || !StudioModeChecks.nowActionsShareTransportAxis(decor)) return false;
        if (!wide) return true;
        View transport = decor.findViewWithTag("now-transport");
        int[] left = new int[2], right = new int[2];
        cover.getLocationInWindow(left);
        transport.getLocationInWindow(right);
        boolean rtl = decor.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        boolean large = activity.largeScreen();
        View space = decor.findViewWithTag("now-artwork-space");
        if (space == null || !(pane.getParent() instanceof View parent)
                || pane.getWidth() != parent.getWidth() || cover.getWidth() != cover.getHeight()
                || cover.getWidth() != NowPlayingViewport.wideCoverSize(space.getWidth(), space.getHeight(), activity.ui().dp(large ? 14 : 8))
                || (rtl ? left[0] < right[0] + transport.getWidth() : left[0] + cover.getWidth() > right[0])) return false;
        if (!large) return true;
        View seek = decor.findViewWithTag("now-seek");
        View toggle = decor.findViewWithTag("now-transport-toggle");
        View actions = decor.findViewWithTag("now-actions");
        if (seek == null || toggle == null || actions == null) return false;
        int[] timeline = new int[2], shortcuts = new int[2];
        seek.getLocationInWindow(timeline);
        actions.getLocationInWindow(shortcuts);
        int timelineGap = right[1] - timeline[1] - seek.getHeight();
        int transportGap = shortcuts[1] - right[1] - transport.getHeight();
        return toggle.getWidth() >= activity.ui().dp(activity.expansiveNowPlaying() ? 96 : 76)
                && actions.getHeight() >= activity.ui().dp(67)
                && timelineGap >= 0 && timelineGap <= activity.ui().dp(60)
                && transportGap >= 0 && transportGap <= activity.ui().dp(60);
    }

    private void awaitNowGeometry(String label) throws Exception {
        try {
            waitFor(() -> ui(this::verifyNowGeometry), label);
        } catch (AssertionError timeout) {
            String actual = ui(() -> {
                View root = activity.getWindow().getDecorView();
                StringBuilder bounds = new StringBuilder("wide=").append(activity.wide())
                        .append(" content=").append(activity.contentWidthDp()).append('×').append(activity.contentHeightDp())
                        .append(" aligned=").append(StudioModeChecks.nowActionsShareTransportAxis(root));
                for (String tag : new String[]{"now-cover", "now-wide-columns", "now-transport", "now-actions", "now-wide-actions-footer"}) {
                    View view = tag.equals("now-cover") ? root.findViewById(NowPlayingViewport.COVER_VIEW_ID) : root.findViewWithTag(tag);
                    bounds.append(' ').append(tag).append('=');
                    if (view == null) { bounds.append("absent"); continue; }
                    int[] location = new int[2];
                    view.getLocationInWindow(location);
                    bounds.append(location[0]).append(',').append(location[1]).append(',')
                            .append(view.getWidth()).append('×').append(view.getHeight());
                }
                return bounds.toString();
            });
            throw new AssertionError(label + " [" + actual + "]", timeout);
        }
    }

    private boolean verifyKnownArtwork(MusicLibrary.Track track) throws Exception {
        Uri expectedUri = MetadataRepository.get(context).cover(track);
        if (expectedUri == null) return false;
        Bitmap expected = CoverBitmap.read(context.getContentResolver(), expectedUri, 800);
        require(expected != null, "现有封面 URI 可解码");
        try {
            waitFor(() -> ui(() -> {
                ImageView image = activity.getWindow().getDecorView().findViewById(NowPlayingViewport.COVER_VIEW_ID);
                return image != null && expectedUri.equals(image.getTag())
                        && image.getDrawable() instanceof BitmapDrawable current
                        && expected.sameAs(current.getBitmap()) && verifyNowGeometry();
            }), "异步加载的真实封面像素正确，加载后布局与快捷操作仍对齐");
            return true;
        } finally {
            expected.recycle();
        }
    }

    private void verifyNowFocus() throws Exception {
        boolean reached = ui(() -> {
            View decor = activity.getWindow().getDecorView();
            View lyricButton = decor.findViewWithTag("now-action-lyrics");
            View chainButton = decor.findViewWithTag("now-action-chain");
            View castButton = decor.findViewWithTag("now-action-cast");
            boolean rtl = decor.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            int forward = rtl ? View.FOCUS_LEFT : View.FOCUS_RIGHT;
            return lyricButton != null && chainButton != null && castButton != null
                    && lyricButton.requestFocusFromTouch() && lyricButton.focusSearch(forward) == chainButton
                    && chainButton.focusSearch(forward) == castButton;
        });
        require(reached, "方向键依次找到歌词、信号链与投放");
    }

    private final Instrumentation driver;
    private final Context context;
    private final String prefix;
    private final StringBuilder report = new StringBuilder();
    private MainActivity activity;

    private ExperienceUiChecks(Instrumentation driver, String cachePrefix) {
        this.driver = driver;
        context = driver.getTargetContext();
        String safe = cachePrefix == null ? "experience" : cachePrefix.replaceAll("[^a-zA-Z0-9_-]", "");
        prefix = safe.length() < 3 ? "experience" : safe.substring(0, Math.min(32, safe.length()));
    }

    private String run() throws Exception {
        final SharedPreferences studioPrefs = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        final SharedPreferences listening = context.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        Map<String, ?> studioBefore = studioPrefs.getAll(), listeningBefore = listening.getAll();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service()); connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { service.set(null); }
        };
        int orientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        boolean bound = false, diagnostic = false, changedPrefs = false;
        File lyricWave = null, studioWave = null, lrc = null;
        try {
            byte[] wav = wave();
            lyricWave = File.createTempFile("experience-lyrics-", ".wav", context.getCacheDir());
            Files.write(lyricWave.toPath(), wav);
            MusicLibrary.Track lyricTrack = fixtureTrack(lyricWave, "潮汐 · 体验验收");
            lrc = lyricsFile(lyricTrack);
            require(lrc.getParentFile().isDirectory() || lrc.getParentFile().mkdirs(), "测试 LRC 目录");
            Files.write(lrc.toPath(), ("[00:00.00]潮声沿着海岸铺开\n[00:01.00]听见晚风经过\n"
                    + "[00:03.00]这里保留每一行的时间\n[00:06.00]波光在远处停留\n[00:12.00]看星光慢慢升起\n"
                    + "[00:19.00]把声音交给回声\n[00:25.00]直到潮水归来").getBytes(StandardCharsets.UTF_8));
            studioWave = File.createTempFile("experience-studio-", ".wav", context.getCacheDir());
            Files.write(studioWave.toPath(), wav);
            MusicLibrary.Track studio = fixtureTrack(studioWave, "音乐台 · PCM 体验验收");
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(8, TimeUnit.SECONDS), "连接真实播放服务");
            PlaybackService player = service.get();
            PlaybackService.State before = ui(player::state);
            require(!before.playing && !before.preparing && !before.buffering, "当前会话正在播放，验收需要从静止会话启动");
            isolation.begin(driver, player);
            diagnostic = true;
            changedPrefs = true;
            require(studioPrefs.edit().putInt("bank", 0).putBoolean("live_studio", true).commit(), "隔离 A 组");
            new StudioBank(4, "poly-sinc-short-lp", new JSONObject()).withDsd(false, 64).save(studioPrefs, 0);
            ListeningMode.useStudio(context);
            ui(() -> {
                player.setQueue(Collections.emptyList(), 0, "", 1, new JSONObject());
                player.setShuffle(false); player.setRepeat(0);
                player.enqueue(studio); player.enqueue(lyricTrack); player.enqueue(studio);
                return null;
            });
            activity = (MainActivity) driver.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            orientation = activity.getRequestedOrientation();
            waitFor(() -> ui(() -> activity.playback() != null), "Activity 已连接");
            orient(true);
            tab(MainActivity.STUDIO);
            verifyStudio(studio);
            capture("studio-landscape", true);
            orient(false);
            verifyStudio(studio);
            capture("studio-portrait", false);

            orient(true);
            require(!inMain("输出设备"), "音乐台没有重复的输出设备行");
            pressMain(UiStrings.t("设置"));
            pressWindow(UiStrings.t("输出与设备"));
            for (String label : new String[]{"系统音频输出", "外接 USB DAC", "UPnP 投放", "RLNet · 遥控电脑"}) {
                require(inMain(label), "设备入口 " + label);
            }
            capture("devices-landscape", true);
            back();
            back();
            tab(MainActivity.LISTEN);
            pressMain(UiStrings.t("设置"));
            pressWindow(UiStrings.t("聆听模式"));
            pressWindow(ListeningMode.REMOTE.label());
            waitFor(() -> has(UiStrings.t("连接电脑播放器")) && has(UiStrings.t("重新扫描")), "电脑遥控连接页提供局域网发现");
            back();
            waitFor(() -> has(ListeningMode.REMOTE.label()), "取消电脑遥控后返回聆听模式");
            back();
            waitFor(() -> has(UiStrings.t("输出与设备")), "从聆听模式返回设置");
            back();
            waitFor(() -> has(UiStrings.t("展开正在播放")), "关闭设置后返回本机聆听");

            JSONObject limited = new JSONObject().put("volumeDb", -44);
            ui(() -> { player.playQueueItem(1, "", 1, limited); return null; });
            waitFor(() -> ui(() -> player.state().presentedFrames > 0 && player.state().track.id.equals(lyricTrack.id)), "歌词曲真实出帧");
            pressMain("展开正在播放");
            verifyNowActions(false);
            require(inMain("喜欢这首歌") || inMain("取消喜欢"), "正在播放红心入口");
            require(inMain("添加到歌单"), "正在播放添加到歌单入口");
            pressMain(UiStrings.t("投放"));
            waitFor(() -> has(UiStrings.t("UPnP 投放"))
                    && has(UiStrings.t("遥控电脑版"))
                    && has(UiStrings.t("更多输出"))
                    && has(UiStrings.t("播放手机音源 · 使用手机设置")), "PCM 升频时投放菜单区分手机处理和电脑遥控");
            back();
            waitFor(() -> has(UiStrings.t("歌词")), "关闭投放后返回播放页");
            ui(() -> { player.seekTo(0); return null; });
            orient(false);
            pressMain("歌词");
            LyricsScreen lyrics = (LyricsScreen) field(MainActivity.class, "lyrics").get(activity);
            Field modal = field(LyricsScreen.class, "dialog"), document = field(LyricsScreen.class, "document");
            Field highlighted = field(LyricsScreen.class, "active");
            Field renderedLines = field(LyricsScreen.class, "rows");
            waitFor(() -> ui(() -> {
                LocalLyrics text = (LocalLyrics) document.get(lyrics);
                Dialog window = (Dialog) modal.get(lyrics);
                ListView rows = (ListView) renderedLines.get(lyrics);
                return window != null && window.isShowing() && text != null && text.timed && text.lines.size() >= 2
                        && rows != null && rows.getChildCount() > 0 && visible(rows);
            }), "真实本地 LRC 加载为多条同步歌词");
            ui(() -> {
                Dialog window = (Dialog) modal.get(lyrics);
                require(window.getWindow().getAttributes().width == WindowManager.LayoutParams.MATCH_PARENT
                        && window.getWindow().getAttributes().height == WindowManager.LayoutParams.MATCH_PARENT, "歌词全屏");
                return null;
            });
            long lyricFirst = ui(() -> {
                LocalLyrics value = (LocalLyrics) document.get(lyrics);
                long timestamp = value.lines.get(0).timeMs;
                if (timestamp > player.state().positionMs + 1000) player.seekTo(Math.max(0, timestamp - 250));
                return player.state().positionMs;
            });
            waitFor(() -> ui(() -> {
                PlaybackService.State state = player.state();
                LocalLyrics text = (LocalLyrics) document.get(lyrics);
                int active = highlighted.getInt(lyrics);
                return state.positionMs > lyricFirst && state.presentedFrames > 0 && active >= 0
                        && active == text.active(state.positionMs);
            }), "歌词高亮跟随实际播放位置");
            orient(true);
            waitFor(() -> ui(() -> visible(activity.getWindow().getDecorView().findViewWithTag("now-inline-lyrics"))),
                    "横屏歌词在正在播放内原位显示");
            capture("lyrics-landscape", true);
            orient(false);
            waitFor(() -> has("收起歌词") && has(lyricTrack.title), "竖屏恢复正在显示的歌词");
            capture("lyrics-portrait", false);
            textStatus("EXPERIENCE_SOURCE studio=" + studio.title + " lyrics=" + lyricTrack.title);

            // Verify the more detailed interactions after delivering the core screenshots.
            verifyLyricsControls(player, lyrics, document, renderedLines, lyricTrack, studio);
            back();
            orient(true);
            ui(() -> {
                player.setQueue(Collections.emptyList(), 0, "", 1, new JSONObject());
                player.enqueue(studio); player.enqueue(lyricTrack);
                return null;
            });
            tab(MainActivity.STUDIO);
            pressMain("选择升频倍率");
            waitFor(() -> has("PCM 升频倍率") && has("4×"), "倍率选择器显示源率支持的 4×");
            back();
            pressMain("选择滤波预设");
            waitFor(() -> has("采用此滤波") && contains("当前音源") && contains("第 1 级") && contains("抽头"),
                    "真音源的滤波分级及每相抽头");
            capture("filter-landscape", true);
            back();
            pressMain("高级音频设置");
            waitFor(() -> has("两段升频") && has("DAC 有效位深"), "高级音频设置");
            pressWindow("抖动");
            waitFor(() -> has("TPDF") || contains("三角"), "抖动选择");
            back();
            pressMain("高级音频设置");
            pressWindow("噪声整形");
            waitFor(() -> has("NS4") || has("NS9"), "噪声整形选择");
            back();
            pressMain("均衡器");
            require(has("参数均衡器（PEQ）") && has("导入耳机 EQ") && has("导入 PEQ"), "三条 EQ 入口");
            pressWindow("参数均衡器（PEQ）");
            waitFor(() -> has("参数均衡") && has("前级增益 dB") && has("添加滤波段"), "PEQ 编辑真实打开");
            back();
            pressMain("均衡器");
            Instrumentation.ActivityMonitor sourcePicker = PlayerMenuChecks.interceptDocumentPicker(driver);
            try {
                pressWindow("导入 PEQ");
                waitFor(() -> sourcePicker.getHits() > 0, "导入 PEQ 实际打开 Android 文件选择");
            } finally { driver.removeMonitor(sourcePicker); }
            pressMain("均衡器");
            pressWindow("导入耳机 EQ");
            waitFor(() -> has("OPRA 耳机数据库"), "打开 OPRA 离线目录");
            setSearch("HD600");
            pressWindow("Sennheiser · HD 600");
            pressWindowContaining("Measured by Filk");
            waitFor(() -> has("导入到参数均衡器") && contains("105") && contains("6.20"), "预览真实 HD600 配置");
            capture("headphone-landscape", true);
            StudioBank beforeImport = StudioBank.load(studioPrefs, 0);
            pressWindow("导入到参数均衡器");
            waitFor(() -> contains("覆盖") && has("确认") && has("取消"), "覆盖确认");
            pressWindow("取消");
            require(StudioBank.load(studioPrefs, 0).sameSettings(beforeImport), "取消覆盖保留当前音色设置");
            pressWindow("导入到参数均衡器");
            pressWindow("确认");
            waitFor(() -> {
                JSONArray bands = StudioBank.load(studioPrefs, 0).effects.optJSONArray("eq");
                return bands != null && bands.length() > 0;
            }, "确认后实际写入 PEQ");
            require(!StudioBank.load(studioPrefs, 0).effects.has("headphoneEq"), "耳机曲线进入同一 PEQ");
            return "EXPERIENCE_UI_PASS studio layouts and filter facts, quantization, three EQ entries and OPRA cancel/confirm, processed UPnP menu, remote discovery and return, real synced lyrics, favorite and playlist"
                    + report;
        } finally {
            try {
                if (diagnostic && service.get() != null) isolation.restoreBeforeUnbind(driver, service.get());
            } finally {
                try {
                    if (activity != null) {
                        int original = orientation;
                        ui(() -> { activity.setRequestedOrientation(original); activity.finish(); return null; });
                    }
                    if (bound) context.unbindService(connection);
                    driver.waitForIdleSync();
                    if (changedPrefs) {
                        restore(studioPrefs, studioBefore, "bank", "applied_bank", "studio_0", "studio_active", "live_studio");
                        restore(listening, listeningBefore, "mode");
                    }
                    if (diagnostic) isolation.saveAndVerify();
                } finally {
                    if (lrc != null) Files.deleteIfExists(lrc.toPath());
                    if (lyricWave != null) Files.deleteIfExists(lyricWave.toPath());
                    if (studioWave != null) Files.deleteIfExists(studioWave.toPath());
                }
            }
        }
    }

    private void verifyLyricsControls(PlaybackService player, LyricsScreen screen, Field document, Field renderedLines,
                                      MusicLibrary.Track original, MusicLibrary.Track next) throws Exception {
        long duration = Math.max(1, original.durationMs);
        LocalLyrics originalText = ui(() -> (LocalLyrics) document.get(screen));
        long position = ui(() -> player.state().positionMs);
        int index = -1;
        for (int i = 0; i < originalText.lines.size(); i++) {
            long time = originalText.lines.get(i).timeMs;
            if (time + 1300 < duration && Math.abs(time - position) >= 950) { index = i; break; }
        }
        require(index >= 0, "本地 LRC 有另一句可验证跳转");
        int selected = index;
        ui(() -> { ((ListView) renderedLines.get(screen)).setSelectionFromTop(selected, 0); return null; });
        waitFor(() -> ui(() -> {
            ListView rows = (ListView) renderedLines.get(screen);
            int offset = selected - rows.getFirstVisiblePosition();
            View visibleRow = offset < 0 ? null : rows.getChildAt(offset);
            return visibleRow != null && rows.performItemClick(visibleRow, selected, rows.getItemIdAtPosition(selected));
        }), "实际点击歌词句子");
        long stamp = originalText.lines.get(selected).timeMs;
        waitFor(() -> ui(() -> Math.abs(player.state().positionMs - stamp) < 900), "点歌词跳到该句时间");

        Field timeline = field(LyricsScreen.class, "timeline");
        double target = stamp < duration / 2 ? .72 : .27;
        Rect seekBounds = ui(() -> {
            SeekBar bar = (SeekBar) timeline.get(screen);
            int[] xy = new int[2]; bar.getLocationOnScreen(xy);
            return new Rect(xy[0] + bar.getPaddingLeft(), xy[1], xy[0] + bar.getWidth() - bar.getPaddingRight(), xy[1] + bar.getHeight());
        });
        require(!seekBounds.isEmpty(), "歌词时间条可用");
        pointer(driver, seekBounds.left + (int) (seekBounds.width() * target), seekBounds.centerY());
        waitFor(() -> ui(() -> Math.abs(player.state().positionMs - duration * target) < 1400), "歌词时间条同步真实播放位置");
        pressWindow("下一首");
        waitFor(() -> ui(() -> player.state().track != null && player.state().track.id.equals(next.id)
                && document.get(screen) != originalText) && has(next.title), "歌词页下一首跟随队列并清掉上一首歌词");
        textStatus("EXPERIENCE_LYRICS_CONTROLS=行跳转、进度条、下一首均通过");
    }

    private static MusicLibrary.Track fixtureTrack(File wav, String title) {
        return new MusicLibrary.Track("experience-" + UUID.randomUUID(), Uri.fromFile(wav), title,
                "本机测试音源", "", 28000, 44100, 16, "audio/wav", null);
    }

    private void verifyStudio(MusicLibrary.Track source) throws Exception {
        waitFor(() -> inMain("选择升频倍率") && inMain("选择滤波预设") && inMain("PCM 升频")
                        && inMain("抖动") && inMain("噪声整形")
                        && ui(() -> activity.current() != null && source.id.equals(activity.current().id)),
                "音乐台可读 PCM 音源和首屏关键控件（含抖动与噪声整形）");
        require(!inMain("播放试听") && !inMain("应用至播放"), "隐藏旧试听和应用入口");
        require(ui(() -> visible(find(activity.getWindow().getDecorView(), "选择升频倍率"))
                && visible(find(activity.getWindow().getDecorView(), "选择滤波预设"))), "在首屏显示倍率与滤波");
        require(ui(() -> {
            View root = activity.getWindow().getDecorView();
            View output = root.findViewWithTag("studio-output-column");
            View audioTools = root.findViewWithTag("studio-tone-column");
            View rate = root.findViewWithTag("studio-rate");
            View eq = root.findViewWithTag("studio-eq");
            boolean paired = NowPlayingViewport.useColumns(activity.wide(), activity.contentWidthDp() - 44);
            if (rate == null || eq == null || rate.getHeight() < activity.ui().dp(48) || eq.getHeight() < activity.ui().dp(48))
                return false;
            if (!paired) return output == null && audioTools == null;
            if (output == null || audioTools == null || output.getWidth() <= 0 || audioTools.getWidth() <= 0) return false;
            int[] a = new int[2], b = new int[2];
            output.getLocationInWindow(a);
            audioTools.getLocationInWindow(b);
            return a[1] == b[1] && (a[0] + output.getWidth() <= b[0] || b[0] + audioTools.getWidth() <= a[0]);
        }), "音乐台按窗口宽度切换输出与音色分区，关键操作保留足够的触控高度");
    }

    private File lyricsFile(MusicLibrary.Track track) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(track.id.getBytes(StandardCharsets.UTF_8));
        StringBuilder id = new StringBuilder();
        for (byte value : digest) id.append(String.format(Locale.ROOT, "%02x", value & 255));
        return new File(new File(context.getFilesDir(), "local-lyrics"), id + ".lrc");
    }

    private void capture(String label, boolean wide) throws Exception {
        try { driver.getUiAutomation().waitForIdle(200, 1400); } catch (java.util.concurrent.TimeoutException ignored) {}
        SystemClock.sleep(430);
        long deadline = SystemClock.elapsedRealtime() + 7000;
        int same = 0;
        int[] previous = null;
        while (SystemClock.elapsedRealtime() < deadline) {
            Bitmap screenshot = driver.getUiAutomation().takeScreenshot();
            if (screenshot == null) continue;
            try {
                int w = screenshot.getWidth(), h = screenshot.getHeight();
                if ((w > h) == wide) {
                    int[] fingerprint = {w,h,screenshot.getPixel(w/32,h/4),screenshot.getPixel(w/3,h/6),screenshot.getPixel(w/2,h/3)};
                    same = Arrays.equals(fingerprint, previous) ? same + 1 : 1;
                    previous = fingerprint;
                    if (same >= 3) {
                        File png = File.createTempFile(prefix + "-" + label + "-", ".png", activity.getCacheDir());
                        try (FileOutputStream out = new FileOutputStream(png)) {
                            require(screenshot.compress(Bitmap.CompressFormat.PNG, 100, out), "写入实机截图");
                        }
                        textStatus("EXPERIENCE_" + label.toUpperCase(Locale.ROOT).replace('-', '_') + "=" + png.getAbsolutePath());
                        return;
                    }
                } else { same = 0; previous = null; }
            } finally { screenshot.recycle(); }
            SystemClock.sleep(170);
        }
        throw new AssertionError("窗口尚未稳定合成：" + label);
    }

    private void textStatus(String text) {
        report.append('\n').append(text);
        Bundle update = new Bundle();
        update.putString("stream", "\n" + text + "\n");
        driver.sendStatus(0, update);
    }

    private void orient(boolean wide) throws Exception {
        ui(() -> { activity.setRequestedOrientation(wide ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT); return null; });
        int target = wide ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
        waitFor(() -> ui(() -> activity.getResources().getConfiguration().orientation == target), "旋转完成");
    }

    private void tab(int index) throws Exception {
        ui(() -> { View nav = activity.getWindow().getDecorView().findViewWithTag("navigation-" + index);
            require(nav != null && nav.performClick(), "导航 " + index); return null; });
        driver.waitForIdleSync();
    }

    private boolean inMain(String label) throws Exception {
        return ui(() -> find(activity.getWindow().getDecorView(), label) != null);
    }

    private void verifyNowActions(boolean checkStaleContext) throws Exception {
        waitFor(() -> ui(() -> StudioModeChecks.nowActionsShareTransportAxis(activity.getWindow().getDecorView())),
                "单曲页三键与运输控制共用中轴");
        pressMain(UiStrings.t("更多"));
        waitFor(() -> has(UiStrings.t("更换本曲封面")) && has(UiStrings.t("更换歌词")),
                "正在播放的更多菜单直接提供更换封面和歌词");
        pressWindow(UiStrings.t("更换本曲封面"));
        waitFor(() -> has(UiStrings.t("从本机选择图片")), "直接打开本曲封面选择器");
        java.util.function.BooleanSupplier coverContext = checkStaleContext ? mediaContext() : null;
        back();
        waitFor(() -> has(UiStrings.t("更多")) && inMain(UiStrings.t("歌词")), "封面选择器返回歌词所在的播放页");
        pressMain(UiStrings.t("更多"));
        pressWindow(UiStrings.t("更换歌词"));
        waitFor(() -> has(UiStrings.t("选择歌词")), "直接打开本曲歌词选择器");
        java.util.function.BooleanSupplier lyricsContext = checkStaleContext ? mediaContext() : null;
        back();
        waitFor(() -> has(UiStrings.t("更多")) && inMain(UiStrings.t("歌词")), "歌词选择器返回播放页");
        if (checkStaleContext) {
            require(ui(() -> coverContext.getAsBoolean() && lyricsContext.getAsBoolean()), "同一首歌曲仍满足原选择器的曲目守卫");
            back();
            require(ui(() -> !coverContext.getAsBoolean() && !lyricsContext.getAsBoolean()), "离开播放页后旧选择器不可继续保存");
        }
    }

    private java.util.function.BooleanSupplier mediaContext() throws Exception {
        Object picker = field(MainActivity.class, "localMediaChoices").get(activity);
        return ui(() -> (java.util.function.BooleanSupplier) field(LocalMediaChoices.class, "valid").get(picker));
    }

    private void pressMain(String label) throws Exception {
        waitFor(() -> ui(() -> clickMain(activity, label)), "真实入口 " + label);
    }

    static boolean clickMain(MainActivity activity, String label) {
        View target = find(activity.getWindow().getDecorView(), label);
        if (target == null) return false;
        while (!target.isClickable() && target.getParent() instanceof View) target = (View) target.getParent();
        target.requestRectangleOnScreen(new Rect(0, 0, target.getWidth(), target.getHeight()), true);
        return target.isEnabled() && target.performClick();
    }

    private void pressWindow(String label) throws Exception { pressWindowNode(label, false); }
    private void pressWindowContaining(String label) throws Exception { pressWindowNode(label, true); }

    private void pressWindowNode(String label, boolean partial) throws Exception {
        waitFor(() -> {
            AccessibilityNodeInfo leaf = node(driver.getUiAutomation().getRootInActiveWindow(), label, partial);
            if (leaf == null) return false;
            for (AccessibilityNodeInfo current = leaf; current != null; current = current.getParent()) {
                if (current.isClickable() && current.isEnabled() && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
            return tap(driver, leaf);
        }, "弹层控件 " + label);
    }

    private boolean has(String label) { return has(driver, label); }
    private boolean contains(String label) { return contains(driver, label); }

    static boolean contains(Instrumentation test, String label) {
        return node(test.getUiAutomation().getRootInActiveWindow(), label, true) != null;
    }

    static boolean has(Instrumentation test, String label) {
        return node(test.getUiAutomation().getRootInActiveWindow(), label, false) != null;
    }

    static void selectSheetOption(Instrumentation test, String label) throws Exception {
        waitFor(() -> {
            AccessibilityNodeInfo item = node(test.getUiAutomation().getRootInActiveWindow(), label, false);
            if (item == null) return false;
            for (AccessibilityNodeInfo parent = item; parent != null; parent = parent.getParent()) {
                if (parent.isClickable() && parent.isEnabled() && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
            return tap(test, item);
        }, "倍率弹层选项 " + label);
    }

    private static boolean tap(Instrumentation test, AccessibilityNodeInfo item) {
        if (!item.isVisibleToUser() || !item.isEnabled()) return false;
        Rect target = new Rect();
        item.getBoundsInScreen(target);
        if (target.isEmpty()) return false;
        pointer(test, target.centerX(), target.centerY());
        return true;
    }

    private static void pointer(Instrumentation test, int x, int y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_UP, x, y, 0);
        try { test.sendPointerSync(down); test.sendPointerSync(up); }
        finally { down.recycle(); up.recycle(); }
    }

    private static AccessibilityNodeInfo node(AccessibilityNodeInfo root, String label, boolean partial) {
        if (root == null) return null;
        if (matches(root.getText(), label, partial) || matches(root.getContentDescription(), label, partial)) return root;
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo hit = node(root.getChild(i), label, partial);
            if (hit != null) return hit;
        }
        return null;
    }

    private void setSearch(String value) throws Exception {
        waitFor(() -> {
            AccessibilityNodeInfo input = editable(driver.getUiAutomation().getRootInActiveWindow());
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
            return input != null && input.isEnabled() && input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        }, "搜索 HD600");
    }

    private static AccessibilityNodeInfo editable(AccessibilityNodeInfo root) {
        if (root == null || root.isEditable()) return root;
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo target = editable(root.getChild(i));
            if (target != null) return target;
        }
        return null;
    }

    private static boolean matches(CharSequence value, String label, boolean partial) {
        return value != null && (partial ? value.toString().contains(label) : label.contentEquals(value));
    }

    private static View find(View root, String label) {
        if (matches(root.getContentDescription(), label, false) || (root instanceof TextView && matches(((TextView) root).getText(), label, false))) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean visible(View view) { return view != null && view.getGlobalVisibleRect(new Rect()); }
    private void back() { driver.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); driver.waitForIdleSync(); }

    private <T> T ui(Callable<T> call) throws Exception {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Throwable> fail = new AtomicReference<>();
        driver.runOnMainSync(() -> { try { value.set(call.call()); } catch (Throwable problem) { fail.set(problem); } });
        if (fail.get() instanceof Error) throw (Error) fail.get();
        if (fail.get() != null) throw new IllegalStateException(fail.get());
        return value.get();
    }

    interface Condition { boolean test() throws Exception; }

    private static void waitFor(Condition check, String step) throws Exception {
        long limit = SystemClock.elapsedRealtime() + 10500;
        while (SystemClock.elapsedRealtime() < limit) {
            if (check.test()) return;
            SystemClock.sleep(75);
        }
        throw new AssertionError(step);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field result = type.getDeclaredField(name); result.setAccessible(true); return result;
    }

    static void restore(SharedPreferences prefs, Map<String, ?> prior, String... keys) {
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : keys) {
            Object value = prior.get(key);
            if (value instanceof String) editor.putString(key, (String) value);
            else if (value instanceof Integer) editor.putInt(key, (Integer) value);
            else if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
            else editor.remove(key);
        }
        require(editor.commit(), "恢复验收涉及的用户偏好");
        for (String key : keys) require(java.util.Objects.equals(prior.get(key), prefs.getAll().get(key)), "查验已恢复 " + key);
    }

    private static byte[] wave() {
        int rate = 44100, frames = rate * 28, size = frames * 4;
        ByteBuffer buffer = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(0x46464952).putInt(36 + size).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(rate).putInt(rate * 4).putShort((short) 4).putShort((short) 16)
                .putInt(0x61746164).putInt(size);
        for (int i = 0; i < frames; i++) {
            short sample = (short) (100 * Math.sin(2 * Math.PI * 440 * i / rate));
            buffer.putShort(sample).putShort(sample);
        }
        return buffer.array();
    }

    private static void require(boolean check, String label) { if (!check) throw new AssertionError(label); }
}
