package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

final class LocalArtworkUiChecks {
    private static final String FIRST = "同步歌词", SECOND = "纯文本歌词", ARTIST = "我的最爱";
    private static final String ALBUM = "RLPlayer QA · Local album";
    private static final String SINGLE_A = "11111111-1111-1111-1111-111111111111";
    private static final String SINGLE_B = "22222222-2222-2222-2222-222222222222";
    private static final int RED = 0xffb62b35, BLUE = 0xff3459ce, GREEN = 0xff16964d, GOLD = 0xffcb9b29;

    static String run(Instrumentation test, boolean artwork) throws Exception {
        Context context = test.getTargetContext();
        MusicLibrary library = MusicLibrary.get(context);
        Field singleton = field(MetadataRepository.class, "instance");
        MetadataRepository original = MetadataRepository.get(context);
        Field locale = field(UiStrings.class, "current");
        String privateName = "album-ui-" + UUID.randomUUID();
        File directory = new File(context.getCacheDir(), privateName + "-audio");
        require(directory.mkdir(), "Create private audio directory");
        File one = new File(directory, "one.wav"), two = new File(directory, "two.wav");
        String[] ids = {privateName + "-1", privateName + "-2"};
        Mock provider = new Mock();
        MetadataRepository repo = new MetadataRepository(context, new MetadataProvider(provider::read), privateName);
        MainActivity activity = null;
        Object language = null;
        try {
            CastFormatChecks.writeSource(one);
            CastFormatChecks.writeSource(two);
            writeLibrary(context, new File[]{one, two}, ids, true);
            MusicLibrary.Track first = library.trackById(ids[0]), second = library.trackById(ids[1]);
            require(first != null && second != null && library.albumTracks(first).size() == 2, "Load two tracks from the real album");
            var single = lookup(repo, first, false);
            require(MetadataProvider.CAA.equals(single.coverSource) && coverColor(single.cover) == RED,
                    "Single lookup yields the first verified single");
            singleton.set(null, repo);
            activity = (MainActivity)test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity window = activity;
            await(() -> StudioListenChecks.activityIsBound(test, window) ? window : null, "App bound to playback service");
            language = locale.get(null);
            Object english = englishCatalog(context, language);
            test.runOnMainSync(() -> {
                try { locale.set(null, english); }
                catch (IllegalAccessException failure) { throw new AssertionError(failure); }
                require(!window.remoteMode(), "The fixture needs the local library");
                window.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                window.navigate(MainActivity.LIBRARY);
            });
            View root = window.getWindow().getDecorView();
            GridView grid = await(() -> main(test, () -> find(root, GridView.class, null)), "Album grid");
            selectAlbum(test, grid, first.id, false);
            return artwork ? covers(test, root, grid, repo, provider, first, second)
                    : labels(test, window, grid, repo, provider, first);
        } finally {
            try {
                if (activity != null) {
                    test.runOnMainSync(activity::finish);
                    test.waitForIdleSync();
                }
            } finally {
                singleton.set(null, original);
                if (language != null) locale.set(null, language);
                for (String name : new String[]{"work", "covers", "coverOptions", "coverEdits", "artists"}) {
                    ThreadPoolExecutor worker = (ThreadPoolExecutor)field(MetadataRepository.class, name).get(repo);
                    worker.shutdownNow();
                    require(worker.awaitTermination(4, TimeUnit.SECONDS), "Close private metadata worker");
                }
                writeLibrary(context, new File[]{one, two}, ids, false);
                erase(directory);
                erase(new File(context.getCacheDir(), privateName));
                erase(new File(context.getFilesDir(), privateName + "-choices"));
                erase(new File(context.getFilesDir(), privateName + "-covers"));
                context.deleteSharedPreferences(privateName);
                context.deleteSharedPreferences(privateName + "-choices");
                context.deleteSharedPreferences(privateName + "-covers");
            }
        }
    }

    private static String covers(Instrumentation test, View root, GridView grid, MetadataRepository repo, Mock provider,
                                 MusicLibrary.Track first, MusicLibrary.Track second) throws Exception {
        Uri single = repo.cover(first);
        String description = UiStrings.f("专辑封面 · %1$s", ALBUM);
        ImageView gridImage = await(() -> main(test, () -> find(grid, ImageView.class, description)), "Real album tile");
        lookup(repo, second, false);
        boolean gridUpdates = waitUntil(() -> main(test, () -> shown(gridImage, GREEN)));
        selectAlbum(test, grid, first.id, true);
        ImageView header = await(() -> main(test, () -> {
            ImageView image = find(root, ImageView.class, description);
            return shown(image, GREEN) ? image : null;
        }), "Album detail shows the existing album cover");
        provider.album = png(GOLD);
        lookup(repo, second, true);
        boolean headerUpdates = waitUntil(() -> main(test, () -> shown(header, GOLD)));
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("继承封面"));
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("继承专辑封面？")) ? Boolean.TRUE : null, "Confirm album inheritance");
        Uri earlier = repo.cover(first);
        require(single.equals(earlier), "Track keeps the single until inheritance is confirmed");
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("确认"));
        await(() -> {
            Uri inherited = repo.cover(first);
            return inherited != null && !earlier.equals(inherited) && inherited.equals(repo.cover(second))
                    && coverColor(inherited) == GOLD ? inherited : null;
        }, "Both tracks inherit one album cover");
        require(gridUpdates && headerUpdates, "Album art must repaint in place on arrival and same-URI replacement"
                + " (grid=" + gridUpdates + ", detail=" + headerUpdates + ")");
        return "ALBUM_ARTWORK_UI_PASS grid green, detail changed from green to gold, two tracks inherited";
    }

    private static String labels(Instrumentation test, MainActivity window, GridView grid, MetadataRepository repo,
                                 Mock provider, MusicLibrary.Track first) throws Exception {
        selectAlbum(test, grid, first.id, true);
        String trackActions = UiStrings.f("曲目选项 · %1$s", FIRST);
        ExperienceUiChecks.selectSheetOption(test, trackActions);
        selectTrackMenuOption(test, UiStrings.t("曲目信息"));
        await(() -> ExperienceUiChecks.has(test, "Track information") && ExperienceUiChecks.has(test, FIRST)
                && ExperienceUiChecks.has(test, ARTIST) ? Boolean.TRUE : null,
                "English track information preserves the exact Chinese title and artist");
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("更多"));
        provider.delayBlue = true;
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("更换本曲封面"));
        try {
            require(provider.waitingForBlue.await(8, TimeUnit.SECONDS), "The alternate thumbnail is requested asynchronously");
            test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN);
            focusChoice(test, window, UiStrings.t("恢复自动封面"));
        } finally {
            provider.releaseBlue.countDown();
        }
        String candidate = pictureChoice(test, window, BLUE);
        require(focusedChoice(test, window, UiStrings.t("恢复自动封面")),
                "Focus survives asynchronous options being added to the sheet");
        noSupplier(window, test);
        moveToChoice(test, window, candidate);
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER);
        await(() -> {
            Uri cover = repo.cover(first);
            return cover != null && cover.getPath().contains("-choices/") && coverColor(cover) == BLUE ? cover : null;
        }, "Second displayed cover option persisted");
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("关闭"));
        ExperienceUiChecks.selectSheetOption(test, trackActions);
        selectTrackMenuOption(test, UiStrings.t("歌词"));
        require(!ExperienceUiChecks.contains(test, "LRCLIB"), "Lyrics display doesn't identify its provider");
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("选择歌词"));
        String lyricChoice = UiStrings.f("歌词 %1$d", 2);
        scrollToOption(test, window, lyricChoice);
        noSupplier(window, test);
        require(ExperienceUiChecks.contains(test, "我的最爱 · alternate"),
                "Actual English lyrics chooser leaves Chinese lyrics untouched");
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN);
        focusChoice(test, window, lyricChoice);
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER);
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("使用这版歌词")) ? Boolean.TRUE : null,
                "Keyboard opens the preview");
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        await(() -> focusedChoice(test, window, lyricChoice) ? Boolean.TRUE : null,
                "Back returns keyboard focus to the same lyric choice");
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER);
        await(() -> ExperienceUiChecks.contains(test, "我的最爱 · alternate") ? Boolean.TRUE : null,
                "Lyric preview preserves the exact text");
        require(!ExperienceUiChecks.contains(test, "LRCLIB") && !ExperienceUiChecks.contains(test, "网易云音乐"),
                "Lyric preview does not identify suppliers");
        await(() -> main(test, () -> {
            PlayerSheet preview = mediaSheet(window, "lyricPreview");
            View use = preview == null ? null : preview.body.findViewWithTag("option:" + UiStrings.t("使用这版歌词"));
            return use != null && use.requestFocus() ? Boolean.TRUE : null;
        }), "The preview confirmation is keyboard-focusable");
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER);
        await(() -> {
            LocalLyrics selected = repo.cachedTrack(first).lyrics;
            return selected != null && selected.lines.stream().anyMatch(line -> line.text.contains("我的最爱 · alternate"))
                    ? Boolean.TRUE : null;
        }, "Selected provider-neutral lyrics are saved");
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("选择歌词")) ? Boolean.TRUE : null,
                "Saving returns to the actual inline lyrics entry");
        return "LOCAL_MEDIA_LOCALE_UI_PASS supplier-free choices, delayed thumbnail preserves keyboard focus, D-pad cover save, lyric preview Back restores focus, saved lyrics";
    }

    private static void selectTrackMenuOption(Instrumentation test, String label) throws Exception {
        await(() -> {
            AccessibilityNodeInfo root = test.getUiAutomation().getRootInActiveWindow();
            AccessibilityNodeInfo menu = trackMenu(root);
            if (menu == null) return null;
            if (menu.findAccessibilityNodeInfosByText(label).stream().anyMatch(row ->
                    row.isVisibleToUser() && label.contentEquals(row.getText() == null ? "" : row.getText())))
                return Boolean.TRUE;
            menu.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            return null;
        }, "Find the track menu option after scrolling: " + label);
        ExperienceUiChecks.selectSheetOption(test, label);
    }

    private static AccessibilityNodeInfo trackMenu(AccessibilityNodeInfo node) {
        if (node == null) return null;
        // The platform AlertDialog uses a ListView even when all rows fit without scrolling.
        CharSequence type = node.getClassName();
        if (type != null && "android.widget.ListView".contentEquals(type)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo match = trackMenu(node.getChild(i));
            if (match != null) return match;
        }
        return null;
    }

    private static PlayerSheet choiceSheet(MainActivity window) {
        return mediaSheet(window, "active");
    }

    private static PlayerSheet mediaSheet(MainActivity window, String name) {
        try {
            Object choices = field(MainActivity.class, "localMediaChoices").get(window);
            return (PlayerSheet) field(LocalMediaChoices.class, name).get(choices);
        } catch (Exception error) { throw new AssertionError(error); }
    }

    private static void focusChoice(Instrumentation test, MainActivity window, String label) {
        await(() -> main(test, () -> {
            PlayerSheet pane = choiceSheet(window);
            View item = pane == null ? null : pane.body.findViewWithTag("option:" + label);
            if (item == null || !item.requestFocus()) return null;
            item.requestRectangleOnScreen(new Rect(0, 0, item.getWidth(), item.getHeight()), true);
            return item;
        }), "Cannot set keyboard focus on " + label);
    }

    private static boolean focusedChoice(Instrumentation test, MainActivity window, String label) {
        return Boolean.TRUE.equals(main(test, () -> {
            PlayerSheet pane = choiceSheet(window);
            return pane != null && pane.body.findFocus() != null
                    && ("option:" + label).equals(pane.body.findFocus().getTag());
        }));
    }

    private static void moveToChoice(Instrumentation test, MainActivity window, String label) {
        for (int i = 0; i < 14 && !focusedChoice(test, window, label); i++)
            test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN);
        require(focusedChoice(test, window, label), "Directional keys reach " + label);
    }

    private static String pictureChoice(Instrumentation test, MainActivity window, int color) throws Exception {
        Field media = field(MainActivity.class, "localMediaChoices"), active = field(LocalMediaChoices.class, "active");
        Object choices = media.get(window);
        return await(() -> main(test, () -> {
            try {
                PlayerSheet sheet = (PlayerSheet) active.get(choices);
                if (sheet == null) return null;
                for (int child = 0; child + 1 < sheet.body.getChildCount(); child++) {
                    if (!(sheet.body.getChildAt(child) instanceof ImageView picture) || !shown(picture, color)) continue;
                    for (int index = 1; index <= 10; index++) {
                        String label = UiStrings.f("封面 %1$d", index);
                        if (find(sheet.body.getChildAt(child + 1), TextView.class, label) != null) return label;
                    }
                }
                return null;
            } catch (IllegalAccessException error) { throw new AssertionError(error); }
        }), "The real chooser decoded the uniquely colored cover preview");
    }

    private static void noSupplier(MainActivity window, Instrumentation test) throws Exception {
        Field media = field(MainActivity.class, "localMediaChoices"), active = field(LocalMediaChoices.class, "active");
        Object choices = media.get(window);
        test.runOnMainSync(() -> {
            try {
                PlayerSheet sheet = (PlayerSheet) active.get(choices);
                require(sheet != null && !hasSupplier(sheet.body), "candidate list has no provider text or accessibility label");
            } catch (IllegalAccessException failure) { throw new AssertionError(failure); }
        });
    }

    private static boolean hasSupplier(View view) {
        CharSequence description = view.getContentDescription();
        if (supplier(description) || view instanceof TextView text && supplier(text.getText())) return true;
        if (view instanceof android.view.ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) if (hasSupplier(group.getChildAt(i))) return true;
        return false;
    }

    private static boolean supplier(CharSequence text) {
        String value = text == null ? "" : text.toString();
        return java.util.List.of("MusicBrainz", "Cover Art Archive", "iTunes", "LRCLIB", "网易云音乐",
                        "QQ 音乐", "TEAM Entertainment", "lrclib.net").stream().anyMatch(value::contains);
    }

    private static void scrollToOption(Instrumentation test, MainActivity window, String label) throws Exception {
        Field media = field(MainActivity.class, "localMediaChoices"), active = field(LocalMediaChoices.class, "active");
        Object choices = media.get(window);
        await(() -> main(test, () -> {
            try {
                PlayerSheet sheet = (PlayerSheet)active.get(choices);
                if (sheet == null) return null;
                TextView option = find(sheet.body, TextView.class, label);
                if (option == null) return null;
                ScrollView scroll = (ScrollView)sheet.body.getParent();
                Rect area = new Rect();
                option.getDrawingRect(area);
                scroll.offsetDescendantRectToMyCoords(option, area);
                scroll.scrollBy(0, area.top - scroll.getHeight() / 2);
                return option;
            } catch (IllegalAccessException failure) { throw new AssertionError(failure); }
        }), "Actual chooser did not render “" + label + "”");
    }

    private static void selectAlbum(Instrumentation test, GridView grid, String track, boolean open) {
        await(() -> main(test, () -> {
            for (int index = 0; index < grid.getCount(); index++) {
                if (!(grid.getItemAtPosition(index) instanceof MusicLibrary.Track row) || !row.id.equals(track)) continue;
                int child = index - grid.getFirstVisiblePosition();
                if (child < 0 || child >= grid.getChildCount()) {
                    grid.setSelection(index);
                    return null;
                }
                if (!open || grid.performItemClick(grid.getChildAt(child), index, grid.getAdapter().getItemId(index)))
                    return Boolean.TRUE;
            }
            return null;
        }), "Find the fixture album in the real grid");
    }

    private static boolean shown(ImageView image, int expected) {
        if (image == null || !image.isShown() || !image.isAttachedToWindow()
                || !(image.getDrawable() instanceof BitmapDrawable drawing)) return false;
        Bitmap pixels = drawing.getBitmap();
        return pixels.getPixel(pixels.getWidth() / 2, pixels.getHeight() / 2) == expected;
    }

    private static int coverColor(Uri uri) {
        if (uri == null) return 0;
        Bitmap pixels = BitmapFactory.decodeFile(uri.getPath());
        if (pixels == null) return 0;
        try { return pixels.getPixel(pixels.getWidth() / 2, pixels.getHeight() / 2); }
        finally { pixels.recycle(); }
    }

    private static <T extends View> T find(View view, Class<T> type, String label) {
        CharSequence text = view instanceof TextView word ? word.getText() : view.getContentDescription();
        if (type.isInstance(view) && (label == null || (text != null && label.contentEquals(text)))) return type.cast(view);
        if (view instanceof ViewGroup parent) for (int i = 0; i < parent.getChildCount(); i++) {
            T match = find(parent.getChildAt(i), type, label);
            if (match != null) return match;
        }
        return null;
    }

    private static MetadataRepository.TrackResult lookup(MetadataRepository repo, MusicLibrary.Track track,
                                                         boolean refresh) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<MetadataRepository.TrackResult> result = new AtomicReference<>();
        MetadataRepository.Request pending = repo.lookupCover(track, refresh, found -> {
            result.set(found);
            done.countDown();
        });
        if (!done.await(7, TimeUnit.SECONDS)) {
            pending.cancel();
            throw new AssertionError("Private cover lookup timed out");
        }
        require(result.get().cover != null, "Private lookup yielded a cover");
        return result.get();
    }

    private static Object englishCatalog(Context context, Object current) throws Exception {
        var load = UiStrings.class.getDeclaredMethod("pack", Context.class, String.class);
        load.setAccessible(true);
        Object english = load.invoke(null, context, "en");
        var constructor = current.getClass().getDeclaredConstructor(String.class, Map.class, Map.class);
        constructor.setAccessible(true);
        return constructor.newInstance("en", english, english);
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void writeLibrary(Context context, File[] files, String[] ids, boolean add) {
        String path = context.getDatabasePath("music-library.db").getPath();
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)) {
            db.beginTransaction();
            try {
                for (int i = 0; i < ids.length; i++) {
                    File file = files[i];
                    String uri = Uri.fromFile(file).toString();
                    if (add) {
                        db.execSQL("INSERT INTO sources(uri,kind) VALUES(?,0)", new Object[]{uri});
                        db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified,"
                                        + "dsd_rate,dsd_level,source_name,wav_meta_version,track_number) "
                                        + "VALUES(?,?,?,?,?,5000,44100,16,'audio/wav','',?,?,0,0,?,1,?)",
                                new Object[]{ids[i], uri, i == 0 ? FIRST : SECOND, ARTIST, ALBUM, file.length(),
                                        file.lastModified(), file.getName(), i + 1});
                        db.execSQL("INSERT INTO source_tracks(source,track,scan,uri) VALUES(?,?,'local-artwork-ui',?)",
                                new Object[]{uri, ids[i], uri});
                    } else {
                        db.execSQL("DELETE FROM source_tracks WHERE track=?", new Object[]{ids[i]});
                        db.execSQL("DELETE FROM tracks WHERE id=?", new Object[]{ids[i]});
                        db.execSQL("DELETE FROM sources WHERE uri=?", new Object[]{uri});
                    }
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
    }

    private static void erase(File folder) throws Exception {
        File[] children = folder.listFiles();
        if (children != null) for (File file : children) Files.deleteIfExists(file.toPath());
        Files.deleteIfExists(folder.toPath());
    }

    private static <T> T main(Instrumentation test, Supplier<T> read) {
        AtomicReference<T> result = new AtomicReference<>();
        test.runOnMainSync(() -> result.set(read.get()));
        return result.get();
    }

    private static <T> T await(Supplier<T> read, String message) {
        long deadline = SystemClock.uptimeMillis() + 5000;
        do {
            T result = read.get();
            if (result != null) return result;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(message);
    }

    private static boolean waitUntil(Supplier<Boolean> read) {
        long deadline = SystemClock.uptimeMillis() + 2500;
        do {
            if (read.get()) return true;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        return false;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static byte[] png(int color) {
        Bitmap bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, data), "Encode private test color");
        bitmap.recycle();
        return data.toByteArray();
    }

    private static final class Mock {
        private final byte[] red = png(RED), blue = png(BLUE);
        private volatile byte[] album = png(GREEN);
        private volatile boolean delayBlue;
        private final CountDownLatch waitingForBlue = new CountDownLatch(1), releaseBlue = new CountDownLatch(1);

        byte[] read(String url, int maximum) throws Exception {
            String query = URLDecoder.decode(url, StandardCharsets.UTF_8);
            String title = query.contains(FIRST) ? FIRST : SECOND;
            if (query.contains("coverartarchive.org")) {
                if (delayBlue && query.contains(SINGLE_B)) {
                    waitingForBlue.countDown();
                    if (!releaseBlue.await(10, TimeUnit.SECONDS)) throw new java.io.IOException("Timeout for private keyboard fixture");
                }
                return query.contains(SINGLE_A) ? red : blue;
            }
            if (query.endsWith("/album-qa.png")) return album;
            if (query.contains("musicbrainz.org/ws/2/recording")) {
                JSONArray recordings = new JSONArray();
                if (query.contains(FIRST)) {
                    JSONArray releases = new JSONArray().put(new JSONObject().put("title", ALBUM));
                    for (String id : new String[]{SINGLE_A, SINGLE_B})
                        releases.put(new JSONObject().put("id", id).put("title", FIRST).put("status", "Official")
                                .put("track-count", 1).put("release-group", new JSONObject().put("primary-type", "Single")));
                    recordings.put(new JSONObject().put("id", "33333333-3333-3333-3333-333333333333")
                            .put("title", FIRST).put("length", 5000).put("releases", releases)
                            .put("artist-credit", new JSONArray().put(new JSONObject().put("name", ARTIST))));
                }
                return bytes(new JSONObject().put("count", recordings.length()).put("recordings", recordings));
            }
            if (query.contains("itunes.apple.com/search"))
                return bytes(new JSONObject().put("results", new JSONArray().put(new JSONObject()
                        .put("trackName", title).put("artistName", ARTIST).put("collectionName", ALBUM)
                        .put("collectionId", 31).put("artworkUrl100", "https://is1-ssl.mzstatic.com/album-qa.png"))));
            if (query.contains("lrclib.net/api/get")) return bytes(lyric(title, "primary"));
            if (query.contains("lrclib.net/api/search")) return bytes(new JSONArray().put(lyric(title, "alternate")));
            if (query.contains("api/search/get")) return bytes(new JSONObject().put("result", new JSONObject().put("songs", new JSONArray())));
            throw new java.io.IOException("Unexpected private provider request");
        }

        private JSONObject lyric(String title, String edition) throws Exception {
            return new JSONObject().put("trackName", title).put("artistName", ARTIST).put("albumName", ALBUM)
                    .put("duration", 5).put("syncedLyrics", "[00:00.50]" + ARTIST + " · " + edition + "\n[00:02.00]原始歌词");
        }

        private byte[] bytes(Object data) { return data.toString().getBytes(StandardCharsets.UTF_8); }
    }
}
