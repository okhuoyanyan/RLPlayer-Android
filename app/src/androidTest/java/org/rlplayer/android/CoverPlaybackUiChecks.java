package org.rlplayer.android;

import android.app.Dialog;
import android.app.Instrumentation;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

final class CoverPlaybackUiChecks {
    static String library(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        var tfDocuments = new HashSet<String>();
        for (Uri uri : TfReadChecks.authorizedWaves(context))
            tfDocuments.add(uri.getAuthority() + "/" + DocumentsContract.getDocumentId(uri));
        Bitmap placeholder = BitmapFactory.decodeResource(context.getResources(), R.drawable.rl_vinyl_fallback);
        require(placeholder != null && !tfDocuments.isEmpty(), "缺少占位图或 TF 授权");
        MainActivity activity = (MainActivity)test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try {
            View root = activity.getWindow().getDecorView();
            View library = await(test, () -> described(root, "曲库"), "曲库");
            test.runOnMainSync(library::performClick);
            View songs = await(test, () -> labeled(root, "歌曲"), "歌曲标签");
            test.runOnMainSync(songs::performClick);
            await(test, () -> songList(root), "曲库歌曲列表");
            int count = query(test, () -> songList(root).getCount());
            int trueCovers = 0, placeholders = 0, tfTracks = 0;
            var names = new ArrayList<String>();
            for (int index = 0; index < count; ++index) {
                int position = index;
                MusicLibrary.Track track = query(test, () -> {
                    ListView list = songList(root);
                    list.setSelectionFromTop(position, 0);
                    return (MusicLibrary.Track)list.getItemAtPosition(position);
                });
                boolean tf = DocumentsContract.isDocumentUri(context, track.uri) &&
                        tfDocuments.contains(track.uri.getAuthority() + "/" + DocumentsContract.getDocumentId(track.uri));
                if (tf) ++tfTracks;
                Uri coverUri = MetadataRepository.get(context).cover(track);
                Bitmap expected = coverUri == null ? placeholder : CoverBitmap.read(context.getContentResolver(), coverUri, 800);
                require(expected != null, "真实封面不可解码: " + track.sourceName);
                try {
                    capture(test, context, () -> {
                        ListView list = songList(root);
                        if (list == null || position < list.getFirstVisiblePosition() || position > list.getLastVisiblePosition())
                            return null;
                        MusicLibrary.Track shown = (MusicLibrary.Track)list.getItemAtPosition(position);
                        if (!shown.id.equals(track.id)) return null;
                        View row = list.getChildAt(position - list.getFirstVisiblePosition());
                        return row == null ? null : cover(row, expected, "专辑封面 · ", true);
                    }, track.sourceName, false);
                } finally {
                    if (expected != placeholder) expected.recycle();
                }
                if (coverUri == null) ++placeholders;
                else ++trueCovers;
                names.add((tf ? "TF " : "") + (coverUri == null ? "placeholder " : "cover ") + track.sourceName);
            }
            require(tfTracks > 0 && count == trueCovers + placeholders, "没有校验全部曲库歌曲");
            return "COVER_LIBRARY_PASS tracks=" + count + " tfTracks=" + tfTracks + " trueCovers=" + trueCovers
                    + " placeholders=" + placeholders + "\nCOVER_LIBRARY_NAMES=" + String.join(" | ", names);
        } finally {
            test.runOnMainSync(activity::finish);
            test.waitForIdleSync();
            placeholder.recycle();
        }
    }

    static String run(Instrumentation test, String fileNeedle) throws Exception {
        Context context = test.getTargetContext();
        MusicLibrary.Track target = target(context, fileNeedle);
        MetadataRepository repository = MetadataRepository.get(context);
        boolean cachedBeforePlay = repository.cover(target) != null;
        require(cachedBeforePlay || MetadataRepository.canLookupCover(target),
                "曲库没有可用封面，且当前标签无法匹配来源: " + target.sourceName);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<PlaybackService> connected = new AtomicReference<>();
        ServiceConnection binding = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                connected.set(((PlaybackService.LocalBinder)binder).service());
                ready.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { connected.set(null); }
        };
        boolean bound = false, diagnostic = false;
        MainActivity opened = null;
        PlaybackService.State original = null;
        Bitmap ownedReference = null;
        try {
            bound = context.bindService(PlaybackService.intent(context), binding, Context.BIND_AUTO_CREATE);
            require(bound && ready.await(8, TimeUnit.SECONDS), "连接播放服务");
            PlaybackService service = connected.get();
            original = query(test, service::state);
            isolation.begin(test, service);
            diagnostic = true;
            JSONObject quiet = new JSONObject().put("volumeDb", -54.0);
            test.runOnMainSync(() -> {
                service.setQueue(Collections.emptyList(), 0, "", 1, quiet);
                service.setShuffle(false);
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.enqueue(target);
            });
            opened = (MainActivity)test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity activity = opened;
            View root = activity.getWindow().getDecorView();
            // Choose the prepared TF selection through the listening card's
            // playback and expansion actions. Only the diagnostic PCM gets gain.
            View play = await(test, () -> {
                View current = described(root, "展开正在播放");
                return current == null ? null : described((View)current.getParent(), "播放");
            }, "聆听卡片播放按钮");
            test.runOnMainSync(() -> {
                // Connecting the activity loads the user's listening preset. Set
                // the diagnostic gain after that callback and before the click.
                service.setProcessing("", 1, quiet);
                require(play.performClick(), "聆听卡片播放按钮未响应");
            });
            PlaybackService.State audible = await(test, () -> {
                PlaybackService.State state = service.state();
                require(state.error.isEmpty(), state.error);
                return state.track != null && state.track.id.equals(target.id) && state.monitorRate > 0
                        && state.presentedFrames >= state.monitorRate * 2L && state.playing
                        ? state : null;
            }, "真实 TF 音频已播出至少两秒");

            Uri result = await(test, () -> repository.cover(target), cachedBeforePlay
                    ? "已缓存封面" : "正常播放触发的自动封面查询（需开启自动联网补图）");
            ownedReference = CoverBitmap.read(context.getContentResolver(), result, 800);
            require(ownedReference != null, "封面缓存解析失败");
            Bitmap expected = ownedReference;
            await(test, () -> {
                View playingCard = described(root, "展开正在播放");
                return playingCard == null ? null : cover(playingCard, expected, null, false);
            }, "聆听卡片真实封面");
            test.runOnMainSync(() -> activity.navigate(MainActivity.LIBRARY));
            await(test, () -> {
                View mini = described(root, "展开正在播放");
                return mini == null ? null : cover(mini, expected, null, false);
            }, "迷你播放条真实封面");

            MediaSession session = value(service, "mediaSession", MediaSession.class);
            MediaController controller = new MediaController(context, session.getSessionToken());
            await(test, () -> {
                MediaMetadata data = controller.getMetadata();
                return data != null && target.id.equals(data.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
                        && target.displayArtist().equals(data.getString(MediaMetadata.METADATA_KEY_ARTIST))
                        && target.displayAlbum().equals(data.getString(MediaMetadata.METADATA_KEY_ALBUM))
                        && matches(expected, data.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)) ? Boolean.TRUE : null;
            }, "媒体会话位图");
            boolean postedArtwork = notificationArtwork(context, session, target, expected);

            View expand = await(test, () -> described(root, "展开正在播放"), "展开播放页");
            test.runOnMainSync(expand::performClick);
            Supplier<ImageView> nowCover = () -> cover(root, expected, "专辑封面 · 查看曲目资料", false);
            String playing = capture(test, context, nowCover, "now");
            View lyrics = await(test, () -> described(root, "歌词"), "歌词按钮");
            test.runOnMainSync(lyrics::performClick);
            LyricsScreen screen = value(activity, "lyrics", LyricsScreen.class);
            Dialog dialog = await(test, () -> {
                Dialog shown = value(screen, "dialog", Dialog.class);
                return shown != null && shown.isShowing() ? shown : null;
            }, "歌词页已显示");
            String lyric = capture(test, context,
                    () -> cover(dialog.getWindow().getDecorView(), expected, "专辑封面 · ", true), "lyrics");
            return "COVER_PLAYBACK_PASS file=" + target.sourceName + " title=" + target.title + " presentedFrames=" + audible.presentedFrames
                    + "\nCOVER_ORIGIN=" + (cachedBeforePlay ? "already_cached" : "production_auto_lookup")
                    + "\nCOVER_MEDIA_SESSION=bitmap verified; notificationIcon=" + (postedArtwork ? "verified" : "not exposed")
                    + "\nCOVER_NOW=" + playing + "\nCOVER_LYRICS=" + lyric;
        } finally {
            try {
                if (diagnostic && connected.get() != null) isolation.restoreBeforeUnbind(test, connected.get());
            } finally {
                try {
                    if (opened != null) {
                        MainActivity activity = opened;
                        test.runOnMainSync(activity::finish);
                    }
                    test.waitForIdleSync();
                    if (diagnostic) isolation.saveAndVerify();
                    PlaybackService player = connected.get();
                    PlaybackService.State previous = original;
                    if (diagnostic && player != null && previous != null && previous.playing && previous.track != null) {
                        query(test, () -> {
                            PlaybackService.State restored = player.state();
                            require(restored.track != null && restored.track.id.equals(previous.track.id), "原先播放的曲目未恢复");
                            player.seekTo(previous.positionMs);
                            player.playPause();
                            return Boolean.TRUE;
                        });
                    }
                } finally {
                    if (bound) context.unbindService(binding);
                    if (ownedReference != null) ownedReference.recycle();
                }
            }
        }
    }

    private static boolean notificationArtwork(Context context, MediaSession session, MusicLibrary.Track target, Bitmap expected) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        boolean visible = false;
        String detail = "";
        long end = SystemClock.uptimeMillis() + 3500;
        do {
            for (var alert : notifications.getActiveNotifications()) {
                var notification = alert.getNotification();
                MediaSession.Token token = notification.extras.getParcelable(android.app.Notification.EXTRA_MEDIA_SESSION);
                if (alert.getId() != PlaybackService.NOTIFICATION || !session.getSessionToken().equals(token)) continue;
                visible = true;
                String trackId = notification.extras.getString(PlaybackService.NOTIFICATION_TRACK_ID);
                CharSequence title = notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE);
                detail = "publishedTrack=" + trackId + " title=" + title;
                if (!target.id.equals(trackId) || !target.title.contentEquals(title == null ? "" : title)) continue;
                CharSequence artist = notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT);
                if (!target.displayArtist().isEmpty() && !target.displayArtist().contentEquals(artist == null ? "" : artist)) continue;
                var icon = notification.getLargeIcon();
                var extra = notification.extras.getParcelable(android.app.Notification.EXTRA_LARGE_ICON);
                if (icon == null && extra instanceof android.graphics.drawable.Icon) icon = (android.graphics.drawable.Icon)extra;
                var art = icon == null ? null : icon.loadDrawable(context);
                Bitmap actual = art instanceof BitmapDrawable ? ((BitmapDrawable)art).getBitmap()
                        : extra instanceof Bitmap ? (Bitmap)extra : null;
                if (actual == null) { detail += " icon=" + art + " extra=" + (extra == null ? "null" : extra.getClass()); continue; }
                Bitmap reference = Bitmap.createScaledBitmap(expected, actual.getWidth(), actual.getHeight(), true);
                try {
                    double error = Math.min(bitmapError(expected, actual), bitmapError(reference, actual));
                    detail += " size=" + actual.getWidth() + "x" + actual.getHeight() + " meanRgbError=" + error;
                    if (error < 12.0) return true;
                } finally {
                    if (reference != expected) reference.recycle();
                }
            }
            SystemClock.sleep(80);
        } while (SystemClock.uptimeMillis() < end);
        require(!visible, "已发布媒体通知的实际图标不同: " + detail);
        return false;
    }

    private static MusicLibrary.Track target(Context context, String needle) {
        String search = (needle == null || needle.isBlank() ? "kanon" : needle).toLowerCase(Locale.ROOT);
        var tracks = MusicLibrary.get(context).tracks();
        for (Uri uri : TfReadChecks.authorizedWaves(context)) {
            String document = DocumentsContract.getDocumentId(uri);
            for (MusicLibrary.Track track : tracks) {
                if (!uri.getAuthority().equals(track.uri.getAuthority()) || !DocumentsContract.isDocumentUri(context, track.uri)
                        || !document.equals(DocumentsContract.getDocumentId(track.uri))) continue;
                if (track.sourceName.toLowerCase(Locale.ROOT).contains(search)
                        || TfReadChecks.documentName(uri).toLowerCase(Locale.ROOT).contains(search)) return track;
            }
        }
        throw new AssertionError("找不到已授权 TF 曲目: " + search);
    }

    private static String capture(Instrumentation test, Context context, Supplier<ImageView> finder, String page) throws Exception {
        return capture(test, context, finder, page, true);
    }

    private static String capture(Instrumentation test, Context context, Supplier<ImageView> finder, String page,
                                  boolean saveScreenshot) throws Exception {
        await(test, finder, page + " 真实封面 ImageView");
        for (int attempt = 0; attempt < 20; ++attempt) {
            test.waitForIdleSync();
            Snapshot region = query(test, () -> {
                ImageView image = finder.get();
                if (image == null) return null;
                int[] origin = new int[2];
                image.getLocationOnScreen(origin);
                if (image.getWidth() <= 0 || image.getHeight() <= 0) return null;
                Bitmap layer = Bitmap.createBitmap(image.getWidth(), image.getHeight(), Bitmap.Config.ARGB_8888);
                image.draw(new Canvas(layer));
                Rect bounds = new Rect(origin[0], origin[1], origin[0] + layer.getWidth(), origin[1] + layer.getHeight());
                return new Snapshot(bounds, layer);
            });
            Bitmap screenshot = test.getUiAutomation().takeScreenshot();
            try {
                if (region == null || screenshot == null || !screenMatches(screenshot, region)) {
                    SystemClock.sleep(120);
                    continue;
                }
                if (!saveScreenshot) return region.bounds.toShortString();
                File out = File.createTempFile("cover-" + page + "-", ".png", context.getCacheDir());
                try (FileOutputStream file = new FileOutputStream(out)) {
                    require(screenshot.compress(Bitmap.CompressFormat.PNG, 100, file), "写入截图");
                }
                return out + " rect=" + region.bounds.toShortString();
            } finally {
                if (region != null) region.layer.recycle();
                if (screenshot != null) screenshot.recycle();
            }
        }
        throw new AssertionError(page + " 截图中的可见像素与已验证封面不同");
    }

    private static boolean screenMatches(Bitmap screen, Snapshot region) {
        Rect rect = region.bounds;
        if (!new Rect(0, 0, screen.getWidth(), screen.getHeight()).contains(rect)) return false;
        int sum = 0, n = 0;
        for (int y = 2; y < 9; ++y) for (int x = 2; x < 9; ++x) {
            int dx = (rect.width() - 1) * x / 10, dy = (rect.height() - 1) * y / 10;
            sum += distance(screen.getPixel(rect.left + dx, rect.top + dy), region.layer.getPixel(dx, dy));
            ++n;
        }
        return sum < n * 3 * 20;
    }

    private static boolean matches(Bitmap base, Bitmap art) {
        if (art == null || art.isRecycled()) return false;
        return bitmapError(base, art) < 12.0;
    }

    private static double bitmapError(Bitmap base, Bitmap art) {
        if (art == base) return 0;
        Bitmap a = Bitmap.createScaledBitmap(base, 24, 24, true);
        Bitmap b = Bitmap.createScaledBitmap(art, 24, 24, true);
        try {
            int sum = 0;
            for (int y = 0; y < 24; ++y) for (int x = 0; x < 24; ++x) sum += distance(a.getPixel(x, y), b.getPixel(x, y));
            return sum / (24.0 * 24 * 3);
        } finally {
            if (a != base) a.recycle();
            if (b != art) b.recycle();
        }
    }

    private static int distance(int a, int b) {
        return Math.abs((a >> 16 & 255) - (b >> 16 & 255))
                + Math.abs((a >> 8 & 255) - (b >> 8 & 255)) + Math.abs((a & 255) - (b & 255));
    }

    private static ImageView cover(View root, Bitmap expected, String label, boolean prefix) {
        if (root instanceof ImageView && root.isShown() && root.getAlpha() > .9f
                && root.getWidth() > 0 && root.getHeight() > 0) {
            ImageView image = (ImageView)root;
            String description = String.valueOf(image.getContentDescription());
            if ((label == null || (prefix ? description.startsWith(label) : description.equals(label)))
                    && image.getDrawable() instanceof BitmapDrawable
                    && matches(expected, ((BitmapDrawable)image.getDrawable()).getBitmap())) return image;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)root;
            for (int i = 0; i < group.getChildCount(); ++i) {
                ImageView found = cover(group.getChildAt(i), expected, label, prefix);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View described(View root, String description) {
        if (description.contentEquals(root.getContentDescription() == null ? "" : root.getContentDescription())
                && root.isShown()) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)root;
            for (int i = 0; i < group.getChildCount(); ++i) {
                View found = described(group.getChildAt(i), description);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View labeled(View root, String label) {
        if (root instanceof TextView && root.isShown() && label.contentEquals(((TextView)root).getText())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)root;
            for (int i = 0; i < group.getChildCount(); ++i) {
                View found = labeled(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static ListView songList(View root) {
        if (root instanceof ListView && root.isShown()) {
            ListView list = (ListView)root;
            if (list.getCount() > 0 && list.getItemAtPosition(0) instanceof MusicLibrary.Track) return list;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)root;
            for (int i = 0; i < group.getChildCount(); ++i) {
                ListView found = songList(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static <T> T value(Object receiver, String name, Class<T> type) {
        try {
            Field field = receiver.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return type.cast(field.get(receiver));
        } catch (ReflectiveOperationException problem) {
            throw new AssertionError(name, problem);
        }
    }

    private static <T> T query(Instrumentation test, Supplier<T> query) {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { value.set(query.get()); }
            catch (RuntimeException | AssertionError error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError(failure.get());
        return value.get();
    }

    private static <T> T await(Instrumentation test, Supplier<T> query, String label) {
        long end = SystemClock.uptimeMillis() + 20_000;
        do {
            T found = query(test, query);
            if (found != null) return found;
            SystemClock.sleep(80);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("等待超时: " + label);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Snapshot {
        final Rect bounds;
        final Bitmap layer;
        Snapshot(Rect bounds, Bitmap layer) { this.bounds = bounds; this.layer = layer; }
    }
}
