package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class PlaybackTestIsolation {
    private final MusicLibrary library;
    private final MusicLibrary.PlaybackCheckpoint expected;
    private final MusicLibrary.PlaybackCheckpoint original;
    private final List<String> recent;
    private final List<String> queueRows, sessionRows;
    private final File database;

    PlaybackTestIsolation(Context context) {
        library = MusicLibrary.get(context);
        expected = library.restoration();
        original = expected != null ? expected : new MusicLibrary.PlaybackCheckpoint(
                Collections.emptyList(), Collections.emptyList(), -1, 0, 0, false, 1, 0, "", "{}");
        database = context.getDatabasePath("music-library.db");
        recent = rows("SELECT track,played FROM recent ORDER BY track");
        queueRows = rows("SELECT slot,track,play_order FROM playback_queue ORDER BY slot");
        sessionRows = rows("SELECT selected,position,repeat_mode,shuffle,multiplier,absolute_rate,preset,effects FROM playback_session ORDER BY id");
    }

    void begin(Instrumentation test, PlaybackService service) {
        test.runOnMainSync(service::beginDiagnosticQueue);
    }

    void restoreBeforeUnbind(Instrumentation test, PlaybackService service) {
        test.runOnMainSync(() -> {
            service.finishDiagnosticQueue(original);
            PlaybackService.State visible = service.state();
            if (visible.playing || visible.preparing || visible.index != original.selected
                    || visible.positionMs != original.position || visible.shuffle != original.shuffle
                    || visible.repeat != original.repeat || visible.multiplier != original.multiplier
                    || !ids(visible.queue).equals(ids(original.tracks))) {
                throw new AssertionError("Playback diagnostic did not restore the in-memory session");
            }
        });
    }

    void saveAndVerify() {
        boolean unchanged = unchanged();
        // Restoration filters unavailable entries. Rewriting their queue through
        // that view could discard them even though the diagnostic changed nothing.
        if (expected != null && queueRows.size() == original.tracks.size()) library.savePlayback(original, true);
        if (!unchanged || !unchanged()) {
            throw new AssertionError("Playback diagnostic modified the user's saved queue, processing settings, or history");
        }
    }

    private boolean unchanged() {
        return equal(expected, library.restoration()) && recent.equals(rows("SELECT track,played FROM recent ORDER BY track"))
                && queueRows.equals(rows("SELECT slot,track,play_order FROM playback_queue ORDER BY slot"))
                && sessionRows.equals(rows("SELECT selected,position,repeat_mode,shuffle,multiplier,absolute_rate,preset,effects FROM playback_session ORDER BY id"));
    }

    private List<String> rows(String query) {
        List<String> values = new ArrayList<>();
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(database.getPath(), null, SQLiteDatabase.OPEN_READONLY);
             Cursor rows = db.rawQuery(query, null)) {
            while (rows.moveToNext()) {
                StringBuilder row = new StringBuilder();
                for (int index = 0; index < rows.getColumnCount(); index++) {
                    String value = rows.getString(index);
                    row.append(value.length()).append(':').append(value);
                }
                values.add(row.toString());
            }
        }
        return values;
    }

    private static boolean equal(MusicLibrary.PlaybackCheckpoint before, MusicLibrary.PlaybackCheckpoint after) {
        if (before == null || after == null) return before == after;
        return before.selected == after.selected && before.position == after.position && before.repeat == after.repeat
                && before.shuffle == after.shuffle && before.multiplier == after.multiplier
                && before.absoluteRate == after.absoluteRate && before.preset.equals(after.preset)
                && before.effects.equals(after.effects) && before.order.equals(after.order)
                && ids(before.tracks).equals(ids(after.tracks));
    }

    private static List<String> ids(List<MusicLibrary.Track> tracks) {
        List<String> ids = new ArrayList<>(tracks.size());
        for (MusicLibrary.Track track : tracks) ids.add(track.id);
        return ids;
    }
}
