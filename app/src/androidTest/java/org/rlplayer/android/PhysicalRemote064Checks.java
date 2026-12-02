package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ListView;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class PhysicalRemote064Checks {
    private static final String TRACK = "Silent physical key fixture";
    private static final int[] DIRECTIONS = {View.FOCUS_UP, View.FOCUS_DOWN, View.FOCUS_LEFT, View.FOCUS_RIGHT};
    private static final int[] KEYS = {KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT};

    static String run(Instrumentation test, Bundle arguments) throws Exception {
        Context context = test.getTargetContext();
        require(ListeningMode.current(context) != ListeningMode.REMOTE, "start the fixture in local listening mode");
        MusicLibrary original = MusicLibrary.get(context);
        original.tracks();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        String filename = "physical-remote-" + UUID.randomUUID();
        File wave = new File(context.getCacheDir(), filename + ".wav");
        MusicLibrary fixture = new MusicLibrary(context, filename + ".db");
        Field librarySingleton = field(MusicLibrary.class, "singleton");
        Field metadataSingleton = field(MetadataRepository.class, "instance");
        Object originalMetadata = metadataSingleton.get(null);
        String metadataName = "lyrics-real-" + UUID.randomUUID();
        MetadataRepository offline = new MetadataRepository(context, new MetadataProvider((url, limit) -> null), metadataName);
        Field serviceLibrary = field(PlaybackService.class, "library");
        Field listener = field(PlaybackService.class, "libraryChanged");
        SQLiteOpenHelper store = (SQLiteOpenHelper) field(MusicLibrary.class, "store").get(fixture);
        MainActivity activity = null;
        PlaybackService output = null;
        boolean diagnostic = false;
        try {
            silentWave(wave);
            insert(store, wave, filename);
            librarySingleton.set(null, fixture);
            metadataSingleton.set(null, offline);
            stage(test, "cold-home");
            MainActivity opened = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            activity = opened;
            await(() -> onMain(test, () -> opened.hasWindowFocus() && opened.outputService() != null),
                    "launch reaches the real listening home");
            require(onMain(test, opened::wide), "prepare a landscape app window before running this TV path");
            output = onMain(test, opened::outputService);
            PlaybackService player = output;
            require(!StudioListenChecks.read(test, player).playing, "pause any existing audio before the quiet fixture");
            isolation.begin(test, player);
            diagnostic = true;

            if (onMain(test, opened::getCurrentFocus) == null) press(test, KeyEvent.KEYCODE_DPAD_DOWN);
            await(() -> onMain(test, opened::getCurrentFocus) != null, "physical direction establishes focus");
            stage(test, "settings");
            move(test, opened::getCurrentFocus, tagged("shell-settings"));
            press(test, KeyEvent.KEYCODE_BUTTON_A);
            await(() -> onMain(test, () -> settingsTop(opened) != null), "gamepad A opens the real Settings");
            move(test, () -> dialogFocus(opened), tagged("option:" + UiStrings.t("屏幕方向")));
            press(test, KeyEvent.KEYCODE_NUMPAD_ENTER);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("横屏")) && ExperienceUiChecks.has(test, UiStrings.t("竖屏")),
                    "numpad Enter opens the direction chooser");
            press(test, KeyEvent.KEYCODE_BUTTON_B);
            try {
                await(() -> onMain(test, () -> tagged("option:" + UiStrings.t("屏幕方向")).test(dialogFocus(opened))),
                        "gamepad B returns selection to the Settings entry");
            } catch (AssertionError failure) {
                String state = onMain(test, () -> describeSettings(opened));
                throw new AssertionError(failure.getMessage() + " " + state, failure);
            }
            stage(test, "settings-return " + onMain(test, () -> describeSettings(opened)));
            press(test, KeyEvent.KEYCODE_BACK);
            await(() -> onMain(test, () -> tagged("shell-settings").test(opened.getCurrentFocus())),
                    "Back restores focus to the originating Settings gear");

            stage(test, "library");
            move(test, opened::getCurrentFocus, tagged("navigation-" + MainActivity.LIBRARY));
            press(test, KeyEvent.KEYCODE_ENTER);
            await(() -> onMain(test, () -> opened.getWindow().getDecorView().findViewWithTag("local-album-grid") != null), "Enter opens the actual album grid");
            move(test, opened::getCurrentFocus, tagged("local-album-grid"));
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            await(() -> onMain(test, () -> opened.getWindow().getDecorView().findViewWithTag("local-library-detail-landscape") != null),
                    "D-pad center opens the album card");
            press(test, KeyEvent.KEYCODE_BACK);
            await(() -> onMain(test, () -> tagged("local-album-grid").test(opened.getCurrentFocus())),
                    "album Back restores grid selection");
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            await(() -> onMain(test, () -> opened.getWindow().getDecorView().findViewWithTag("local-library-detail-landscape") != null),
                    "restored album card still opens");
            move(test, opened::getCurrentFocus, view -> view instanceof ListView);
            stage(test, "track-long-confirm");
            longPressCenter(test);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("更换歌词")),
                    "holding the six-key remote center opens the song options");
            press(test, KeyEvent.KEYCODE_BACK);
            await(() -> onMain(test, () -> opened.getCurrentFocus() instanceof ListView),
                    "song options return to the selected list");
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            await(() -> {
                PlaybackService.State state = StudioListenChecks.read(test, player);
                return state.track != null && filename.equals(state.track.id) && state.playing;
            }, "selected song is actually playing through the service");
            stage(test, "playing");
            move(test, opened::getCurrentFocus, tagged("local-now-entry"));
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            await(() -> onMain(test, () -> opened.getWindow().getDecorView().findViewWithTag("now-action-lyrics") != null), "mini-player opens now playing");
            stage(test, "seek-keys");
            move(test, opened::getCurrentFocus, tagged("now-seek"));
            long before = StudioListenChecks.read(test, player).positionMs;
            long seekStarted = SystemClock.elapsedRealtime();
            int advance = onMain(test, () -> opened.getCurrentFocus().getLayoutDirection()) == View.LAYOUT_DIRECTION_RTL
                    ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
            press(test, advance);
            await(() -> StudioListenChecks.read(test, player).positionMs
                    >= before + (SystemClock.elapsedRealtime() - seekStarted) + 600
                    && onMain(test, () -> tagged("now-seek").test(opened.getCurrentFocus())),
                    "horizontal direction moves live playback and keeps focus on the seek bar");
            move(test, opened::getCurrentFocus, tagged("now-action-lyrics"));
            press(test, KeyEvent.KEYCODE_BUTTON_A);
            await(() -> onMain(test, () -> {
                ListView lines = opened.getWindow().getDecorView().findViewWithTag("now-lyric-lines");
                return lines != null && lines.isShown() && lines.getCount() == 4;
            }), "now playing opens four real embedded timed lyrics");
            stage(test, "lyrics-seek");
            move(test, opened::getCurrentFocus, tagged("now-lyric-lines"));
            long beforeLyric = StudioListenChecks.read(test, player).positionMs;
            int wantedLine = beforeLyric < 12000 ? 3 : 1;
            moveToLyric(test, opened, wantedLine);
            LocalLyrics.Line line = onMain(test, () -> (LocalLyrics.Line) lyricList(opened).getSelectedItem());
            require(line != null && Math.abs(line.timeMs - beforeLyric) > 2000,
                    "selected actual embedded line differs from ongoing playback");
            long lyricPressed = SystemClock.elapsedRealtime();
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            await(() -> {
                long actual = StudioListenChecks.read(test, player).positionMs;
                return actual >= line.timeMs - 350 && actual <= line.timeMs + (SystemClock.elapsedRealtime() - lyricPressed) + 450;
            }, "selecting a lyric with the remote seeks real playback");
            press(test, KeyEvent.KEYCODE_BACK);
            await(() -> onMain(test, () -> opened.getWindow().getDecorView().findViewWithTag("now-inline-lyrics") == null
                    && tagged("now-action-lyrics").test(opened.getCurrentFocus())), "lyrics Back restores the lyrics action");
            stage(test, "track-menu");
            move(test, opened::getCurrentFocus, tagged("now-more"));
            press(test, KeyEvent.KEYCODE_BUTTON_A);
            await(() -> ExperienceUiChecks.has(test, TRACK), "the physical remote opens the track menu");
            press(test, KeyEvent.KEYCODE_BUTTON_B);
            await(() -> onMain(test, () -> tagged("now-more").test(opened.getCurrentFocus())), "track menu Back restores its button");
            press(test, KeyEvent.KEYCODE_BACK);
            await(() -> onMain(test, () -> tagged("local-now-entry").test(opened.getCurrentFocus())),
                    "now playing Back restores the originating mini-player");
            return "PHYSICAL_REMOTE_064_PASS D-pad, Enter, Numpad, A/B, settings child, grid, album, playback, lyrics seek, menu, focus return";
        } finally {
            librarySingleton.set(null, original);
            metadataSingleton.set(null, originalMetadata);
            try {
                if (output != null && serviceLibrary.get(output) == fixture) {
                    PlaybackService service = output;
                    test.runOnMainSync(() -> restoreServiceLibrary(service, serviceLibrary, listener, fixture, original));
                }
                if (diagnostic) isolation.restoreBeforeUnbind(test, output);
            } finally {
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                store.close();
                context.deleteDatabase(filename + ".db");
                Files.deleteIfExists(wave.toPath());
                try { RealLyricsChecks.cleanupRepository(context, offline, metadataName); }
                finally { if (diagnostic) isolation.saveAndVerify(); }
            }
        }
    }

    private static ListView lyricList(MainActivity activity) {
        View view = activity.getWindow().getDecorView().findViewWithTag("now-lyric-lines");
        return view instanceof ListView list ? list : null;
    }

    private static void moveToLyric(Instrumentation test, MainActivity activity, int target) throws Exception {
        for (int step = 0; step < 12; step++) {
            int selected = onMain(test, () -> {
                ListView list = lyricList(activity);
                return list == null ? -1 : list.getSelectedItemPosition();
            });
            if (selected == target && onMain(test, () -> {
                ListView list = lyricList(activity);
                return list != null && list.hasFocus();
            })) return;
            move(test, activity::getCurrentFocus, tagged("now-lyric-lines"));
            press(test, selected < target ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP);
        }
        throw new AssertionError("could not reach lyric line " + (target + 1) + " with the physical remote");
    }

    private static void restoreServiceLibrary(PlaybackService service, Field library, Field listener,
                                              MusicLibrary fixture, MusicLibrary original) {
        try {
            Runnable refresh = (Runnable) listener.get(service);
            fixture.removeListener(refresh);
            library.set(service, original);
            original.addListener(refresh);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    static void stage(Instrumentation test, String stage) {
        Bundle progress = new Bundle();
        progress.putString("stream", "\nPHYSICAL_REMOTE_064_STAGE " + stage + "\n");
        test.sendStatus(1, progress);
    }

    private static void insert(SQLiteOpenHelper store, File wave, String id) {
        var db = store.getWritableDatabase();
        Object uri = Uri.fromFile(wave).toString();
        db.execSQL("INSERT INTO sources(uri,kind) VALUES(?,0)", new Object[]{uri});
        db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified) "
                        + "VALUES(?,?,?,'Fixture Artist','Fixture Album',30000,44100,16,'audio/wav','',?,0)",
                new Object[]{id, uri, TRACK, wave.length()});
        db.execSQL("INSERT INTO source_tracks(source,track,scan,uri) VALUES(?,?,'fixture',?)", new Object[]{uri, id, uri});
    }

    private static void silentWave(File wave) throws Exception {
        String lrc = "[00:00.20]Fixture opening line\n[00:06.00]Fixture second line\n"
                + "[00:12.00]Fixture third line\n[00:18.00]Fixture fourth line";
        byte[] lyric = lrc.getBytes(StandardCharsets.UTF_8);
        int body = 5 + lyric.length, frame = 10 + body, tag = 10 + frame, padded = tag + (tag & 1);
        int samples = 30 * 44100 * 4;
        ByteBuffer pcm = ByteBuffer.allocate(52 + padded + samples).order(ByteOrder.LITTLE_ENDIAN);
        pcm.putInt(0x46464952).putInt(pcm.capacity() - 8).putInt(0x45564157);
        pcm.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(44100).putInt(176400).putShort((short) 4).putShort((short) 16);
        pcm.putInt(0x20336469).putInt(tag).order(ByteOrder.BIG_ENDIAN);
        pcm.put(new byte[]{'I','D','3',3,0,0,0,0,(byte) (frame >> 7),(byte) (frame & 127)});
        pcm.put(new byte[]{'U','S','L','T'}).putInt(body).putShort((short) 0);
        pcm.put(new byte[]{3,'e','n','g',0}).put(lyric);
        if ((tag & 1) != 0) pcm.put((byte) 0);
        pcm.order(ByteOrder.LITTLE_ENDIAN).putInt(0x61746164).putInt(samples);
        Files.write(wave.toPath(), pcm.array());
    }

    private static PlayerDialog settingsTop(MainActivity activity) {
        try {
            Object settings = field(MainActivity.class, "settingsNavigation").get(activity);
            if (settings == null) return null;
            var top = SettingsNavigation.class.getDeclaredMethod("top");
            top.setAccessible(true);
            PlayerDialog dialog = (PlayerDialog) top.invoke(settings);
            return dialog != null && dialog.isShowing() ? dialog : null;
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private static String describeSettings(MainActivity activity) {
        PlayerDialog top = settingsTop(activity);
        View focus = top == null ? activity.getCurrentFocus() : top.getCurrentFocus();
        return "top=" + (top == null ? "activity" : top.heading()) + " focus="
                + (focus == null ? "none" : focus.getClass().getSimpleName() + ":" + focus.getTag())
                + " windowFocused=" + (top == null ? activity.hasWindowFocus() : top.getWindow().getDecorView().hasWindowFocus());
    }

    static void longPressCenter(Instrumentation test) throws InterruptedException {
        long down = SystemClock.uptimeMillis();
        test.sendKeySync(new KeyEvent(down, down, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0));
        try {
            Thread.sleep(android.view.ViewConfiguration.getLongPressTimeout() + 250L);
        } finally {
            test.sendKeySync(new KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0));
        }
        test.waitForIdleSync();
    }

    static View dialogFocus(MainActivity activity) {
        PlayerDialog dialog = settingsTop(activity);
        return dialog == null ? null : dialog.getCurrentFocus();
    }

    static Predicate<View> tagged(String tag) { return view -> view != null && tag.equals(view.getTag()); }

    static void press(Instrumentation test, int key) {
        test.sendKeyDownUpSync(key);
        test.waitForIdleSync();
    }

    static void move(Instrumentation test, Supplier<View> current, Predicate<View> target) throws Exception {
        for (int moves = 0; moves < 24; moves++) {
            View focus = onMain(test, current);
            if (target.test(focus)) return;
            int key = onMain(test, () -> nextKey(focus, target));
            require(key != KeyEvent.KEYCODE_UNKNOWN, "no directional path from " + (focus == null ? "no focus" : focus.getTag()));
            press(test, key);
        }
        throw new AssertionError("directional focus did not reach the target");
    }

    private record Step(View view, int key) {}
    private static int nextKey(View focus, Predicate<View> target) {
        if (focus == null) return KeyEvent.KEYCODE_DPAD_DOWN;
        ArrayDeque<Step> queue = new ArrayDeque<>();
        Set<View> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(focus);
        queue.add(new Step(focus, KeyEvent.KEYCODE_UNKNOWN));
        while (!queue.isEmpty()) {
            Step from = queue.remove();
            for (int side = 0; side < DIRECTIONS.length; side++) {
                if (side >= 2 && from.view instanceof android.widget.SeekBar) continue;
                View next = from.view.focusSearch(DIRECTIONS[side]);
                if (next == null || !next.isShown() || !next.isEnabled() || !visited.add(next)) continue;
                int firstKey = from.key == KeyEvent.KEYCODE_UNKNOWN ? KEYS[side] : from.key;
                if (target.test(next)) return firstKey;
                queue.add(new Step(next, firstKey));
            }
        }
        return KeyEvent.KEYCODE_UNKNOWN;
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    static <T> T onMain(Instrumentation test, Supplier<T> read) {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { value.set(read.get()); }
            catch (Throwable error) { failure.set(error); }
        });
        Throwable error = failure.get();
        if (error instanceof RuntimeException runtime) throw runtime;
        if (error instanceof Error fatal) throw fatal;
        if (error != null) throw new AssertionError(error);
        return value.get();
    }

    static void await(BooleanSupplier condition, String message) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 12000;
        do {
            if (condition.getAsBoolean()) return;
            Thread.sleep(60);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(message);
    }

    static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
