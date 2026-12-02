package org.rlplayer.android;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;
import android.os.Binder;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.rlplayer.android.cast.CastSession;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.function.Predicate;

final class CompactHomeUiChecks {
    private static final String NEWEST = "Compact QA · Latest track";
    private static final String EARLIER = "Compact QA · Earlier track";

    static String run(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        String fixture = "compact-home-" + UUID.randomUUID();
        String database = fixture + ".db";
        File wave = File.createTempFile(fixture, ".wav", target.getCacheDir());
        FixtureContext context = new FixtureContext(target, fixture, new HashSet<>());
        MusicLibrary library = new MusicLibrary(target, database);
        try {
            writeSilentWave(wave);
            FutureTask<Void> task = new FutureTask<>(() -> {
                exercise(test, context, library, target.getDatabasePath(database), wave);
                return null;
            });
            test.runOnMainSync(task);
            task.get();
            return "COMPACT_HOME_UI three empty states; four real playlist previews and full-list entry; "
                    + "recent album-order playback; fixed Now Playing and one footer transport";
        } finally {
            ((SQLiteOpenHelper) get(library, "store")).close();
            target.deleteDatabase(database);
            Files.deleteIfExists(wave.toPath());
            for (String name : context.preferences) target.deleteSharedPreferences(name);
        }
    }

    private static void exercise(Instrumentation test, FixtureContext context, MusicLibrary library,
                                 File database, File wave) throws Exception {
        Intent intent = new Intent(context, MainActivity.class);
        ActivityInfo info = context.getPackageManager().getActivityInfo(intent.getComponent(), 0);
        Field metadata = field(MetadataRepository.class, "instance");
        Object previousMetadata = metadata.get(null);
        MainActivity activity = null;
        StudioScreen studio = null;
        try {
            // Build the production view tree without starting the real playback service or lifecycle probes.
            activity = (MainActivity) test.newActivity(MainActivity.class, context, new Binder(),
                    (Application) test.getTargetContext().getApplicationContext(), intent, info, "RLPlayer", null, null, null);
            activity.setTheme(info.getThemeResource());
            studio = new StudioScreen(activity);
            set(activity, "library", library);
            set(activity, "libraryScreen", new LibraryScreen(activity));
            set(activity, "studio", studio);
            set(activity, "preferences", context.getSharedPreferences("player-ui", Context.MODE_PRIVATE));
            set(activity, "audio", new LocalAudio(context.getContentResolver(), context.getCacheDir()));
            Constructor<CastSession> cast = CastSession.class.getDeclaredConstructor(Context.class);
            cast.setAccessible(true);
            set(activity, "casting", cast.newInstance(context));
            metadata.set(null, new MetadataRepository(context, new MetadataProvider((url, maximum) -> {
                throw new AssertionError("compact home must not fetch network metadata");
            }), "metadata"));

            PlaybackService player = new PlaybackService();
            // The detached service accepts queue selection, but never opens an output or persists a checkpoint.
            set(player, "destroyed", true);
            set(activity, "service", player);
            activity.rebuild();

            require(actions(activity, "添加本机音乐") == 1 && actions(activity, "添加音乐") == 0,
                    "empty library has one import action");
            require(actions(activity, "打开音乐库") == 0, "empty library has no redundant library action");
            requireNoPlayback(activity);
            require(countText(activity, UiStrings.t("最近播放")) == 1
                            && countText(activity, UiStrings.t("我的歌单")) == 1
                            && countText(activity, UiStrings.t("暂无歌单")) == 1
                            && countText(activity, UiStrings.t("正在播放")) == 1
                            && countText(activity, UiStrings.t("未在播放")) == 1,
                    "first use shows three real section states");
            require(actions(activity, "新建歌单") == 1 && countText(activity, "＋ " + UiStrings.t("新建")) == 1,
                    "empty library displays the real create action in words");

            insertTracks(database, wave);
            library.createPlaylist("QA playlist 1");
            activity.rebuild();
            require(actions(activity, UiStrings.t("我的歌单") + " · " + UiStrings.t("查看全部")) == 0,
                    "view-all stays hidden when all playlists already fit");
            click(activity, "QA playlist 1");
            require((int) get(activity, "screen") == MainActivity.DETAIL, "preview opens the real playlist detail");
            activity.onBackPressed();
            require((int) get(activity, "screen") == MainActivity.LISTEN, "system back returns to the home that opened the playlist");
            for (int index = 2; index <= 6; index++) library.createPlaylist("QA playlist " + index);
            activity.rebuild();
            require(actions(activity, "添加本机音乐") == 0, "populated library removes the empty action");
            requireNoPlayback(activity);
            click(activity, "打开音乐库");
            require((int) get(activity, "screen") == MainActivity.LIBRARY && actions(activity, "管理曲库") == 1
                            && (activity.wide() ? countText(activity, UiStrings.t("专辑")) == 1
                                                : countText(activity, UiStrings.t("音乐库")) == 1),
                    "the populated home action opens the actual local library");
            require(actions(activity, "展开正在播放") == 0, "the library has no mini-player without a selection");
            click(activity, "聆听");
            require(actions(activity, "QA playlist 1") == 1 && actions(activity, "QA playlist 4") == 1
                            && actions(activity, "QA playlist 5") == 0,
                    "Home shows a bounded preview of actual playlists");
            click(activity, UiStrings.t("我的歌单") + " · " + UiStrings.t("查看全部"));
            require(actions(activity, "QA playlist 6") == 1, "view-all reaches the actual playlist library");
            click(activity, "聆听");

            insertHistory(database);
            activity.rebuild();
            require(countText(activity, NEWEST) == 1 && actions(activity, "播放") == 0,
                    "history is visible before any actual current track is selected");
            require(countText(activity, EARLIER) == 1 && countText(activity, UiStrings.t("最近播放")) == 1,
                    "the recent preview keeps the earlier track");
            click(activity, NEWEST);
            require(player.state().track != null && NEWEST.equals(player.state().track.title) && player.state().queue.size() == 2,
                    "the real history track starts in its complete two-track album");

            activity.rebuild();
            require(actions(activity, "展开正在播放") == 1 && actions(activity, "播放") == 1
                            && actions(activity, "投放") == 0,
                    "home has one set of current-track controls without a second mini-player");
            View dock = activity.getWindow().getDecorView().findViewWithTag("listening-player");
            View scroll = (View) get(activity, "pageScroll");
            require(dock != null && dock.getParent() != scroll && dock.getParent() != scroll.getParent(),
                    "fixed player is outside the scrolling home content");
            click(activity, "展开正在播放");
            require((int) get(activity, "screen") == MainActivity.NOW && countText(activity, NEWEST) == 1
                            && (activity.wide() || countText(activity, UiStrings.t("正在播放")) == 1),
                    "expand opens Now Playing for the selected track");
            click(activity, "返回");
            click(activity, "曲库");
            require(actions(activity, "展开正在播放") == 1 && actions(activity, "播放") == 1
                            && actions(activity, "投放") == 1 && countText(activity, NEWEST) == 1,
                    "the real mini-player with the correct track remains available in the library");
        } finally {
            metadata.set(null, previousMetadata);
            UiStrings.synchronize(test.getTargetContext());
            if (studio != null) studio.close();
            if (activity != null) {
                set(activity, "closed", true);
                for (String name : new String[]{"images", "worker", "analysis"}) {
                    ((ExecutorService) get(activity, name)).shutdownNow();
                }
            }
        }
    }

    private static void requireNoPlayback(MainActivity activity) {
        require(actions(activity, "展开正在播放") == 0 && actions(activity, "播放") == 0
                        && actions(activity, "暂停") == 0 && actions(activity, "投放") == 0,
                "no playback controls without a track");
        require(countText(activity, UiStrings.t("接下来")) == 0 && actions(activity, "播放队列") == 0,
                "no empty queue preview");
    }

    private static void insertTracks(File database, File wave) {
        String uri = Uri.fromFile(wave).toString();
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(database.getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("INSERT INTO sources(uri,kind) VALUES(?,0)", new Object[]{uri});
            insertTrack(db, "newest", uri, NEWEST, wave.length());
            insertTrack(db, "earlier", uri, EARLIER, wave.length());
        }
    }

    private static void insertTrack(SQLiteDatabase db, String id, String uri, String title, long size) {
        db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified) "
                        + "VALUES(?,?,?,'Compact QA','Fixture Album',100,44100,16,'audio/wav','',?,0)",
                new Object[]{id, uri, title, size});
        db.execSQL("INSERT INTO source_tracks(source,track,scan,uri) VALUES(?,?,'fixture',?)",
                new Object[]{uri, id, uri});
    }

    private static void insertHistory(File database) {
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(database.getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            db.execSQL("INSERT INTO recent(track,played) VALUES('earlier',1),('newest',2)");
        }
    }

    private static void writeSilentWave(File wave) throws Exception {
        int bytes = 4410 * 4;
        ByteBuffer pcm = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        pcm.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157);
        pcm.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2);
        pcm.putInt(44100).putInt(176400).putShort((short) 4).putShort((short) 16);
        pcm.putInt(0x61746164).putInt(bytes);
        Files.write(wave.toPath(), pcm.array());
    }

    private static int actions(MainActivity activity, String key) {
        return count(activity.getWindow().getDecorView(), matchesAction(UiStrings.t(key)));
    }

    private static int countText(MainActivity activity, String text) {
        return count(activity.getWindow().getDecorView(), view -> view instanceof TextView
                && text.contentEquals(((TextView) view).getText()));
    }

    private static Predicate<View> matchesAction(String label) {
        return view -> view.isClickable() && view.isEnabled()
                && (TextUtils.equals(label, view.getContentDescription())
                || view instanceof TextView text && label.contentEquals(text.getText()));
    }

    private static int count(View root, Predicate<View> filter) {
        if (root.getVisibility() != View.VISIBLE) return 0;
        int matches = filter.test(root) ? 1 : 0;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) matches += count(group.getChildAt(i), filter);
        }
        return matches;
    }

    private static View find(View root, Predicate<View> filter) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (filter.test(root)) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), filter);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void click(MainActivity activity, String key) {
        View control = find(activity.getWindow().getDecorView(), matchesAction(UiStrings.t(key)));
        require(control != null && control.performClick(), "click " + key);
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field value = type.getDeclaredField(name);
        value.setAccessible(true);
        return value;
    }

    private static Object get(Object target, String name) throws ReflectiveOperationException {
        return field(target.getClass(), name).get(target);
    }

    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        field(target.getClass(), name).set(target, value);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class FixtureContext extends ContextWrapper {
        private final String name;
        private final Set<String> preferences;

        FixtureContext(Context context, String name, Set<String> preferences) {
            super(context);
            this.name = name;
            this.preferences = preferences;
        }

        @Override public Context createConfigurationContext(Configuration config) {
            return new FixtureContext(super.createConfigurationContext(config), name, preferences);
        }

        @Override public SharedPreferences getSharedPreferences(String file, int mode) {
            String privateName = name + "-" + file;
            preferences.add(privateName);
            return super.getSharedPreferences(privateName, mode);
        }

        @Override public File getCacheDir() {
            return new File(super.getCacheDir(), name);
        }

        @Override public File getFilesDir() {
            return new File(super.getFilesDir(), name);
        }
    }
}
