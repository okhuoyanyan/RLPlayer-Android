package org.rlplayer.android;

import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Removes explicitly identified QA rows from the development app's database. */
final class RetiredFixtureChecks {
    private record Fixture(String id, String title, String uri) { }

    static String run(Context context, String mode, String encoded) throws Exception {
        boolean apply = "apply".equals(mode);
        require(apply || "preview".equals(mode), "Specify retire_test_fixtures=preview or apply");
        require(context.getPackageName().endsWith(".dev"), "Fixture cleanup is restricted to the development app");
        List<Fixture> fixtures = parse(context, encoded);
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(context.getDatabasePath("music-library.db").getPath(),
                null, SQLiteDatabase.OPEN_READWRITE)) {
            db.beginTransaction();
            try {
                List<Fixture> present = new ArrayList<>();
                long history = 0;
                for (int i = 0; i < fixtures.size(); i++) {
                    Fixture item = fixtures.get(i);
                    String at = " at whitelist entry " + (i + 1);
                    require(count(db, "SELECT count(*) FROM source_tracks WHERE track=? OR uri=?", item.id(), item.uri()) == 0
                                    && count(db, "SELECT count(*) FROM sources WHERE uri=?", item.uri()) == 0,
                            "Source association exists" + at);
                    require(count(db, "SELECT count(*) FROM favorites WHERE track=?", item.id()) == 0,
                            "Favorite association exists" + at);
                    require(count(db, "SELECT count(*) FROM playlist_items WHERE track=?", item.id()) == 0,
                            "Playlist association exists" + at);
                    require(count(db, "SELECT count(*) FROM playback_queue WHERE track=?", item.id()) == 0,
                            "Playback queue association exists" + at);
                    long recent = count(db, "SELECT count(*) FROM recent WHERE track=?", item.id());
                    try (Cursor row = db.rawQuery("SELECT title, uri FROM tracks WHERE id=?", new String[]{item.id()})) {
                        if (!row.moveToFirst()) {
                            require(recent == 0, "Track missing but history still references it" + at);
                            continue;
                        }
                        require(item.title().equals(row.getString(0)) && item.uri().equals(row.getString(1)),
                                "Track title or original URI differs from the snapshot" + at);
                        present.add(item);
                        history += recent;
                    }
                }
                int removed = 0, historyRemoved = 0;
                if (apply) {
                    for (Fixture item : present) {
                        historyRemoved += db.delete("recent", "track=?", new String[]{item.id()});
                        removed += db.delete("tracks", "id=? AND title=? AND uri=?", new String[]{item.id(), item.title(), item.uri()});
                    }
                    require(removed == present.size() && historyRemoved == history, "Removal counts changed within the transaction");
                }
                db.setTransactionSuccessful();
                return "RETIRED_FIXTURES mode=" + mode + " whitelist=" + fixtures.size() + " present=" + present.size()
                        + " alreadyAbsent=" + (fixtures.size() - present.size()) + " recent=" + history
                        + " removed=" + removed + " recentRemoved=" + historyRemoved;
            } finally {
                db.endTransaction();
            }
        }
    }

    private static List<Fixture> parse(Context context, String encoded) throws Exception {
        require(encoded != null && encoded.length() <= 48_000 && encoded.matches("[A-Za-z0-9_-]+"),
                "Provide the snapshot rows as unpadded URL-safe Base64 in retire_test_fixtures_rows");
        JSONArray rows = new JSONArray(new String(Base64.decode(encoded, Base64.URL_SAFE | Base64.NO_WRAP), StandardCharsets.UTF_8));
        require(rows.length() > 0 && rows.length() <= 100, "Use a nonempty fixture whitelist of at most 100 rows");
        List<Fixture> all = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            Fixture item = new Fixture(row.getString("id"), row.getString("title"), row.getString("uri"));
            require(item.id().matches("[0-9a-f]{64}") && ids.add(item.id()), "Invalid or duplicate fixture ID at entry " + (i + 1));
            require(isFixtureUri(context, item), "Source or filename is outside the QA fixture namespaces at entry " + (i + 1));
            all.add(item);
        }
        return all;
    }

    private static boolean isFixtureUri(Context context, Fixture item) {
        Uri uri = Uri.parse(item.uri());
        List<String> path = uri.getPathSegments();
        if (!"content".equals(uri.getScheme()) || uri.getQuery() != null || uri.getFragment() != null || path.size() != 4
                || !"tree".equals(path.get(0)) || !"document".equals(path.get(2))) return false;
        String root = DocumentsContract.getTreeDocumentId(uri), document = DocumentsContract.getDocumentId(uri);
        if (NetworkMusicSource.authority(context).equals(uri.getAuthority())) {
            if (!root.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) return false;
            String file = switch (item.title()) {
                case "网络曲目" -> "网络曲目.wav";
                case "网络曲目二" -> "网络曲目二.flac";
                default -> "";
            };
            return !file.isEmpty() && (document.equals(root + "/" + file) || document.equals(root + "/网络 音乐/" + file));
        }
        return "com.android.externalstorage.documents".equals(uri.getAuthority()) && "primary:Music".equals(root)
                && item.title().matches("silent-(?:44100|48000|96000|192000|352800|384000|705600|768000)-(?:16|24)")
                && document.equals("primary:Music/RLP-Silent/" + item.title() + ".wav");
    }

    private static long count(SQLiteDatabase db, String sql, String... args) {
        return DatabaseUtils.longForQuery(db, sql, args);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
