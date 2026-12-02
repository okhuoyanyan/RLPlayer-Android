package org.rlplayer.android;

import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.AtomicFile;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class LyricsSurfaceChecks {
    private static final int NOTICE = 1615;

    static String run(Instrumentation test, Bundle arguments) throws Exception {
        Context context = test.getTargetContext();
        boolean mediaCard = arguments.containsKey("media_card_lyrics");
        boolean screenshots = "1".equals(arguments.getString("lyrics_capture"));
        StringBuilder captures = new StringBuilder();
        boolean overlay = Settings.canDrawOverlays(context);
        boolean notifications = PlaybackLyrics.canNotify(context);
        if ("1".equals(arguments.getString("lyrics_require_permissions"))) {
            require(overlay && notifications, "严格检查需要手动授予悬浮窗和通知权限");
        }
        LocalLyrics positions = LocalLyrics.parse("[offset:200]\n[00:01.20]一\n[00:02.20]二\n[00:02.20]译");
        require(PlaybackLyrics.currentLine(positions, 999).isEmpty()
                && PlaybackLyrics.currentLine(positions, 1000).equals("一")
                && PlaybackLyrics.currentLine(positions, 2000).equals("二\n译")
                && PlaybackLyrics.currentLine(LocalLyrics.parse("纯文本"), 5000).isEmpty(),
                "LRC offset、边界、译文和纯文本均采用实时时间轴");
        JSONObject pc = new JSONObject().put("pos", 1.25).put("dur", 3.0).put("playing", true);
        require(RemoteLyricsView.positionMs(pc, 500) == 1750 && RemoteLyricsView.positionMs(pc, 9000) == 2850
                        && RemoteLyricsView.positionMs(pc.put("paused", true), 1000) == 1250
                        && RemoteLyricsView.positionMs(pc.put("pos", 2.75).put("paused", false), 500) == 3000,
                "远端歌词以电脑秒数换算，暂停不推算，跳转替换旧快照");

        String key = "lyrics-surface-qa-" + UUID.randomUUID();
        SharedPreferences options = context.getSharedPreferences(key, Context.MODE_PRIVATE);
        File media = File.createTempFile("lyrics-surface-qa-", ".wav", context.getCacheDir());
        MusicLibrary.Track timed = new MusicLibrary.Track(key + "-timed", Uri.fromFile(media), "同步歌词验证", mediaCard ? "RLPlayer 试音艺人" : "", mediaCard ? "RLPlayer 试音专辑" : "",
                10000, 44100, 16, "audio/wav", null, "", 0, 0, false, 0, 0, "lyrics-surface-qa.wav");
        MusicLibrary.Track plain = new MusicLibrary.Track(key + "-plain", Uri.fromFile(media), "纯文本歌词验证", "", "",
                10000, 44100, 16, "audio/wav", null, "", 0, 0, false, 0, 0, "lyrics-surface-qa.wav");
        File lyricsDir = new File(context.getFilesDir(), "local-lyrics");
        AtomicFile timedFile = MetadataLocalLyrics.boundFile(context, timed);
        AtomicFile plainFile = MetadataLocalLyrics.boundFile(context, plain);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service()); connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { service.set(null); }
        };
        AtomicReference<PlaybackLyrics> presenter = new AtomicReference<>();
        AtomicReference<Runnable> listener = new AtomicReference<>();
        boolean bound = false, isolated = false;
        try {
            Files.write(media.toPath(), silentWave());
            require(lyricsDir.isDirectory() || lyricsDir.mkdirs(), "本地歌词专用目录可写");
            String timedText = "[00:00.00]同步第一句\n[00:02.00]<00:02.00>同步<00:02.50>第二<00:03.00>句\n[00:05.00]同步第三句";
            if (arguments.containsKey("lyrics_follow")) {
                StringBuilder extended = new StringBuilder(timedText);
                for (int i = 6; i < 40; i++) extended.append(String.format(java.util.Locale.ROOT, "\n[00:%02d.00]后续歌词 %d", i, i));
                timedText = extended.toString();
            }
            write(timedFile, timedText);
            write(plainFile, "这段没有时间轴\n第二行也没有时间轴");
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(8, TimeUnit.SECONDS), "实际连接播放服务");
            PlaybackService player = service.get();
            require(onMain(test, () -> !player.state().playing && !player.state().preparing), "先暂停原用户会话");
            isolation.begin(test, player);
            isolated = true;
            if (mediaCard) return verifyMediaCard(test, arguments, player, timed, plain);
            if (arguments.containsKey("lyrics_follow")) return verifyLyricsFollow(test, player, timed, plain);
            test.runOnMainSync(() -> {
                options.edit().putString(PlaybackLyrics.MODE, PlaybackLyrics.FLOAT)
                        .putBoolean(PlaybackLyrics.NOTIFICATION, true).apply();
                PlaybackLyrics visible = new PlaybackLyrics(context, null, options, NOTICE);
                presenter.set(visible);
                Runnable update = () -> {
                    PlaybackService.State state = player.state();
                    visible.update(state.track, state.positionMs, state.playing && !state.buffering, state.paused);
                };
                listener.set(update);
                player.addListener(update);
                player.setQueue(Arrays.asList(timed, plain), 0, "", 1, new JSONObject());
            });
            Field overlayLine = PlaybackLyrics.class.getDeclaredField("overlayLine");
            overlayLine.setAccessible(true);
            if (overlay || notifications) {
                await(test, () -> surfaces(context, presenter.get(), overlayLine, overlay, notifications,
                        "同步第一句", false), "首句自动出现");
            } else await(test, () -> player.state().playing && player.state().positionMs > 100, "播放读头开始推进");
            if (screenshots && overlay) captures.append(capture(test, "floating"));
            test.runOnMainSync(() -> { player.seekTo(3500); player.playPause(); });
            await(test, () -> player.state().paused && surfaces(context, presenter.get(), overlayLine, overlay,
                    notifications, "同步第二句", true), "跳转暂停时通知标为暂停、浮窗隐藏");
            test.runOnMainSync(() -> {
                options.edit().putString(PlaybackLyrics.MODE, PlaybackLyrics.TOP).apply();
                player.seekTo(5500);
                player.playPause();
            });
            await(test, () -> player.state().playing && player.state().positionMs >= 5500
                    && surfaces(context, presenter.get(), overlayLine, overlay, notifications, "同步第三句", false),
                    "继续播放后贴顶歌词和通知同步到第三句");
            if (overlay) {
                require(onMain(test, () -> {
                    TextView row = overlayText(presenter.get(), overlayLine);
                    return row != null && row.getMaxLines() == 1 && row.isShown();
                }), "贴顶模式仅显示一行真实窗口");
            }
            if (screenshots && overlay) captures.append(capture(test, "top"));
            if (screenshots && notifications) {
                test.runOnMainSync(player::playPause);
                await(test, () -> player.state().paused
                        && surfaces(context, presenter.get(), overlayLine, overlay, true, "同步第三句", true),
                        "暂停后固定第三句，再拍独立歌词通知");
                captures.append(captureInNotificationShade(test, arguments));
            }
            test.runOnMainSync(() -> {
                player.next();
                if (player.state().paused) player.playPause();
            });
            await(test, () -> player.state().playing && player.state().track != null
                    && player.state().track.id.equals(plain.id)
                    && overlayText(presenter.get(), overlayLine) == null
                    && notice(context) == null, "切至纯文本曲目时清掉旧句");
            return "LYRICS_SURFACES realPlayback=true boundLrc=true offset=true seek=true pause=true switch=true"
                    + " actualOverlay=" + overlay + " actualNotification=" + notifications + captures;
        } finally {
            try {
                if (presenter.get() != null) test.runOnMainSync(() -> {
                    PlaybackService player = service.get();
                    if (player != null && listener.get() != null) player.removeListener(listener.get());
                    presenter.get().close();
                });
                if (isolated && service.get() != null) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                if (bound) context.unbindService(connection);
                try {
                    if (isolated) { test.waitForIdleSync(); isolation.saveAndVerify(); }
                } finally {
                    context.deleteSharedPreferences(key);
                    timedFile.delete();
                    plainFile.delete();
                    Files.deleteIfExists(media.toPath());
                }
            }
        }
    }

    private static String verifyLyricsFollow(Instrumentation test, PlaybackService player,
                                             MusicLibrary.Track timed, MusicLibrary.Track plain) throws Exception {
        require(ListeningMode.current(test.getTargetContext()) != ListeningMode.REMOTE, "从本机聆听模式运行同步歌词验收");
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(test.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try {
            await(test, () -> activity.outputService() != null, "界面连接实际播放服务");
            test.runOnMainSync(() -> player.setQueue(Arrays.asList(timed, plain), 0, "", 1, new JSONObject()));
            await(test, () -> player.state().playing && player.state().positionMs >= 200, "实际开始播放歌词夹具");
            test.runOnMainSync(player::playPause);
            test.runOnMainSync(() -> activity.navigate(MainActivity.NOW));
            StudioListenChecks.press(test, activity, UiStrings.t("歌词"));
            Field lyricsField = MainActivity.class.getDeclaredField("lyrics");
            lyricsField.setAccessible(true);
            LyricsScreen screen = (LyricsScreen) lyricsField.get(activity);
            Field rowsField = LyricsScreen.class.getDeclaredField("rows");
            rowsField.setAccessible(true);
            await(test, () -> "同步第一句".equals(selectedText(lyricRows(rowsField, screen))), "本机歌词首句同步");
            test.runOnMainSync(() -> player.seekTo(2800));
            await(test, () -> {
                ListView list = lyricRows(rowsField, screen);
                TextView row = list == null ? null : visibleSelected(list);
                if (row == null || !(row.getText() instanceof Spanned text)) return false;
                for (ForegroundColorSpan span : text.getSpans(0, text.length(), ForegroundColorSpan.class)) {
                    if (text.subSequence(text.getSpanStart(span), text.getSpanEnd(span)).toString().equals("第二")) return true;
                }
                return false;
            }, "暂停并跳转后只给真实时间标签对应词上色");
            ListView list = lyricRows(rowsField, screen);
            dragLyrics(test, list);
            await(test, () -> list.getFirstVisiblePosition() > 1, "手动滚动时离开暂停中的歌词");
            await(test, () -> "同步第二句".equals(selectedText(list)), "同一句仍然暂停，滚动结束后返回当前歌词");
            test.runOnMainSync(player::next);
            Field noteField = LyricsScreen.class.getDeclaredField("note");
            noteField.setAccessible(true);
            await(test, () -> {
                try {
                    TextView note = (TextView) noteField.get(screen);
                    ListView plainRows = lyricRows(rowsField, screen);
                    return note != null && UiStrings.t("歌词没有时间标签，无法同步").contentEquals(note.getText())
                            && plainRows != null && plainRows.getCount() == 2 && visibleSelected(plainRows) == null;
                } catch (IllegalAccessException inaccessible) { throw new AssertionError(inaccessible); }
            }, "切歌时更新并标出纯文本歌词");
            return "LYRICS_FOLLOW_LOCAL real playback, LRC line, Enhanced LRC word, seek, paused drag recovery and plain-text switch";
        } finally {
            test.runOnMainSync(activity::finish);
        }
    }

    private static ListView lyricRows(Field field, LyricsScreen screen) {
        try { return (ListView) field.get(screen); }
        catch (IllegalAccessException inaccessible) { throw new AssertionError(inaccessible); }
    }

    private static TextView visibleSelected(ListView list) {
        if (list == null) return null;
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (child instanceof TextView row && row.getContentDescription() != null
                    && UiStrings.f("当前歌词 · %1$s", row.getText()).contentEquals(row.getContentDescription())) return row;
        }
        return null;
    }

    private static String selectedText(ListView list) {
        TextView row = visibleSelected(list);
        return row == null ? "" : row.getText().toString();
    }

    private static void dragLyrics(Instrumentation test, ListView list) {
        int[] area = new int[4];
        test.runOnMainSync(() -> {
            list.getLocationOnScreen(area);
            area[2] = list.getWidth();
            area[3] = list.getHeight();
        });
        long start = SystemClock.uptimeMillis();
        float x = area[0] + area[2] * .6f;
        for (int step = 0; step <= 9; step++) {
            float y = area[1] + area[3] * (.87f - .73f * step / 9);
            int action = step == 0 ? MotionEvent.ACTION_DOWN : step == 9 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent touch = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0);
            touch.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            try { test.sendPointerSync(touch); }
            finally { touch.recycle(); }
            SystemClock.sleep(35);
        }
    }

    private static String verifyMediaCard(Instrumentation test, Bundle arguments, PlaybackService player,
                                          MusicLibrary.Track timed, MusicLibrary.Track plain) throws Exception {
        Context context = test.getTargetContext();
        test.runOnMainSync(() -> {
            player.setRepeat(PlaybackService.REPEAT_OFF);
            player.setShuffle(false);
            player.setDiagnosticMediaLyrics(true);
            player.setQueue(Arrays.asList(timed, plain), 0, "", 1, new JSONObject());
        });
        await(test, () -> player.state().playing && cardShows(context, timed, "同步第一句"), "实际媒体卡首句与会话元数据");
        test.runOnMainSync(() -> { player.seekTo(3500); player.playPause(); });
        await(test, () -> player.state().paused && cardShows(context, timed, "同步第二句"), "媒体卡 seek/暂停保留真实句");
        String image = "";
        if ("1".equals(arguments.getString("media_card_capture"))) {
            try {
                statusBar(test, "expand-notifications");
                image = captureMediaCard(test, timed.title, "同步第二句");
            } finally { statusBar(test, "collapse"); }
        }
        test.runOnMainSync(() -> player.setDiagnosticMediaLyrics(false));
        await(test, () -> cardShows(context, timed, ""), "关掉媒体卡歌词恢复艺人原字段及副行");
        test.runOnMainSync(() -> {
            player.setDiagnosticMediaLyrics(true);
            player.playPause();
        });
        await(test, () -> player.state().playing && cardShows(context, timed, "同步第二句"), "重新开启时跟随当前句");
        test.runOnMainSync(player::next);
        await(test, () -> player.state().playing && cardShows(context, plain, ""), "切到无时间轴曲目立即清除媒体卡歌词");
        return "MEDIA_CARD_LYRICS controller=true notification=true first=true seek=true pause=true off=true switch=true" + image;
    }

    private static boolean cardShows(Context context, MusicLibrary.Track track, String expected) {
        for (StatusBarNotification item : context.getSystemService(NotificationManager.class).getActiveNotifications()) {
            if (item.getId() != PlaybackService.NOTIFICATION) continue;
            Bundle notice = item.getNotification().extras;
            android.media.session.MediaSession.Token token = notice.getParcelable(Notification.EXTRA_MEDIA_SESSION);
            if (token == null) return false;
            android.media.session.MediaController controller = new android.media.session.MediaController(context, token);
            android.media.MediaMetadata metadata = controller.getMetadata();
            if (metadata == null || !track.id.equals(metadata.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID))
                    || !track.id.equals(notice.getString(PlaybackService.NOTIFICATION_TRACK_ID))) return false;
            require(track.title.equals(metadata.getString(android.media.MediaMetadata.METADATA_KEY_TITLE))
                    && track.title.contentEquals(notice.getCharSequence(Notification.EXTRA_TITLE))
                    && track.displayArtist().equals(metadata.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST))
                    && track.displayAlbum().equals(metadata.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM)),
                    "MediaController 的标题、艺人、专辑、ID 均保留");
            java.util.List<android.media.session.MediaSession.QueueItem> queue = controller.getQueue();
            if (queue == null || queue.stream().noneMatch(entry -> track.id.equals(entry.getDescription().getMediaId())
                    && track.artist.contentEquals(entry.getDescription().getSubtitle()))) return false;
            String subtitle = metadata.getString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
            if (expected.isEmpty())
                return subtitle == null && (track.displayArtist().isEmpty() || track.displayArtist().contentEquals(notice.getCharSequence(Notification.EXTRA_TEXT)));
            return expected.equals(subtitle) && expected.contentEquals(notice.getCharSequence(Notification.EXTRA_TEXT));
        }
        return false;
    }

    private static String captureInNotificationShade(Instrumentation test, Bundle arguments) throws Exception {
        android.app.Activity host = null;
        int originalOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        boolean opened = false;
        try {
            if ("1".equals(arguments.getString("lyrics_shade_portrait"))) {
                host = test.startActivitySync(new Intent(test.getTargetContext(), MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
                android.app.Activity foreground = host;
                int[] previous = new int[1];
                test.runOnMainSync(() -> {
                    previous[0] = foreground.getRequestedOrientation();
                    foreground.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                });
                originalOrientation = previous[0];
                awaitPortraitDisplay(test, host);
            }
            statusBar(test, "expand-notifications");
            opened = true;
            SystemClock.sleep(650);
            String value = arguments.getString("lyrics_shade_hold_ms", "0");
            long hold = Long.parseLong(value);
            require(hold >= 0 && hold <= 30000, "歌词通知停留参数范围为 0–30000 毫秒");
            Bundle status = new Bundle();
            status.putString("stream", "\nLYRICS_SHADE_READY holdMs=" + hold + " display=" + screenSize(test) + "\n");
            test.sendStatus(0, status);
            if (hold > 0) SystemClock.sleep(hold);
            return captureIndependentNotice(test, "歌词已暂停 · 同步歌词验证", "同步第三句");
        } finally {
            try {
                if (opened) statusBar(test, "collapse");
            } finally {
                if (host != null) {
                    android.app.Activity foreground = host;
                    int restore = originalOrientation;
                    test.runOnMainSync(() -> {
                        foreground.setRequestedOrientation(restore);
                        foreground.finish();
                    });
                    test.waitForIdleSync();
                }
            }
        }
    }

    private static void awaitPortraitDisplay(Instrumentation test, android.app.Activity host) {
        long deadline = SystemClock.elapsedRealtime() + 9000;
        int consecutive = 0;
        String observed = "";
        do {
            String size = screenSize(test);
            String[] dimensions = size.split("x");
            boolean portrait = dimensions.length == 2 && Integer.parseInt(dimensions[1]) > Integer.parseInt(dimensions[0]);
            if (portrait && onMain(test, () -> host.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_PORTRAIT)) {
                consecutive = size.equals(observed) ? consecutive + 1 : 1;
                if (consecutive >= 3) { SystemClock.sleep(400); return; }
            } else consecutive = 0;
            observed = size;
            SystemClock.sleep(160);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("没有确认现场竖屏显示，最后截图尺寸=" + observed);
    }

    private static String screenSize(Instrumentation test) {
        android.graphics.Bitmap frame = test.getUiAutomation().takeScreenshot();
        if (frame == null) return "unavailable";
        try { return frame.getWidth() + "x" + frame.getHeight(); }
        finally { frame.recycle(); }
    }

    private static void noticeDiagnostics(android.view.accessibility.AccessibilityNodeInfo node, StringBuilder report) {
        if (node == null || report.length() > 440) return;
        if (node.isVisibleToUser() && "com.android.systemui".contentEquals(node.getPackageName())) {
            String id = node.getViewIdResourceName();
            CharSequence text = node.getText();
            if (text != null && (text.equals("RLPlayer") || text.toString().contains("同步歌词验证")
                    || text.equals("同步第三句"))) report.append(" 目标文字=").append(text);
            if (id != null && (id.endsWith("/notification_stack_scroller")
                    || id.endsWith("/notification_stack_scroll_layout") || id.endsWith("/notification_panel")
                    || id.endsWith("/notification_shade") || id.endsWith("/qs_frame"))) {
                android.graphics.Rect bounds = new android.graphics.Rect();
                node.getBoundsInScreen(bounds);
                report.append(' ').append(id).append('=').append(bounds.toShortString());
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) noticeDiagnostics(node.getChild(i), report);
    }

    private static String captureIndependentNotice(Instrumentation test, String title, String lyric) throws Exception {
        android.app.UiAutomation automation = test.getUiAutomation();
        android.accessibilityservice.AccessibilityServiceInfo service = automation.getServiceInfo();
        int priorFlags = service.flags;
        service.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        automation.setServiceInfo(service);
        String status = "未找到目标通知";
        StringBuilder diagnostics = new StringBuilder();
        android.graphics.Rect previous = null;
        long previousPixels = 0;
        int stableFrames = 0, scrolls = 0;
        try {
            SystemClock.sleep(600);
            long deadline = SystemClock.elapsedRealtime() + 9000;
            do {
                android.view.accessibility.AccessibilityNodeInfo root = automation.getRootInActiveWindow();
                if (root == null) { SystemClock.sleep(140); continue; }
                android.graphics.Rect heading = visibleBounds(root, title);
                android.graphics.Rect body = visibleBounds(root, lyric);
                status = "标题=" + heading + " 正文=" + body + " 滚动次数=" + scrolls;
                diagnostics.setLength(0);
                noticeDiagnostics(root, diagnostics);
                if (heading == null || body == null) {
                    stableFrames = 0;
                    if (scrolls < 5) {
                        if (!expandNotice(root, title)) scrollNoticeList(automation, root);
                        scrolls++;
                        SystemClock.sleep(400);
                    } else SystemClock.sleep(140);
                    continue;
                }
                int gap = body.top - heading.bottom;
                if (gap < -2 || gap > Math.max(heading.height(), body.height()) * 2) {
                    status += " 文字未处于同一通知的连续两行";
                    stableFrames = 0;
                    SystemClock.sleep(140);
                    continue;
                }
                android.graphics.Bitmap screen = automation.takeScreenshot();
                if (screen == null) { SystemClock.sleep(140); continue; }
                if (screen.getConfig() == android.graphics.Bitmap.Config.HARDWARE) {
                    android.graphics.Bitmap pixels = screen.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
                    screen.recycle();
                    if (pixels == null) break;
                    screen = pixels;
                }
                try {
                    android.graphics.Rect display = new android.graphics.Rect(0, 0, screen.getWidth(), screen.getHeight());
                    if (!display.contains(heading) || !display.contains(body) || !hasTextPixels(screen, heading)
                            || !hasTextPixels(screen, body)) {
                        status += " 文字未完整进入屏幕或没有清晰文字像素";
                        stableFrames = 0;
                        if (scrolls < 5) { scrollNoticeList(automation, root); scrolls++; }
                    } else {
                        android.graphics.Rect crop = new android.graphics.Rect(heading);
                        crop.union(body);
                        crop.inset(-4, -4);
                        crop.intersect(display);
                        long fingerprint = textFingerprint(screen, crop);
                        if (!crop.equals(previous) || fingerprint != previousPixels) {
                            stableFrames = 0;
                            previous = crop;
                            previousPixels = fingerprint;
                        } else if (++stableFrames >= 2) {
                            File output = File.createTempFile("lyrics-notification-", ".png", test.getTargetContext().getCacheDir());
                            android.graphics.Bitmap slice = android.graphics.Bitmap.createBitmap(screen, crop.left,
                                    crop.top, crop.width(), crop.height());
                            try (FileOutputStream file = new FileOutputStream(output)) {
                                require(slice.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, file), "写入独立歌词通知裁切图");
                            } finally { if (slice != screen) slice.recycle(); }
                            return "\nLYRICS_CAPTURE notification=" + output.getAbsolutePath() + " bounds=" + crop.toShortString();
                        }
                    }
                } finally { screen.recycle(); }
                SystemClock.sleep(160);
            } while (SystemClock.elapsedRealtime() < deadline);
        } finally {
            service.flags = priorFlags;
            automation.setServiceInfo(service);
        }
        return "\nLYRICS_CAPTURE notification=unavailable display=" + screenSize(test) + " " + status + diagnostics;
    }

    private static boolean expandNotice(android.view.accessibility.AccessibilityNodeInfo root, String title) {
        android.view.accessibility.AccessibilityNodeInfo row = findVisibleSystemText(root, title);
        for (int depth = 0; row != null && depth < 5; depth++, row = row.getParent()) {
            if (row.getActionList().contains(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND)
                    && row.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_EXPAND)) return true;
        }
        return false;
    }

    private static boolean scrollNoticeList(android.app.UiAutomation automation,
                                            android.view.accessibility.AccessibilityNodeInfo node) {
        String id = node.getViewIdResourceName();
        if (node.isVisibleToUser() && id != null && (id.endsWith(":id/notification_stack_scroller")
                || id.endsWith(":id/notification_stack_scroll_layout"))) {
            if (node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true;
            android.graphics.Rect target = new android.graphics.Rect();
            node.getBoundsInScreen(target);
            if (target.height() < 72 || target.width() < 40) return false;
            long start = SystemClock.uptimeMillis();
            int begin = target.bottom - target.height() / 6, end = target.top + target.height() / 4;
            for (int step = 0; step <= 10; step++) {
                int action = step == 0 ? android.view.MotionEvent.ACTION_DOWN
                        : step == 10 ? android.view.MotionEvent.ACTION_UP : android.view.MotionEvent.ACTION_MOVE;
                android.view.MotionEvent event = android.view.MotionEvent.obtain(start, SystemClock.uptimeMillis(),
                        action, target.centerX(), begin + (end - begin) * step / 10f, 0);
                event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                try { automation.injectInputEvent(event, true); }
                finally { event.recycle(); }
                SystemClock.sleep(18);
            }
            return true;
        }
        for (int index = 0; index < node.getChildCount(); index++) {
            android.view.accessibility.AccessibilityNodeInfo child = node.getChild(index);
            if (child != null && scrollNoticeList(automation, child)) return true;
        }
        return false;
    }

    private static boolean hasTextPixels(android.graphics.Bitmap image, android.graphics.Rect rect) {
        int left = rect.left, right = Math.min(rect.right, left + Math.max(rect.width() / 2, rect.height() * 4));
        int background = luminance(image.getPixel(right - 1, rect.top));
        int ink = 0;
        for (int y = rect.top + 1; y < rect.bottom - 1; y += 2) {
            for (int x = left + 1; x < right - 1; x += 2) {
                if (Math.abs(luminance(image.getPixel(x, y)) - background) > 52) ink++;
            }
        }
        return ink >= Math.max(8, rect.height() / 2);
    }

    private static int luminance(int color) {
        return (android.graphics.Color.red(color) * 3 + android.graphics.Color.green(color) * 6
                + android.graphics.Color.blue(color)) / 10;
    }

    private static long textFingerprint(android.graphics.Bitmap screen, android.graphics.Rect rect) {
        long value = 1;
        for (int y = rect.top; y < rect.bottom; y += 4)
            for (int x = rect.left; x < rect.right; x += 4) value = value * 31 + screen.getPixel(x, y);
        return value;
    }

    private static String captureMediaCard(Instrumentation test, String title, String lyric) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 3000;
        do {
            android.view.accessibility.AccessibilityNodeInfo root = test.getUiAutomation().getRootInActiveWindow();
            if (root != null) {
                android.graphics.Rect titleRect = visibleBounds(root, title);
                android.graphics.Rect lyricRect = visibleBounds(root, lyric);
                if (titleRect != null && lyricRect != null && Math.abs(titleRect.centerY() - lyricRect.centerY()) < 180) {
                    // Keep only the two visible lines of the target card, never the surrounding notification shade.
                    titleRect.union(lyricRect);
                    android.graphics.Bitmap screen = test.getUiAutomation().takeScreenshot();
                    if (screen == null) break;
                    try {
                        if (!titleRect.intersect(0, 0, screen.getWidth(), screen.getHeight()) || titleRect.isEmpty()) break;
                        android.graphics.Bitmap slice = android.graphics.Bitmap.createBitmap(screen, titleRect.left, titleRect.top,
                                titleRect.width(), titleRect.height());
                        File output = File.createTempFile("lyrics-system-media-card-", ".png", test.getTargetContext().getCacheDir());
                        try (FileOutputStream file = new FileOutputStream(output)) {
                            require(slice.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, file), "写入媒体卡裁切图");
                        } finally { if (slice != screen) slice.recycle(); }
                        return "\nMEDIA_CARD_CAPTURE=" + output.getAbsolutePath();
                    } finally { screen.recycle(); }
                }
            }
            SystemClock.sleep(120);
        } while (SystemClock.elapsedRealtime() < deadline);
        return "\nMEDIA_CARD_CAPTURE=unavailable:系统未公开显示两行独立可裁切的媒体卡文字";
    }

    private static android.graphics.Rect visibleBounds(android.view.accessibility.AccessibilityNodeInfo root, String text) {
        android.view.accessibility.AccessibilityNodeInfo item = findVisibleSystemText(root, text);
        if (item == null) return null;
        android.graphics.Rect bounds = new android.graphics.Rect();
        item.getBoundsInScreen(bounds);
        return bounds;
    }

    private static android.view.accessibility.AccessibilityNodeInfo findVisibleSystemText(
            android.view.accessibility.AccessibilityNodeInfo node, String text) {
        if (node == null) return null;
        if (node.isVisibleToUser() && text.contentEquals(node.getText() == null ? "" : node.getText())
                && "com.android.systemui".contentEquals(node.getPackageName() == null ? "" : node.getPackageName())) {
            android.graphics.Rect bounds = new android.graphics.Rect();
            node.getBoundsInScreen(bounds);
            if (!bounds.isEmpty()) return node;
        }
        for (int index = 0; index < node.getChildCount(); index++) {
            android.view.accessibility.AccessibilityNodeInfo match = findVisibleSystemText(node.getChild(index), text);
            if (match != null) return match;
        }
        return null;
    }

    private static String capture(Instrumentation test, String stage) throws Exception {
        SystemClock.sleep(225);
        android.graphics.Bitmap image = test.getUiAutomation().takeScreenshot();
        require(image != null && image.getWidth() > 0 && image.getHeight() > 0, "已捕获真实屏幕图像");
        File output = File.createTempFile("lyrics-" + stage + "-", ".png", test.getTargetContext().getCacheDir());
        try (FileOutputStream file = new FileOutputStream(output)) {
            require(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, file), "写入歌词截图");
        } finally { image.recycle(); }
        return "\nLYRICS_CAPTURE " + stage + "=" + output.getAbsolutePath();
    }

    private static void statusBar(Instrumentation test, String operation) throws Exception {
        android.os.ParcelFileDescriptor command = test.getUiAutomation().executeShellCommand("cmd statusbar " + operation);
        try (java.io.InputStream result = new android.os.ParcelFileDescriptor.AutoCloseInputStream(command)) {
            byte[] read = new byte[128];
            while (result.read(read) != -1) { /* Await completion; the device configuration is not modified. */ }
        }
    }

    private static boolean surfaces(Context context, PlaybackLyrics presenter, Field overlayLine, boolean overlay,
                                    boolean notification, String text, boolean pause) {
        TextView row = overlayText(presenter, overlayLine);
        if (overlay && !pause ? row == null || !row.isShown() || !text.equals(row.getText().toString()) : row != null) return false;
        Bundle notice = notice(context);
        if (!notification) return notice == null;
        return notice != null && text.equals(notice.getCharSequence(Notification.EXTRA_TEXT))
                && notice.getCharSequence(Notification.EXTRA_TITLE).toString().startsWith(pause ? "歌词已暂停" : "同步歌词");
    }

    private static TextView overlayText(PlaybackLyrics presenter, Field field) {
        try { return (TextView) field.get(presenter); }
        catch (IllegalAccessException issue) { throw new AssertionError(issue); }
    }

    private static Bundle notice(Context context) {
        for (StatusBarNotification item : context.getSystemService(NotificationManager.class).getActiveNotifications()) {
            if (item.getId() == NOTICE) return item.getNotification().extras;
        }
        return null;
    }

    private static byte[] silentWave() {
        int size = 44100 * 10 * 2;
        ByteBuffer bytes = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + size)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(44100).putInt(88200).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(size);
        return bytes.array();
    }

    private static void write(AtomicFile file, String text) throws Exception {
        FileOutputStream out = file.startWrite();
        try { out.write(text.getBytes(StandardCharsets.UTF_8)); file.finishWrite(out); }
        catch (Exception failure) { file.failWrite(out); throw failure; }
    }

    private static void await(Instrumentation test, BooleanSupplier condition, String label) {
        long until = SystemClock.elapsedRealtime() + 8000;
        while (SystemClock.elapsedRealtime() < until) {
            if (onMain(test, condition)) return;
            SystemClock.sleep(75);
        }
        throw new AssertionError(label);
    }

    private static boolean onMain(Instrumentation test, BooleanSupplier condition) {
        boolean[] value = new boolean[1];
        test.runOnMainSync(() -> value[0] = condition.getAsBoolean());
        return value[0];
    }

    private static void require(boolean ok, String text) { if (!ok) throw new AssertionError(text); }
}
