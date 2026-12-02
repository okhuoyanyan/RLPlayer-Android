package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

final class PlaylistPickerChecks {
    private static final int PAGE = MusicLibrary.PLAYLIST_PICKER_PAGE_SIZE;
    private static final int TRACKS = PAGE * 2 + 10;

    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        String database = "playlist-picker-" + UUID.randomUUID() + ".db";
        MusicLibrary library = new MusicLibrary(context, database);
        try {
            require(library.tracks().isEmpty(), "isolated library starts empty");
            try (SQLiteDatabase db = open(context, database)) {
                db.beginTransaction();
                try {
                    for (int i = 0; i < TRACKS; i++) song(db, i);
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            }
            String playlist = library.createPlaylist("QA selection");
            require(library.playlistTracks(playlist).isEmpty(), "new playlist starts empty");
            require(library.addToPlaylist(playlist, id(0)), "existing track seeded");

            List<MusicLibrary.PlaylistChoice> first = choices(library, playlist, "", 0);
            List<MusicLibrary.PlaylistChoice> second = choices(library, playlist, "", PAGE);
            List<MusicLibrary.PlaylistChoice> last = choices(library, playlist, "", PAGE * 2);
            require(first.size() == PAGE + 1 && second.size() == PAGE + 1 && last.size() == 10
                            && id(PAGE).equals(second.get(0).id) && id(TRACKS - 1).equals(last.get(9).id),
                    "each query is bounded and the final track is reachable");
            require(first.get(0).existing && !first.get(1).existing, "existing tracks are marked in the picker");
            require(ids(choices(library, playlist, "题名", 0)).equals(List.of(id(TRACKS - 1)))
                    && ids(choices(library, playlist, "guest singer", 0)).equals(List.of(id(TRACKS - 1)))
                    && ids(choices(library, playlist, "late album", 0)).equals(List.of(id(TRACKS - 1)))
                    && ids(choices(library, playlist, "%", 0)).equals(List.of(id(TRACKS - 1))),
                    "find later songs by title, artist and album, including literal wildcard characters");
            CancellationSignal canceled = new CancellationSignal();
            canceled.cancel();
            try {
                library.playlistChoices(playlist, "stale search", 0, canceled);
                throw new AssertionError("obsolete query must cancel");
            } catch (OperationCanceledException expected) {
                // A canceled query cannot supply rows to the picker.
            }

            PlaylistTrackPicker.Selection selection = new PlaylistTrackPicker.Selection();
            selection.toggle(last.get(9), true);
            selection.toggle(first.get(1), true);
            selection.clear();
            require(selection.snapshot().isEmpty() && trackIds(library, playlist).equals(List.of(id(0))),
                    "dismissing a selection leaves the playlist unchanged");

            selection.toggle(last.get(9), true);
            selection.toggle(first.get(1), true);
            selection.toggle(second.get(0), true);
            selection.toggle(first.get(0), true);
            selection.toggle(first.get(1), false);
            selection.toggle(first.get(1), true);
            selection.toggle(last.get(9), true);
            require(selection.snapshot().equals(List.of(id(TRACKS - 1), id(PAGE), id(1))),
                    "selection is unique, ignores existing entries and rechecking appends at the end");
            try (SQLiteDatabase db = open(context, database)) {
                db.delete("source_tracks", "track=?", new String[]{id(PAGE)});
            }
            require(choices(library, playlist, "Track 050", 0).isEmpty(), "fresh picker results reflect the library change");
            test.waitForIdleSync();
            AtomicInteger changes = new AtomicInteger();
            Runnable changed = changes::incrementAndGet;
            library.addListener(changed);
            try {
                List<String> submission = new ArrayList<>(selection.snapshot());
                submission.add(id(0));
                submission.add(id(1));
                require(library.addToPlaylist(playlist, submission) == 2
                        && trackIds(library, playlist).equals(List.of(id(0), id(TRACKS - 1), id(1))),
                        "batch appends available tracks in selection order, skipping stale and duplicate rows");
                require(library.addToPlaylist(playlist, submission) == 0, "resubmitting has no effect");
                test.waitForIdleSync();
                require(changes.get() == 1, "batch publishes one library notification");
            } finally {
                library.removeListener(changed);
            }
            String deleted = library.createPlaylist("QA deleted before submit");
            library.deletePlaylist(deleted);
            require(library.addToPlaylist(deleted, List.of(id(2))) == 0, "submission cannot resurrect a deleted playlist");
            return "PLAYLIST_PICKER_PASS: bounded pages, title/artist/album search, cancellation, "
                    + "ordered and idempotent batch, one refresh, unavailable track and deleted playlist";
        } finally {
            java.lang.reflect.Field store = MusicLibrary.class.getDeclaredField("store");
            store.setAccessible(true);
            ((SQLiteOpenHelper) store.get(library)).close();
            context.deleteDatabase(database);
        }
    }

    private static List<MusicLibrary.PlaylistChoice> choices(MusicLibrary library, String playlist, String query, int offset) {
        return library.playlistChoices(playlist, query, offset, new CancellationSignal());
    }

    private static List<String> ids(List<MusicLibrary.PlaylistChoice> choices) {
        List<String> ids = new ArrayList<>();
        for (MusicLibrary.PlaylistChoice choice : choices) ids.add(choice.id);
        return ids;
    }

    private static List<String> trackIds(MusicLibrary library, String playlist) {
        List<String> ids = new ArrayList<>();
        for (MusicLibrary.Track track : library.playlistTracks(playlist)) ids.add(track.id);
        return ids;
    }

    private static SQLiteDatabase open(Context context, String database) {
        return SQLiteDatabase.openDatabase(context.getDatabasePath(database).getPath(), null, SQLiteDatabase.OPEN_READWRITE);
    }

    private static String id(int number) { return String.format(Locale.ROOT, "track-%03d", number); }

    private static void song(SQLiteDatabase db, int number) {
        String id = id(number);
        String uri = "file:///playlist-picker-fixture/" + id + ".wav";
        String title = String.format(Locale.ROOT, "Track %03d", number);
        boolean last = number == TRACKS - 1;
        db.execSQL("INSERT INTO sources(uri,kind) VALUES(?,0)", new Object[]{uri});
        db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified) "
                        + "VALUES(?,?,?,?,?,60000,44100,16,'audio/wav','',0,0)",
                new Object[]{id, uri, last ? title + " 题名 100%" : title,
                        last ? "Guest Singer" : "Fixture Artist", last ? "Late Album" : "Fixture Album"});
        db.execSQL("INSERT INTO source_tracks(source,track,scan,uri) VALUES(?,?,'fixture',?)", new Object[]{uri, id, uri});
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
