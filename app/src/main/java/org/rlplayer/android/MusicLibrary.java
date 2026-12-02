package org.rlplayer.android;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MusicLibrary {
    private static final int FILE = 0;
    private static final int DIRECTORY = 1;
    private static final int MAX_SCAN_ITEMS = 100_000;
    private static final int WAV_BATCH = 8, WAV_ATTEMPT_LIMIT = 3;
    private static final long WAV_RETRY_MS = 6 * 60 * 60 * 1000L;
    private static final int WAV_METADATA_VERSION = 1, WAV_UNAVAILABLE = -1;
    private static final String WAV_ROWS = "(lower(t.mime) IN ('audio/wav','audio/wave','audio/x-wav','audio/vnd.wave','audio/x-pn-wav')"
            + " OR lower(t.uri) LIKE '%.wav' OR lower(t.uri) LIKE '%.wave' OR lower(t.uri) LIKE '%.rf64' ) AND t.cue_start75<0";
    private static final String[] CHILD_COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
    private static final String TRACK_FIELDS = "t.id,COALESCE((SELECT s.uri FROM source_tracks s JOIN sources p ON p.uri=s.source "
            + "WHERE s.track=t.id ORDER BY p.kind LIMIT 1),t.uri),t.title,t.artist,t.album,t.duration,t.rate,t.bits,t.mime,t.artwork,"
            + "t.album_artist,t.track_number,t.disc_number,t.compilation,t.dsd_rate,t.dsd_level,t.source_name,t.cue_start75,t.cue_end75,t.cue_group";
    private static final String AVAILABLE = "t.hidden=0 AND EXISTS(SELECT 1 FROM source_tracks s WHERE s.track=t.id)";
    private static MusicLibrary singleton;
    public static final Comparator<Track> ALBUM_ORDER = Comparator
            .comparingInt((Track track) -> track.discNumber == 0 ? 1 : track.discNumber)
            .thenComparingInt(track -> track.trackNumber == 0 ? Integer.MAX_VALUE : track.trackNumber)
            .thenComparing(track -> track.title, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(track -> track.id);

    public static synchronized MusicLibrary get(Context context) {
        if (singleton == null) singleton = new MusicLibrary(context, "music-library.db", true);
        return singleton;
    }

    public static final class Track {
        public final String id, title, artist, album, mimeType, albumArtist, sourceName;
        public final Uri uri, artwork;
        public final long durationMs, cueStart75, cueEnd75;
        private final String cueGroup;
        public final int sampleRate, bitsPerSample, trackNumber, discNumber, sourceDsdRate, sourceDsdLevel;
        public final boolean compilation;
        final PublisherCoverCatalog.Identity publisherIdentity;

        Track(String id, Uri uri, String title, String artist, String album, long durationMs,
              int sampleRate, int bitsPerSample, String mimeType, Uri artwork) {
            this(id, uri, title, artist, album, durationMs, sampleRate, bitsPerSample, mimeType, artwork, "", 0, 0, false, 0, 0);
        }

        Track(String id, Uri uri, String title, String artist, String album, long durationMs,
              int sampleRate, int bitsPerSample, String mimeType, Uri artwork, String albumArtist,
              int trackNumber, int discNumber, boolean compilation, int sourceDsdRate, int sourceDsdLevel) {
            this(id, uri, title, artist, album, durationMs, sampleRate, bitsPerSample, mimeType, artwork, albumArtist,
                    trackNumber, discNumber, compilation, sourceDsdRate, sourceDsdLevel, fileName(uri));
        }

        Track(String id, Uri uri, String title, String artist, String album, long durationMs,
              int sampleRate, int bitsPerSample, String mimeType, Uri artwork, String albumArtist,
              int trackNumber, int discNumber, boolean compilation, int sourceDsdRate, int sourceDsdLevel, String sourceName) {
            this(id, uri, title, artist, album, durationMs, sampleRate, bitsPerSample, mimeType, artwork,
                    albumArtist, trackNumber, discNumber, compilation, sourceDsdRate, sourceDsdLevel, sourceName,
                    -1, -1);
        }

        Track(String id, Uri uri, String title, String artist, String album, long durationMs,
              int sampleRate, int bitsPerSample, String mimeType, Uri artwork, String albumArtist,
              int trackNumber, int discNumber, boolean compilation, int sourceDsdRate, int sourceDsdLevel,
              String sourceName, long cueStart75, long cueEnd75) {
            this(id, uri, title, artist, album, durationMs, sampleRate, bitsPerSample, mimeType, artwork,
                    albumArtist, trackNumber, discNumber, compilation, sourceDsdRate, sourceDsdLevel, sourceName,
                    cueStart75, cueEnd75, "");
        }

        private Track(String id, Uri uri, String title, String artist, String album, long durationMs,
                      int sampleRate, int bitsPerSample, String mimeType, Uri artwork, String albumArtist,
                      int trackNumber, int discNumber, boolean compilation, int sourceDsdRate, int sourceDsdLevel,
                      String sourceName, long cueStart75, long cueEnd75, String cueGroup) {
            this.id = id;
            this.uri = uri;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.durationMs = durationMs;
            this.cueStart75 = cueStart75;
            this.cueEnd75 = cueEnd75;
            this.cueGroup = cueGroup;
            this.sampleRate = sampleRate;
            this.bitsPerSample = bitsPerSample;
            this.mimeType = mimeType;
            this.artwork = artwork;
            this.albumArtist = albumArtist;
            this.trackNumber = trackNumber;
            this.discNumber = discNumber;
            this.compilation = compilation;
            this.sourceDsdRate = sourceDsdRate;
            this.sourceDsdLevel = sourceDsdLevel;
            this.sourceName = sourceName.isEmpty() ? fileName(uri) : sourceName;
            publisherIdentity = PublisherCoverCatalog.lookup(title, artist, album, albumArtist,
                    durationMs, trackNumber, discNumber);
        }

        String displayArtist() {
            return publisherIdentity != null && PublisherCoverCatalog.missingTag(artist, "未知艺人", "unknown artist")
                    ? publisherIdentity.artist : artist;
        }

        String displayAlbum() {
            return publisherIdentity != null && PublisherCoverCatalog.missingTag(album, "未知专辑", "unknown album")
                    ? publisherIdentity.album : album;
        }

        public boolean isCueTrack() { return cueStart75 >= 0; }

        public String albumKey() {
            if (isCueTrack() && !cueGroup.isEmpty()) return "cue:" + cueGroup;
            if (PublisherCoverCatalog.missingTag(album, "未知专辑", "unknown album")) return id;

            String folder = coverFolder();
            String leaf = folder.substring(folder.lastIndexOf('/') + 1);
            boolean same = album.equals(leaf) || MetadataProvider.normalize(album).equals(MetadataProvider.normalize(leaf));
            if (!same
                    && folder.lastIndexOf('/') >= 0
                    && leaf.toLowerCase(Locale.ROOT).matches("(disc|disk|cd)[ _.-]*[0-9]+")) {
                folder = folder.substring(0, folder.lastIndexOf('/'));
                leaf = folder.substring(folder.lastIndexOf('/') + 1);
                same = album.equals(leaf) || MetadataProvider.normalize(album).equals(MetadataProvider.normalize(leaf));
            }
            String identity = "";
            if (!same) {
                if (!PublisherCoverCatalog.missingTag(albumArtist, "未知艺人", "unknown artist")) {
                    identity = MetadataProvider.normalize(albumArtist);
                } else if (compilation) {
                    identity = "various artists";
                } else {
                    identity = MetadataProvider.normalize(displayArtist());
                    if (PublisherCoverCatalog.missingTag(identity, "未知艺人", "unknown artist")) return id;
                }
            }
            // Match SQLite NOCASE for the album lookup, including non-ASCII titles.
            StringBuilder key = new StringBuilder(album.trim());
            for (int i = 0; i < key.length(); i++) {
                char ch = key.charAt(i);
                if (ch >= 'A' && ch <= 'Z') key.setCharAt(i, (char) (ch + ('a' - 'A')));
            }
            return key + "\0" + identity + '\0' + folder;
        }

        String coverFolder() {
            String document = "file".equals(uri.getScheme()) ? uri.getPath() : uri.getLastPathSegment();
            if (document != null) document = document.replace('\\', '/');
            int slash = document == null ? -1 : document.lastIndexOf('/');
            if (slash < 0) return "";
            return (uri.getAuthority() == null ? "" : uri.getAuthority()) + (slash == 0 ? "/" : document.substring(0, slash));
        }
    }

    public static final class Playlist {
        public final String id, name;
        public final int count;

        Playlist(String id, String name, int count) {
            this.id = id;
            this.name = name;
            this.count = count;
        }
    }

    public static final class ScanState {
        public final boolean running;
        public final int visited, imported;
        public final String message;

        ScanState(boolean running, int visited, int imported, String message) {
            this.running = running;
            this.visited = visited;
            this.imported = imported;
            this.message = message;
        }
    }

    private record ScanProgress(boolean running, int visited, int imported, int failed, String text, String detail) {
        ScanState display() {
            String message;
            if (text == null) {
                message = UiStrings.f("扫描完成，发现 %1$s 首音频。", imported);
                if (failed > 0) message += UiStrings.f(" %1$s 个来源未读完。", failed) + UiStrings.nativeError(detail);
            } else message = UiStrings.t(text);
            return new ScanState(running, visited, imported, message);
        }
    }

    private final Context context;
    private final ContentResolver resolver;
    private final Store store;
    private final File artworkDir;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile ScanProgress scan = new ScanProgress(false, 0, 0, 0, "", "");
    private long generation;
    private Future<?> job, metadataJob;
    private final boolean automaticMetadata;
    private final Runnable metadataTick = this::startMetadataBatch;
    private volatile long metadataRevision;
    private long metadataGeneration;

    MusicLibrary(Context context, String name) { this(context, name, false); }

    private MusicLibrary(Context context, String name, boolean automaticMetadata) {
        this.context = context.getApplicationContext();
        resolver = this.context.getContentResolver();
        store = new Store(this.context, name);
        artworkDir = new File(this.context.getFilesDir(), name + "-art");
        this.automaticMetadata = automaticMetadata;
        scheduleMetadata(400);
    }

    record Tags(String title,String artist,String album,String albumArtist) {
        static Tags of(Track t) { return new Tags(t.title,t.artist,t.album,t.albumArtist); }
        String summary(){return "曲名 · "+title+"\n艺人 · "+artist+"\n专辑 · "+album+"\n专辑艺人 · "+albumArtist;}
    }

    Tags original(String id) {
        try(var r=store.getReadableDatabase().rawQuery("SELECT title,artist,album,album_artist FROM tracks WHERE id=?",new String[]{id})) {
            if(!r.moveToFirst())throw new IllegalStateException("歌曲已从曲库移除");
            return new Tags(r.getString(0),r.getString(1),r.getString(2),r.getString(3));
        }
    }

    // The view is created on the first edit. No metadata migration on application upgrade.
    private String displayTracks() {
        store.getReadableDatabase();
        return store.edited ? "visible_tracks" : "tracks";
    }

    synchronized void editTags(String id,Tags expected,Tags replacement) {
        SQLiteDatabase db=store.getWritableDatabase();
        db.beginTransaction();
        try {
            Track existing=trackById(id);
            if(existing==null || !Tags.of(existing).equals(expected))throw new IllegalStateException("曲目资料已变化，请重新预览");
            db.execSQL("CREATE TABLE IF NOT EXISTS track_edits(id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,"
                    +"title TEXT NOT NULL,artist TEXT NOT NULL,album TEXT NOT NULL,album_artist TEXT NOT NULL)");
            db.execSQL("CREATE VIEW IF NOT EXISTS visible_tracks AS SELECT t.id,t.uri,COALESCE(e.title,t.title) AS title,"
                    +"COALESCE(e.artist,t.artist) AS artist,COALESCE(e.album,t.album) AS album,"
                    +"COALESCE(e.album_artist,t.album_artist) AS album_artist,t.duration,t.rate,t.bits,t.mime,t.artwork,"
                    +"t.track_number,t.disc_number,t.compilation,t.dsd_rate,t.dsd_level,t.source_name,t.cue_start75,t.cue_end75,"
                    +"t.cue_group,t.hidden FROM tracks t LEFT JOIN track_edits e ON e.id=t.id");
            if(replacement==null || replacement.equals(original(id)))db.delete("track_edits","id=?",new String[]{id});
            else db.execSQL("INSERT OR REPLACE INTO track_edits VALUES(?,?,?,?,?)",
                    new Object[]{id,replacement.title(),replacement.artist(),replacement.album(),replacement.albumArtist()});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        store.updateEdits(db);
        metadataRevision++;
        changed();
    }

    synchronized void committedTags(String id, Tags expected, Tags written) {
        SQLiteDatabase db=store.getWritableDatabase();
        db.beginTransaction();
        try{
            Track t=trackById(id);
            if(t!=null&&Tags.of(t).equals(expected)&&store.edited)
                db.delete("track_edits","id=?",new String[]{id});
            db.execSQL("UPDATE tracks SET title=?,artist=?,album=?,album_artist=?,modified=0 WHERE id=?",
                    new Object[]{written.title(),written.artist(),written.album(),written.albumArtist(),id});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        store.updateEdits(db);
        metadataRevision++;
        changed();
    }

    List<Track> editedTracks(){
        if(!displayTracks().equals("visible_tracks"))return Collections.emptyList();
        return queryTracks("FROM tracks t WHERE "+AVAILABLE+" AND EXISTS(SELECT 1 FROM track_edits e WHERE e.id=t.id)");
    }

    public long metadataRevision() { return metadataRevision; }

    public Track trackById(String id) {
        if (id == null) return null;
        try (Cursor row = store.getReadableDatabase().rawQuery("SELECT " + TRACK_FIELDS
                + " FROM "+displayTracks()+" t WHERE t.id=? AND " + AVAILABLE, new String[]{id})) {
            return row.moveToFirst() ? readTrack(row, 0) : null;
        }
    }

    public List<Track> refreshQueueMetadata(List<Track> queue) {
        if (queue.isEmpty()) return queue;
        Set<String> distinct = new LinkedHashSet<>();
        for (Track track : queue) distinct.add(track.id);
        List<String> ids = new ArrayList<>(distinct);
        Map<String, Track> fresh = new HashMap<>();
        for (int offset = 0; offset < ids.size(); offset += 400) {
            List<String> batch = ids.subList(offset, Math.min(offset + 400, ids.size()));
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
            for (Track track : queryTracks("FROM tracks t WHERE " + AVAILABLE + " AND t.id IN (" + placeholders + ")",
                    batch.toArray(new String[0]))) fresh.put(track.id, track);
        }
        List<Track> result = new ArrayList<>(queue.size());
        for (Track track : queue) result.add(fresh.getOrDefault(track.id, track));
        return result;
    }

    public ScanState scanState() { return scan.display(); }
    public void addListener(Runnable listener) { listeners.add(listener); }
    public void removeListener(Runnable listener) { listeners.remove(listener); }

    public List<Track> tracks() {
        return queryTracks("FROM tracks t WHERE " + AVAILABLE + " ORDER BY t.title COLLATE NOCASE,t.id");
    }

    List<Track> findVersions(String title) {
        return queryTracks("FROM tracks t WHERE " + AVAILABLE + " AND instr(lower(t.title), lower(?))>0"
                + " ORDER BY t.title COLLATE NOCASE,t.id LIMIT 100", title);
    }

    boolean largeCatalog() {
        try(Cursor cursor=store.getReadableDatabase().rawQuery("SELECT 1 FROM source_tracks LIMIT 1 OFFSET 500",null)){
            return cursor.moveToFirst();
        }
    }

    Object scanRevision() { return scan; }

    boolean hasTracks() {
        try (Cursor rows = store.getReadableDatabase().rawQuery("SELECT 1 FROM tracks t WHERE " + AVAILABLE + " LIMIT 1", null)) {
            return rows.moveToFirst();
        }
    }

    public List<Track> favorites() {
        return queryTracks("FROM favorites f JOIN tracks t ON t.id=f.track WHERE " + AVAILABLE
                + " ORDER BY f.added DESC,t.id");
    }

    public List<Track> recent() {
        return recent(-1);
    }

    List<Track> recent(int limit) {
        return queryTracks("FROM recent r JOIN tracks t ON t.id=r.track WHERE " + AVAILABLE
                + " ORDER BY r.played DESC,t.id LIMIT ?", Integer.toString(limit));
    }

    public List<Track> playlistTracks(String id) {
        return queryTracks("FROM playlist_items p JOIN tracks t ON t.id=p.track WHERE p.list=? AND "
                + AVAILABLE + " ORDER BY p.position,t.id", id);
    }

    public List<Track> albumTracks(Track seed) {
        String key = seed.albumKey();
        if (key.equals(seed.id)) {
            Track current = trackById(seed.id);
            return current == null ? java.util.Collections.emptyList() : java.util.Collections.singletonList(current);
        }
        List<Track> result;
        if (seed.isCueTrack() && !seed.cueGroup.isEmpty()) {
            result = queryTracks("FROM tracks t WHERE " + AVAILABLE + " AND t.cue_group=?", seed.cueGroup);
        } else {
            result = queryTracks("FROM tracks t WHERE " + AVAILABLE + " AND trim(t.album)=? COLLATE NOCASE", seed.album.trim());
        }
        result.removeIf(track -> !key.equals(track.albumKey()));
        result.sort(ALBUM_ORDER);
        return result;
    }

    private List<Track> queryTracks(String query, String... args) {
        List<Track> result = new ArrayList<>();
        try (Cursor rows = store.getReadableDatabase().rawQuery("SELECT " + TRACK_FIELDS + " " + query.replace("tracks t ",displayTracks()+" t "), args)) {
            while (rows.moveToNext()) result.add(readTrack(rows, 0));
        }
        return result;
    }

    private Track readTrack(Cursor row, int offset) {
        String filename = row.getString(offset + 9);
        File artwork = filename.isEmpty() ? null : new File(artworkDir, filename);
        Uri cover = artwork != null && artwork.isFile() ? Uri.fromFile(artwork) : null;
        return new Track(row.getString(offset), Uri.parse(row.getString(offset + 1)), row.getString(offset + 2),
                row.getString(offset + 3), row.getString(offset + 4), row.getLong(offset + 5),
                row.getInt(offset + 6), row.getInt(offset + 7), row.getString(offset + 8),
                cover, row.getString(offset + 10), row.getInt(offset + 11), row.getInt(offset + 12),
                row.getInt(offset + 13) != 0, row.getInt(offset + 14), row.getInt(offset + 15), row.getString(offset + 16),
                row.getLong(offset + 17), row.getLong(offset + 18), row.getString(offset + 19));
    }

    static final class PlaybackCheckpoint {
        final List<Track> tracks;
        final List<Integer> order;
        final int selected, repeat, multiplier, absoluteRate;
        final long position;
        final boolean shuffle;
        final String preset, effects;

        PlaybackCheckpoint(List<Track> tracks, List<Integer> order, int selected, long position, int repeat,
                           boolean shuffle, int multiplier, int absoluteRate, String preset, String effects) {
            this.tracks = tracks;
            this.order = order;
            this.selected = selected;
            this.position = position;
            this.repeat = repeat;
            this.shuffle = shuffle;
            this.multiplier = multiplier;
            this.absoluteRate = absoluteRate;
            this.preset = preset;
            this.effects = effects;
        }
    }

    void savePlayback(PlaybackCheckpoint checkpoint, boolean structure) {
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            if (structure) {
                db.delete("playback_queue", null, null);
                int[] playOrder = new int[checkpoint.tracks.size()];
                for (int index = 0; index < checkpoint.order.size(); index++) {
                    playOrder[checkpoint.order.get(index)] = index;
                }
                try (SQLiteStatement insert = db.compileStatement("INSERT INTO playback_queue(slot,track,play_order) VALUES(?,?,?)")) {
                    for (int slot = 0; slot < checkpoint.tracks.size(); slot++) {
                        insert.bindLong(1, slot);
                        insert.bindString(2, checkpoint.tracks.get(slot).id);
                        insert.bindLong(3, checkpoint.shuffle ? playOrder[slot] : slot);
                        insert.executeInsert();
                    }
                }
            }
            db.execSQL("INSERT OR REPLACE INTO playback_session"
                            + "(id,selected,position,repeat_mode,shuffle,multiplier,absolute_rate,preset,effects) VALUES(1,?,?,?,?,?,?,?,?)",
                    new Object[]{checkpoint.selected, checkpoint.position, checkpoint.repeat, checkpoint.shuffle ? 1 : 0,
                            checkpoint.multiplier, checkpoint.absoluteRate, checkpoint.preset, checkpoint.effects});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    PlaybackCheckpoint restoration() {
        SQLiteDatabase db = store.getReadableDatabase();
        try (Cursor session = db.rawQuery("SELECT selected,position,repeat_mode,shuffle,multiplier,absolute_rate,preset,effects "
                + "FROM playback_session WHERE id=1", null)) {
            if (!session.moveToFirst()) return null;
            int savedSelection = session.getInt(0);
            int selected = -1;
            int fallback = -1;
            List<Track> tracks = new ArrayList<>();
            List<Integer> sort = new ArrayList<>();
            try (Cursor entries = db.rawQuery("SELECT q.slot,q.play_order," + TRACK_FIELDS
                    + " FROM playback_queue q JOIN "+displayTracks()+" t ON t.id=q.track WHERE " + AVAILABLE
                    + " ORDER BY q.slot", null)) {
                while (entries.moveToNext()) {
                    int slot = entries.getInt(0);
                    if (slot == savedSelection) selected = tracks.size();
                    if (slot >= savedSelection && fallback < 0) fallback = tracks.size();
                    tracks.add(readTrack(entries, 2));
                    sort.add(entries.getInt(1));
                }
            }
            if (tracks.isEmpty()) return null;
            boolean shuffle = session.getInt(3) != 0;
            List<Integer> order = new ArrayList<>();
            if (shuffle) {
                for (int index = 0; index < tracks.size(); index++) order.add(index);
                order.sort(Comparator.comparingInt(sort::get));
            }
            long position = selected < 0 ? 0 : session.getLong(1);
            if (selected < 0) selected = fallback < 0 ? tracks.size() - 1 : fallback;
            return new PlaybackCheckpoint(tracks, order, selected, position, session.getInt(2), shuffle,
                    session.getInt(4), session.getInt(5), session.getString(6), session.getString(7));
        }
    }

    public boolean isFavorite(String id) {
        try (Cursor row = store.getReadableDatabase().rawQuery("SELECT 1 FROM favorites WHERE track=?", new String[]{id})) {
            return row.moveToFirst();
        }
    }

    public void setFavorite(String id, boolean marked) {
        SQLiteDatabase db = store.getWritableDatabase();
        if (marked) db.execSQL("INSERT OR IGNORE INTO favorites(track,added) SELECT id,? FROM tracks WHERE id=?",
                new Object[]{System.currentTimeMillis(), id});
        else db.delete("favorites", "track=?", new String[]{id});
        changed();
    }

    public boolean toggleFavorite(String id) {
        SQLiteDatabase db = store.getWritableDatabase();
        boolean marked;
        db.beginTransaction();
        try {
            marked = db.delete("favorites", "track=?", new String[]{id}) == 0;
            if (marked) {
                db.execSQL("INSERT OR IGNORE INTO favorites(track,added) SELECT id,? FROM tracks WHERE id=?",
                        new Object[]{System.currentTimeMillis(), id});
                marked = isFavorite(id);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        changed();
        return marked;
    }

    void recordPlayback(String id) {
        SQLiteDatabase db = store.getWritableDatabase();
        db.execSQL("INSERT OR REPLACE INTO recent(track,played) SELECT id,? FROM tracks WHERE id=?",
                new Object[]{System.currentTimeMillis(), id});
        db.execSQL("DELETE FROM recent WHERE track NOT IN (SELECT track FROM recent ORDER BY played DESC LIMIT 256)");
        changed();
    }

    public List<Playlist> playlists() {
        return playlists(-1);
    }

    List<Playlist> playlists(int limit) {
        List<Playlist> result = new ArrayList<>();
        try (Cursor rows = store.getReadableDatabase().rawQuery(
                "SELECT p.id,p.name,(SELECT count(*) FROM playlist_items i JOIN tracks t ON t.id=i.track"
                        + " WHERE i.list=p.id AND " + AVAILABLE + ") FROM playlists p"
                        + " ORDER BY p.name COLLATE NOCASE,p.created,p.id LIMIT ?", new String[]{Integer.toString(limit)})) {
            while (rows.moveToNext()) result.add(new Playlist(rows.getString(0), rows.getString(1), rows.getInt(2)));
        }
        return result;
    }

    public String createPlaylist(String name) {
        String id = UUID.randomUUID().toString();
        store.getWritableDatabase().execSQL("INSERT INTO playlists(id,name,created) VALUES(?,?,?)",
                new Object[]{id, playlistName(name), System.currentTimeMillis()});
        changed();
        return id;
    }

    public String createPlaylistWithTrack(String name, String trackId) {
        String id = UUID.randomUUID().toString();
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            db.execSQL("INSERT INTO playlists(id,name,created) VALUES(?,?,?)",
                    new Object[]{id, playlistName(name), System.currentTimeMillis()});
            if (appendPlaylistTracks(db, id, java.util.Collections.singletonList(trackId)) == 0)
                throw new IllegalArgumentException(UiStrings.t("该曲目不在本机曲库"));
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        changed();
        return id;
    }

    public void renamePlaylist(String id, String name) {
        store.getWritableDatabase().execSQL("UPDATE playlists SET name=? WHERE id=?", new Object[]{playlistName(name), id});
        changed();
    }

    public void deletePlaylist(String id) {
        store.getWritableDatabase().delete("playlists", "id=?", new String[]{id});
        changed();
    }

    static final int PLAYLIST_PICKER_PAGE_SIZE = 50;

    static final class PlaylistChoice {
        final String id, title, artist, album;
        final boolean existing;

        PlaylistChoice(Cursor row) {
            id = row.getString(0);
            title = row.getString(1);
            artist = row.getString(2);
            album = row.getString(3);
            existing = row.getInt(4) != 0;
        }
    }

    List<PlaylistChoice> playlistChoices(String playlist, String query, int offset, android.os.CancellationSignal cancel) {
        String contains = "instr(lower(t.title),lower(?))>0 OR instr(lower(t.artist),lower(?))>0 "
                + "OR instr(lower(t.album),lower(?))>0 OR instr(lower(t.album_artist),lower(?))>0";
        String sql = "SELECT t.id,t.title,t.artist,t.album,"
                + "EXISTS(SELECT 1 FROM playlist_items p WHERE p.list=? AND p.track=t.id)"
                + " FROM "+displayTracks()+" t WHERE " + AVAILABLE + (query.isEmpty() ? "" : " AND (" + contains + ")")
                + " ORDER BY t.title COLLATE NOCASE,t.id LIMIT " + (PLAYLIST_PICKER_PAGE_SIZE + 1) + " OFFSET ?";
        String page = Integer.toString(offset);
        String[] args = query.isEmpty() ? new String[]{playlist, page}
                : new String[]{playlist, query, query, query, query, page};
        List<PlaylistChoice> result = new ArrayList<>(PLAYLIST_PICKER_PAGE_SIZE + 1);
        try (Cursor cursor = store.getReadableDatabase().rawQuery(sql, args, cancel)) {
            while (cursor.moveToNext()) result.add(new PlaylistChoice(cursor));
        }
        return result;
    }

    public boolean addToPlaylist(String id, String trackId) {
        return addToPlaylist(id, java.util.Collections.singletonList(trackId)) != 0;
    }

    int addToPlaylist(String id, List<String> trackIds) {
        if (trackIds.isEmpty()) return 0;
        SQLiteDatabase db = store.getWritableDatabase();
        int added;
        db.beginTransactionNonExclusive();
        try {
            added = appendPlaylistTracks(db, id, trackIds);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (added > 0) changed();
        return added;
    }

    private static int appendPlaylistTracks(SQLiteDatabase db, String id, List<String> trackIds) {
        long position = android.database.DatabaseUtils.longForQuery(db,
                "SELECT COALESCE(MAX(position)+1,0) FROM playlist_items WHERE list=?", new String[]{id});
        int added = 0;
        try (android.database.sqlite.SQLiteStatement insert = db.compileStatement(
                "INSERT OR IGNORE INTO playlist_items(list,track,position) "
                        + "SELECT l.id,t.id,? FROM playlists l JOIN tracks t ON t.id=? WHERE l.id=? AND " + AVAILABLE)) {
            insert.bindString(3, id);
            for (String trackId : trackIds) {
                insert.bindLong(1, position);
                insert.bindString(2, trackId);
                if (insert.executeInsert() != -1) {
                    position++;
                    added++;
                }
            }
        }
        return added;
    }

    public void removeFromPlaylist(String id, String trackId) {
        store.getWritableDatabase().delete("playlist_items", "list=? AND track=?", new String[]{id, trackId});
        changed();
    }

    public void moveInPlaylist(String id, int from, int to) {
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            List<String> order = new ArrayList<>();
            try (Cursor rows = db.rawQuery("SELECT t.id FROM playlist_items p JOIN tracks t ON t.id=p.track"
                    + " WHERE p.list=? AND " + AVAILABLE + " ORDER BY p.position,t.id", new String[]{id})) {
                while (rows.moveToNext()) order.add(rows.getString(0));
            }
            if (from < 0 || to < 0 || from >= order.size() || to >= order.size() || from == to) return;
            order.add(to, order.remove(from));
            for (int index = 0; index < order.size(); index++) {
                db.execSQL("UPDATE playlist_items SET position=? WHERE list=? AND track=?",
                        new Object[]{index, id, order.get(index)});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        changed();
    }

    public void removeTrack(String id) {
        store.getWritableDatabase().execSQL("UPDATE tracks SET hidden=1 WHERE id=?", new Object[]{id});
        synchronized (this) { metadataRevision++; }
        changed();
    }

    public void importFiles(List<Uri> uris, int flags) {
        List<Uri> input = new ArrayList<>(uris);
        if (!input.isEmpty()) startScan(input, FILE, flags);
    }

    public void importDirectory(Uri tree, int flags) {
        if (tree != null) startScan(java.util.Collections.singletonList(tree), DIRECTORY, flags);
    }

    void scanNetworkDirectory(String id) {
        if (NetworkMusicSource.exists(context, id)) importDirectory(NetworkMusicSource.tree(context, id), 0);
    }

    synchronized void removeNetworkDirectory(String id, java.util.function.Consumer<Boolean> complete) {
        cancelScan();
        worker.execute(() -> {
            boolean removed = false;
            try {
                SQLiteDatabase db = store.getWritableDatabase();
                db.beginTransaction();
                try {
                    db.delete("sources", "uri=?", new String[]{NetworkMusicSource.tree(context, id).toString()});
                    if (NetworkMusicSource.forget(context, id)) {
                        db.setTransactionSuccessful();
                        removed = true;
                    }
                } finally { db.endTransaction(); }
            } catch (RuntimeException failure) {
                removed = false;
            }
            if (removed) {
                synchronized (MusicLibrary.this) { metadataRevision++; }
                changed();
            }
            boolean saved = removed;
            main.post(() -> complete.accept(saved));
        });
    }

    public void rescan() { startScan(null, FILE, 0); }

    public synchronized void cancelScan() {
        if (job == null || !scan.running) return;
        ++generation;
        job.cancel(true);
        job = null;
        scan = new ScanProgress(false, scan.visited, scan.imported, 0, "已取消扫描，已导入的曲目保留。", "");
        changed();
        scheduleMetadata(400);
    }

    private synchronized void startScan(List<Uri> input, int kind, int flags) {
        if (job != null) job.cancel(true);
        main.removeCallbacks(metadataTick);
        ++metadataGeneration;
        if (metadataJob != null) metadataJob.cancel(true);
        metadataJob = null;
        long current = ++generation;
        scan = new ScanProgress(true, 0, 0, 0, "正在读取音乐文件…", "");
        job = worker.submit(() -> scan(current, input, kind, flags));
        changed();
    }

    private void scan(long current, List<Uri> input, int kind, int flags) {
        Counter counter = new Counter();
        String failure = "";
        try {
            if (!artworkDir.isDirectory() && !artworkDir.mkdirs()) throw new IOException(UiStrings.t("无法保存封面目录"));
            List<Source> sources = new ArrayList<>();
            if (input == null) {
                // A manual rescan can recover after restoring permission or reinserting storage.
                store.getWritableDatabase().execSQL("UPDATE tracks SET wav_meta_version=0,wav_meta_attempts=0,wav_meta_after=0"
                        + " WHERE id IN (SELECT t.id FROM tracks t WHERE " + WAV_ROWS + " AND t.wav_meta_version<1)");
            }
            if (input != null) {
                for (Uri uri : input) sources.add(new Source(uri, kind));
            } else {
                try (Cursor rows = store.getReadableDatabase().rawQuery("SELECT uri,kind FROM sources ORDER BY uri", null)) {
                    while (rows.moveToNext()) sources.add(new Source(Uri.parse(rows.getString(0)), rows.getInt(1)));
                }
            }
            for (Source source : sources) {
                checkInterrupted();
                try {
                    if (input != null) {
                        persist(source.uri, flags);
                        store.getWritableDatabase().execSQL("INSERT OR IGNORE INTO sources(uri,kind) VALUES(?,?)",
                                new Object[]{source.uri.toString(), source.kind});
                    }
                    if (source.kind == DIRECTORY) scanDirectory(source.uri, current, counter);
                    else scanFile(source.uri, current, counter, input != null);
                } catch (OperationCanceledException stopped) {
                    throw stopped;
                } catch (Exception ex) {
                    counter.failed++;
                    failure = detail(ex);
                }
                if (counter.visited >= MAX_SCAN_ITEMS) throw new IOException(UiStrings.t("已达到单次扫描的文件数量上限"));
            }
        } catch (OperationCanceledException stopped) {
            return;
        } catch (Exception ex) {
            counter.failed++;
            failure = detail(ex);
        }
        publish(current, false, counter, null, failure);
    }

    private synchronized void scheduleMetadata(long delay) {
        if (!automaticMetadata || delay < 0) return;
        main.removeCallbacks(metadataTick);
        main.postDelayed(metadataTick, delay);
    }

    private synchronized void startMetadataBatch() {
        if (scan.running || metadataJob != null) return;
        long ticket = ++metadataGeneration;
        metadataJob = worker.submit(() -> {
            long delay = -1;
            try {
                delay = repairWavMetadataBatch();
            } catch (OperationCanceledException canceled) {
                // A foreground library scan has priority. The next batch will resume pending rows.
            } catch (IOException | RuntimeException failure) {
                android.util.Log.w("RLPlayer", "WAV metadata backfill paused", failure);
            } finally {
                long next = delay;
                main.post(() -> {
                    synchronized (MusicLibrary.this) {
                        if (ticket != metadataGeneration) return;
                        metadataJob = null;
                        scheduleMetadata(next);
                    }
                });
            }
        });
    }

    // One bounded pass, returning the delay before the next due row (-1 when there is none).
    long repairWavMetadataBatch() throws IOException {
        checkInterrupted();
        SQLiteDatabase db = store.getWritableDatabase();
        long now = System.currentTimeMillis();
        long wait = nextMetadataDelay(db, now);
        if (wait != 0) return wait;
        if (!artworkDir.isDirectory() && !artworkDir.mkdirs() && !artworkDir.isDirectory()) {
            throw new IOException(UiStrings.t("无法保存封面目录"));
        }
        boolean updated = false;
        try (RandomAccessFile processLock = new RandomAccessFile(new File(artworkDir, "wav-metadata.lock"), "rw");
             FileLock lock = processLock.getChannel().tryLock()) {
            if (lock == null) return 15_000;
            List<MetadataRow> batch = new ArrayList<>();
            try (Cursor cursor = db.rawQuery("SELECT " + TRACK_FIELDS + ",t.size,t.modified,t.wav_meta_attempts FROM tracks t WHERE "
                    + AVAILABLE + " AND " + WAV_ROWS + " AND t.wav_meta_version=0 AND t.wav_meta_after<=?"
                    + " ORDER BY t.wav_meta_after,t.id LIMIT " + WAV_BATCH, new String[]{Long.toString(now)})) {
                while (cursor.moveToNext()) batch.add(new MetadataRow(readTrack(cursor, 0),
                        cursor.getLong(cursor.getColumnIndexOrThrow("size")),
                        cursor.getLong(cursor.getColumnIndexOrThrow("modified")),
                        cursor.getInt(cursor.getColumnIndexOrThrow("wav_meta_attempts"))));
            }
            for (MetadataRow row : batch) {
                checkInterrupted();
                updated |= repairWavMetadataRow(db, row);
            }
        } catch (OverlappingFileLockException busy) {
            return 15_000;
        } finally {
            if (updated) {
                synchronized (this) { metadataRevision++; }
                changed();
            }
        }
        long next = nextMetadataDelay(db, System.currentTimeMillis());
        return next == 0 ? 180 : next;
    }

    private static long nextMetadataDelay(SQLiteDatabase db, long now) {
        try (Cursor cursor = db.rawQuery("SELECT min(t.wav_meta_after) FROM tracks t WHERE "
                + AVAILABLE + " AND " + WAV_ROWS + " AND t.wav_meta_version=0", null)) {
            if (!cursor.moveToFirst() || cursor.isNull(0)) return -1;
            return Math.max(0, Math.min(WAV_RETRY_MS, cursor.getLong(0) - now));
        }
    }

    private static final class MetadataRow {
        final Track track;
        final long size, modified;
        final int attempts;

        MetadataRow(Track track, long size, long modified, int attempts) {
            this.track = track;
            this.size = size;
            this.modified = modified;
            this.attempts = attempts;
        }
    }

    private boolean repairWavMetadataRow(SQLiteDatabase db, MetadataRow row) throws IOException {
        Track old = row.track;
        Set<Uri> documents = new LinkedHashSet<>();
        documents.add(old.uri);
        try (Cursor cursor = db.rawQuery("SELECT s.uri FROM source_tracks s JOIN sources p ON p.uri=s.source "
                + "WHERE s.track=? ORDER BY p.kind,s.uri", new String[]{old.id})) {
            while (cursor.moveToNext()) documents.add(Uri.parse(cursor.getString(0)));
        }
        File picture = File.createTempFile("wav-repair-", ".jpg", artworkDir);
        boolean retained = false;
        try {
            AudioMetadata metadata = null;
            String sourceName = old.sourceName;
            for (Uri document : documents) {
                checkInterrupted();
                if (!ContentResolver.SCHEME_CONTENT.equals(document.getScheme())) continue;
                String name = resolvedFileName(document);
                AudioMetadata candidate;
                try {
                    candidate = AudioMetadata.read(context, document, withoutExtension(name), "audio/wav", picture);
                } catch (OperationCanceledException canceled) {
                    throw canceled;
                } catch (RuntimeException unavailable) {
                    checkInterrupted();
                    continue;
                }
                checkInterrupted();
                if (candidate.wavMetadataRead) {
                    metadata = candidate;
                    sourceName = name;
                    break;
                }
            }
            ContentValues entry = new ContentValues();
            if (metadata == null) {
                int attempts = row.attempts + 1;
                entry.put("wav_meta_attempts", attempts);
                entry.put("wav_meta_version", attempts >= WAV_ATTEMPT_LIMIT ? WAV_UNAVAILABLE : 0);
                entry.put("wav_meta_after", attempts >= WAV_ATTEMPT_LIMIT ? 0 : System.currentTimeMillis() + WAV_RETRY_MS);
            } else {
                if (!sourceName.isEmpty() && !sourceName.equals(old.sourceName)) entry.put("source_name", sourceName);
                if (!"audio/wav".equals(old.mimeType)) entry.put("mime", "audio/wav");
                if ((missing(old.title, "未命名音频") || old.title.equals(withoutExtension(sourceName))
                        || old.title.equals(withoutExtension(old.sourceName)))
                        && !metadata.title.isEmpty() && !metadata.title.equals(old.title)
                        && !metadata.title.equals(withoutExtension(sourceName))) entry.put("title", metadata.title);
                if (missing(old.artist, "未知艺术家", "未知艺人") && !metadata.artist.isEmpty()) entry.put("artist", metadata.artist);
                if (missing(old.album, "未知专辑") && !metadata.album.isEmpty()) entry.put("album", metadata.album);
                if (missing(old.albumArtist, "未知艺术家", "未知艺人") && !metadata.albumArtist.isEmpty()) {
                    entry.put("album_artist", metadata.albumArtist);
                }
                if (old.trackNumber == 0 && metadata.trackNumber > 0) entry.put("track_number", metadata.trackNumber);
                if (old.discNumber == 0 && metadata.discNumber > 0) entry.put("disc_number", metadata.discNumber);
                if (!old.compilation && metadata.compilation) entry.put("compilation", 1);
                if (old.durationMs == 0 && metadata.duration > 0) entry.put("duration", metadata.duration);
                if (old.sampleRate == 0 && metadata.sampleRate > 0) entry.put("rate", metadata.sampleRate);
                if (old.bitsPerSample == 0 && metadata.bits > 0) entry.put("bits", metadata.bits);
                if (old.artwork == null && picture.length() > 0 && picture.getName().equals(metadata.artwork)) {
                    entry.put("artwork", picture.getName());
                }
            }
            boolean changed = metadata != null && entry.size() != 0;
            if (metadata != null) {
                if (!sourceName.isEmpty()) entry.put("source_name", sourceName);
                entry.put("wav_meta_version", WAV_METADATA_VERSION);
                entry.put("wav_meta_attempts", 0);
                entry.put("wav_meta_after", 0);
            }
            checkInterrupted();
            int saved = db.update("tracks", entry, "id=? AND wav_meta_version=0 AND size=? AND modified=? AND EXISTS("
                    + "SELECT 1 FROM source_tracks WHERE track=tracks.id)", new String[]{old.id, Long.toString(row.size), Long.toString(row.modified)});
            retained = saved == 1 && entry.containsKey("artwork");
            return saved == 1 && changed;
        } finally {
            if (!retained) picture.delete();
        }
    }

    private String resolvedFileName(Uri document) {
        try (Cursor cursor = resolver.query(document, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String display = text(cursor, OpenableColumns.DISPLAY_NAME, "");
                if (!display.isEmpty()) return display;
            }
        } catch (OperationCanceledException canceled) {
            throw canceled;
        } catch (RuntimeException unavailable) {
            checkInterrupted();
            // A prior grant may have gone away or this provider may be offline.
        }
        return fileName(document);
    }

    private static String withoutExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static boolean missing(String value, String... placeholders) {
        String text = value.trim();
        if (text.isEmpty()) return true;
        for (String placeholder : placeholders) if (text.equals(placeholder)) return true;
        return false;
    }

    private void persist(Uri uri, int flags) {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) throw new SecurityException(UiStrings.t("请用系统文件选择器授权。"));
        if (NetworkMusicSource.owns(context, uri)
                && NetworkMusicSource.exists(context, NetworkMusicSource.location(uri).id())) return;
        if ((flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
            try {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // A provider may return an already persisted grant instead of a new one.
            }
        }
        boolean hasGrant = resolver.getPersistedUriPermissions().stream().anyMatch(permission -> {
            if (!permission.isReadPermission()) return false;
            Uri grant = permission.getUri();
            if (grant.equals(uri)) return true;
            return java.util.Objects.equals(grant.getAuthority(), uri.getAuthority())
                    && DocumentsContract.isTreeUri(grant) && DocumentsContract.isTreeUri(uri)
                    && DocumentsContract.isDocumentUri(context, uri)
                    && DocumentsContract.getTreeDocumentId(grant).equals(DocumentsContract.getTreeDocumentId(uri));
        });
        if (!hasGrant) throw new SecurityException(UiStrings.t("未获得长期读取权限，请重新通过系统文件选择器添加。"));
    }

    private void scanFile(Uri uri, long current, Counter counter, boolean reveal) throws IOException {
        Cursor result;
        try {
            result = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE,
                    Document.COLUMN_LAST_MODIFIED}, null, null, null);
        } catch (IllegalArgumentException unsupportedColumn) {
            result = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
        }
        try (Cursor row = result) {
            if (row == null || !row.moveToFirst()) throw new IOException(UiStrings.t("文件已移动或读取权限已失效"));
            String display = text(row, OpenableColumns.DISPLAY_NAME, "未命名音频");
            String mime = resolver.getType(uri);
            long size = number(row, OpenableColumns.SIZE, -1);
            long modified = number(row, Document.COLUMN_LAST_MODIFIED, 0);
            visit(uri, uri, display, mime == null ? "" : mime, size, modified, "file", reveal, current, counter, null);
        }
    }

    private boolean scanCloud(Uri tree, NetworkMusicSource.Saved cloud, long current, Counter counter) throws IOException {
        SQLiteDatabase db=store.getWritableDatabase();
        String pass=UUID.randomUUID().toString();
        long start=0;
        Set<String> paths=new HashSet<>();
        try(var transport=(BaiduMusicTransport)cloud.connection().connect(context)){
            do {
                checkInterrupted();
                BaiduMusicTransport.Batch page;
                try { page=transport.recursive(cloud.path(),start); }
                catch(IOException unavailable){
                    checkInterrupted();
                    if(start==0)return false; // Accounts without recursive access can still browse folders.
                    throw unavailable;
                }
                start=page.next();
                for(int offset=0;offset<page.files().size();offset+=80){
                    checkInterrupted();
                    db.beginTransactionNonExclusive();
                    try {
                        for(var item:page.files().subList(offset,Math.min(page.files().size(),offset+80))){
                            if(counter.visited>=MAX_SCAN_ITEMS)throw new IOException(UiStrings.t("已达到单次扫描的文件数量上限"));
                            if(!paths.add(item.relative()))throw new IOException(UiStrings.t("目录有变化，请重新扫描"));
                            var e=item.entry();
                            if(e.directory()){counter.visited++;continue;}
                            Uri uri=DocumentsContract.buildDocumentUriUsingTree(tree,cloud.id()+"/"+item.relative());
                            visit(tree,uri,e.name(),NetworkMusicProvider.fileMime(e.name()),e.size(),e.modified(),
                                    pass,false,current,counter,null);
                        }
                        db.setTransactionSuccessful();
                    } finally { db.endTransaction(); }
                }
            } while(start>=0);
        }
        checkInterrupted();
        // Recursive listings may lag folder moves. A fast pass adds and refreshes only.
        // Full folder scans reconcile deletions and virtual CUE tracks.
        return true;
    }

    private void scanDirectory(Uri tree, long current, Counter counter) throws IOException {
        var cloud = NetworkMusicSource.cloud(context,tree);
        boolean quick=cloud!=null && !NetworkMusicSource.fullScan(context,cloud.id());
        if(quick && NetworkMusicSource.BAIDU.equals(cloud.connection().protocol()) && scanCloud(tree,cloud,current,counter))return;
        String root = DocumentsContract.getTreeDocumentId(tree);
        String pass = UUID.randomUUID().toString();
        ArrayDeque<String> todo = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        todo.add(root);
        while (!todo.isEmpty()) {
            checkInterrupted();
            String directory = todo.removeLast();
            if (!seen.add(directory)) continue;
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directory);
            List<CueFile> cueFiles = new ArrayList<>();
            Map<String, List<CueFile>> siblingAudio = new HashMap<>();
            try (Cursor rows = resolver.query(children, CHILD_COLUMNS, null, null, null)) {
                if (rows == null) throw new IOException(UiStrings.t("无法读取所选目录"));
                Map<String, String> covers = directoryCovers(rows);
                while (rows.moveToNext()) {
                    checkInterrupted();
                    if (counter.visited >= MAX_SCAN_ITEMS) throw new IOException(UiStrings.t("已达到单次扫描的文件数量上限"));
                    String doc = rows.getString(0);
                    String mime = rows.getString(2);
                    if (doc == null || mime == null) continue;
                    if (Document.MIME_TYPE_DIR.equals(mime)) {
                        counter.visited++;
                        todo.add(doc);
                    } else {
                        Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, doc);
                        String name = rows.isNull(1) ? "未命名音频" : rows.getString(1);
                        if (name.toLowerCase(Locale.ROOT).endsWith(".cue")) {
                            if(!quick)cueFiles.add(new CueFile(uri, name));
                            counter.visited++;
                        } else {
                            if (CueSheet.siblingAudio(name) && AudioMetadata.candidate(name, mime))
                                siblingAudio.computeIfAbsent(cueName(name), ignored -> new ArrayList<>())
                                        .add(new CueFile(uri, name));
                            String cover = covers.get(cueName(withoutExtension(name)));
                            if (cover == null) cover = covers.get("cover");
                            if (cover == null) cover = covers.get("folder");
                            if (cover == null) cover = covers.get("front");
                            visit(tree, uri, name, mime, rows.isNull(3) ? -1 : rows.getLong(3),
                                    rows.isNull(4) ? 0 : rows.getLong(4), pass, false, current, counter,
                                    cover == null ? null : DocumentsContract.buildDocumentUriUsingTree(tree, cover));
                        }
                    }
                }
            }
            for (CueFile cue : cueFiles) {
                checkInterrupted();
                try { scanCue(tree, cue, siblingAudio, pass, counter); }
                catch (OperationCanceledException cancelled) { throw cancelled; }
                catch (IOException | SecurityException unavailable) { counter.failed++; }
            }
        }
        checkInterrupted();
        if(!quick)store.getWritableDatabase().delete("source_tracks", "source=? AND scan<>?", new String[]{tree.toString(), pass});
    }

    private static Map<String, String> directoryCovers(Cursor rows) {
        Map<String, String> covers = new HashMap<>();
        while (rows.moveToNext()) {
            checkInterrupted();
            String name = rows.getString(1);
            if (name == null || Document.MIME_TYPE_DIR.equals(rows.getString(2))) continue;
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")) {
                String stem = cueName(withoutExtension(name));
                covers.merge(stem, rows.getString(0), (first, second) -> first.compareTo(second) <= 0 ? first : second);
            }
        }
        rows.moveToPosition(-1);
        return covers;
    }

    private static final class CueFile {
        final Uri uri;
        final String name;
        CueFile(Uri uri, String name) { this.uri = uri; this.name = name; }
    }

    private static String cueName(String name) {
        return java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static CueFile findCueAudio(Map<String, List<CueFile>> siblingAudio, String file) {
        List<CueFile> candidates = siblingAudio.get(cueName(file));
        if (candidates == null) return null;
        if (candidates.size() == 1) return candidates.get(0);
        CueFile exact = null;
        for (CueFile candidate : candidates) {
            if (!file.equals(candidate.name)) continue;
            if (exact != null) return null;
            exact = candidate;
        }
        return exact;
    }

    private void scanCue(Uri tree, CueFile cue, Map<String, List<CueFile>> siblingAudio, String pass, Counter counter)
            throws IOException {
        if (siblingAudio.isEmpty()) return;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = resolver.openInputStream(cue.uri)) {
            if (input == null) throw new IOException(UiStrings.t("无法打开 CUE 文件"));
            byte[] block = new byte[8192];
            for (int count; (count = input.read(block)) != -1;) {
                checkInterrupted();
                if (bytes.size() + count > CueSheet.MAX_BYTES) throw new IOException(UiStrings.t("CUE 文件超过 512 KiB"));
                bytes.write(block, 0, count);
            }
        }
        CueSheet sheet = CueSheet.decode(bytes.toByteArray(), name -> findCueAudio(siblingAudio, name) != null);
        Map<CueFile, CueSheet.Source> resolved = new java.util.LinkedHashMap<>();
        for (CueSheet.Source section : sheet.sources) {
            CueFile audio = findCueAudio(siblingAudio, section.file);
            if (audio == null) continue;
            CueSheet.Source previous = resolved.putIfAbsent(audio, section);
            if (previous != null) previous.malformed = true;
        }
        SQLiteDatabase db = store.getWritableDatabase();
        String cueGroup = trackId(context, cue.uri);
        for (Map.Entry<CueFile, CueSheet.Source> bound : resolved.entrySet()) {
            checkInterrupted();
            CueFile audio = bound.getKey();
            String physicalId = trackId(context, audio.uri);
            Track physical;
            try (Cursor row = db.rawQuery("SELECT " + TRACK_FIELDS + " FROM tracks t WHERE t.id=?",
                    new String[]{physicalId})) {
                if (!row.moveToFirst()) continue;
                physical = readTrack(row, 0);
            }
            CueSheet.Source sections = bound.getValue();
            if (!sections.valid(physical.durationMs)) continue;
            db.beginTransaction();
            try {
                for (int index = 0; index < sections.tracks.size(); index++) {
                    checkInterrupted();
                    CueSheet.Track part = sections.tracks.get(index);
                    long end = index + 1 == sections.tracks.size() ? -1 : sections.tracks.get(index + 1).start75;
                    long duration = (end < 0 ? physical.durationMs : CueSheet.millis(end)) - CueSheet.millis(part.start75);
                    String id = digestId("cue:" + cueGroup + ":" + physicalId + ":" + part.number);
                    ContentValues entry = new ContentValues();
                    entry.put("id", id);
                    entry.put("uri", audio.uri.toString());
                    entry.put("source_name", audio.name);
                    entry.put("title", part.title.isEmpty() ? String.format(Locale.ROOT, "曲目 %02d", part.number) : part.title);
                    entry.put("artist", firstTag(part.performer, sheet.performer, physical.artist));
                    entry.put("album", firstTag(sheet.title, missing(physical.album, "未知专辑") ? "" : physical.album,
                            withoutExtension(cue.name)));
                    entry.put("album_artist", firstTag(sheet.albumArtist, sheet.performer, physical.albumArtist));
                    entry.put("track_number", part.number);
                    entry.put("disc_number", sheet.discNumber > 0 ? sheet.discNumber : physical.discNumber);
                    entry.put("compilation", physical.compilation ? 1 : 0);
                    entry.put("duration", duration);
                    entry.put("rate", physical.sampleRate);
                    entry.put("bits", physical.bitsPerSample);
                    entry.put("mime", ContainerAudio.cue(physical) ? physical.mimeType
                            : audio.name.toLowerCase(Locale.ROOT).endsWith(".flac") ? "audio/flac" : "audio/wav");
                    entry.put("artwork", physical.artwork == null ? "" : physical.artwork.getLastPathSegment());
                    entry.put("size", -1);
                    entry.put("modified", 0);
                    entry.put("dsd_rate", 0);
                    entry.put("dsd_level", 0);
                    entry.put("cue_start75", part.start75);
                    entry.put("cue_end75", end);
                    entry.put("cue_group", cueGroup);
                    counter.metadataUpdated |= differsFromStoredMetadata(db, id, entry);
                    if (db.update("tracks", entry, "id=?", new String[]{id}) == 0) db.insertOrThrow("tracks", null, entry);
                    db.execSQL("INSERT OR REPLACE INTO source_tracks(source,track,scan,uri) VALUES(?,?,?,?)",
                            new Object[]{tree.toString(), id, pass, audio.uri.toString()});
                    if (counter.unique.add(id)) counter.imported++;
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
    }

    private static String firstTag(String first, String second, String third) {
        return !first.isEmpty() ? first : !second.isEmpty() ? second : third;
    }

    List<String> indexDisc(Uri source, Uri image, String name, long size, long modified,
                           String pass, boolean reveal, Uri cover) throws IOException {
        var tracks = DiscAudioProvider.contents(context, image);
        String imageId = trackId(context, image);
        String version = size + "-" + (modified > 0 ? modified : System.currentTimeMillis());
        File picture = new File(artworkDir, imageId + "-sidecar.jpg");
        String artwork = cover != null && AudioMetadata.sidecarArtwork(context, cover, picture) ? picture.getName() : "";
        var ids = new java.util.ArrayList<String>();
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            if (source.equals(image)) {
                db.execSQL("INSERT OR IGNORE INTO sources(uri,kind) VALUES(?,?)",new Object[]{source.toString(), FILE});
                db.delete("source_tracks", "source=?", new String[]{source.toString()});
            }
            for (int i=0;i<tracks.length();i++) {
                checkInterrupted();
                var t=tracks.getJSONObject(i);
                String key=t.getString("key");
                String id=digestId(imageId+key);
                Uri part=DiscAudioProvider.uri(context,image,key,version);
                boolean dsd=key.startsWith("#sacd=");
                String area=dsd?(t.getInt("disc")==1?"2ch":"mch"):"DVD-A";
                ContentValues e=new ContentValues();
                e.put("id",id);
                e.put("uri",part.toString());
                e.put("source_name",name+key+(dsd?".dff":".wav"));
                e.put("wav_meta_version",WAV_METADATA_VERSION);
                e.put("title",t.getString("title"));
                e.put("artist",firstTag(t.optString("artist"),t.optString("albumArtist"),"未知艺人"));
                e.put("album",firstTag(t.optString("album"),withoutExtension(name),"光盘")+" · "+area);
                e.put("album_artist",t.optString("albumArtist"));
                e.put("track_number",t.getInt("track"));
                e.put("disc_number",t.getInt("disc"));
                e.put("dsd_rate",dsd?t.getInt("rate"):0);
                e.put("dsd_level",dsd?64:0);
                e.put("duration",t.getLong("duration"));
                e.put("rate",dsd?176400:t.getInt("rate"));
                e.put("bits",t.getInt("bits"));
                e.put("mime",dsd?"audio/x-dff":"audio/wav");
                e.put("artwork",artwork);
                e.put("size",-1);
                e.put("modified",modified);
                if (reveal) e.put("hidden",0);
                if (db.update("tracks",e,"id=?",new String[]{id})==0) db.insertOrThrow("tracks",null,e);
                db.execSQL("INSERT OR REPLACE INTO source_tracks(source,track,scan,uri) VALUES(?,?,?,?)",
                        new Object[]{source.toString(),id,pass,part.toString()});
                ids.add(id);
            }
            db.setTransactionSuccessful();
        } catch(org.json.JSONException corrupt){throw new IOException(corrupt);}
        finally { db.endTransaction(); }
        return ids;
    }

    private void visit(Uri source, Uri uri, String name, String mime, long size, long modified, String pass,
                       boolean reveal, long current, Counter counter, Uri cover) {
        counter.visited++;
        if (name.toLowerCase(Locale.ROOT).endsWith(".iso")) {
            if (NetworkMusicSource.cloud(context, uri) != null) return;
            try {
                for (String id:indexDisc(source,uri,name,size,modified,pass,reveal,cover))
                    if (counter.unique.add(id)) counter.imported++;
                counter.metadataUpdated = true;
            } catch (IOException unavailable) {
                if (source.equals(uri)) throw new IllegalArgumentException(unavailable.getMessage(),unavailable);
                counter.failed++;
            }
        } else if (AudioMetadata.candidate(name, mime)) {
            String id = trackId(context, uri);
            SQLiteDatabase db = store.getWritableDatabase();
            String sourceName = name;
            var cloud = NetworkMusicSource.cloud(context,uri);
            boolean fast = cloud!=null && !NetworkMusicSource.fullScan(context,cloud.id());
            boolean same = false;
            if (modified > 0 && size >= 0) {
                try (Cursor row = db.rawQuery("SELECT size,modified,artwork,rate FROM tracks WHERE id=?", new String[]{id})) {
                    if (row.moveToFirst() && size == row.getLong(0) && modified == row.getLong(1)) {
                        String existing = row.getString(2);
                        File artwork = new File(artworkDir, existing);
                        same = existing.isEmpty() ? cover == null : artwork.isFile() && artwork.length() > 0;
                        if(fast) same=true;
                        else if(cloud!=null && row.getLong(3)<=0) same=false;
                    }
                }
            }
            if (!same) {
                int extension = name.lastIndexOf('.');
                if (extension > 0) name = name.substring(0, extension);
                File picture = new File(artworkDir, id + ".jpg");
                AudioMetadata metadata;
                if(fast){
                    metadata=new AudioMetadata();
                    metadata.title=name;metadata.mime=mime;
                    var path=NetworkMusicProvider.path(cloud,NetworkMusicSource.location(uri));
                    metadata.album=path.size()>1?path.get(path.size()-2):cloud.label();
                    metadata.wavMetadataRead=true;
                }else metadata=AudioMetadata.read(context, uri, name, mime, picture);
                if (!fast && metadata.artwork.isEmpty() && cover != null) {
                    File sidecar = new File(artworkDir, id + "-sidecar.jpg");
                    if (AudioMetadata.sidecarArtwork(context, cover, sidecar)) metadata.artwork = sidecar.getName();
                }
                checkInterrupted();
                ContentValues entry = new ContentValues();
                entry.put("id", id);
                entry.put("uri", uri.toString());
                entry.put("source_name", sourceName);
                if (metadata.wavMetadataRead) {
                    entry.put("wav_meta_version", WAV_METADATA_VERSION);
                    entry.put("wav_meta_attempts", 0);
                    entry.put("wav_meta_after", 0);
                }
                entry.put("title", metadata.title);
                entry.put("artist", metadata.artist);
                entry.put("album", metadata.album);
                entry.put("album_artist", metadata.albumArtist);
                entry.put("track_number", metadata.trackNumber);
                entry.put("disc_number", metadata.discNumber);
                entry.put("compilation", metadata.compilation ? 1 : 0);
                entry.put("dsd_rate", metadata.dsdRate);
                entry.put("dsd_level", metadata.dsdLevel);
                entry.put("duration", metadata.duration);
                entry.put("rate", metadata.sampleRate);
                entry.put("bits", metadata.bits);
                entry.put("mime", metadata.mime);
                entry.put("artwork", metadata.artwork);
                entry.put("size", size);
                entry.put("modified", modified);
                db.beginTransaction();
                boolean publishedChange;
                try {
                    publishedChange = differsFromStoredMetadata(db, id, entry);
                    if (db.update("tracks", entry, "id=?", new String[]{id}) == 0) db.insertOrThrow("tracks", null, entry);
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
                counter.metadataUpdated |= publishedChange;
            }
            db.execSQL("UPDATE tracks SET uri=?,hidden=CASE WHEN ?=1 THEN 0 ELSE hidden END WHERE id=?",
                    new Object[]{uri.toString(), reveal ? 1 : 0, id});
            db.execSQL("INSERT OR REPLACE INTO source_tracks(source,track,scan,uri) VALUES(?,?,?,?)",
                    new Object[]{source.toString(), id, pass, uri.toString()});
            if (counter.unique.add(id)) counter.imported++;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - counter.publishedAt >= 500) {
            counter.publishedAt = now;
            publish(current, true, counter, "正在读取音乐文件…", "");
        }
    }

    private static boolean differsFromStoredMetadata(SQLiteDatabase db, String id, ContentValues update) {
        String[] columns = {"title", "artist", "album", "album_artist", "track_number", "disc_number", "compilation",
                "dsd_rate", "dsd_level", "duration", "rate", "bits", "mime", "artwork", "source_name",
                "cue_start75", "cue_end75", "cue_group"};
        try (Cursor row = db.query("tracks", columns, "id=?", new String[]{id}, null, null, null)) {
            if (!row.moveToFirst()) return true;
            for (int column = 0; column < columns.length; column++) {
                if (update.containsKey(columns[column])
                        && !java.util.Objects.equals(row.getString(column), update.getAsString(columns[column]))) return true;
            }
            return false;
        }
    }

    static String trackId(Context context, Uri uri) {
        String identity = uri.normalizeScheme().toString();
        if (DocumentsContract.isDocumentUri(context, uri)) {
            identity = uri.getAuthority() + '\0' + DocumentsContract.getDocumentId(uri);
        }
        return digestId(identity);
    }

    private static String digestId(String identity) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            char[] id = new char[hash.length * 2];
            String digits = "0123456789abcdef";
            for (int i = 0; i < hash.length; i++) {
                id[2 * i] = digits.charAt((hash[i] & 255) >>> 4);
                id[2 * i + 1] = digits.charAt(hash[i] & 15);
            }
            return new String(id);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private synchronized void publish(long current, boolean running, Counter counter, String message, String detail) {
        if (current != generation) return;
        scan = new ScanProgress(running, counter.visited, counter.imported, counter.failed, message, detail);
        if (counter.metadataUpdated) {
            metadataRevision++;
            counter.metadataUpdated = false;
        }
        if (!running) {
            job = null;
            scheduleMetadata(400);
        }
        changed();
    }

    private void changed() {
        main.post(() -> {
            for (Runnable listener : listeners) listener.run();
        });
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new OperationCanceledException();
    }

    private static String playlistName(String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.length() < 1 || clean.length() > 120) throw new IllegalArgumentException(UiStrings.t("歌单名称须为 1 到 120 个字符"));
        return clean;
    }

    private static String detail(Exception failure) {
        String message = failure.getMessage();
        return message == null ? failure.getClass().getSimpleName() : message.substring(0, Math.min(message.length(), 160));
    }

    private static String text(Cursor row, String key, String fallback) {
        int index = row.getColumnIndex(key);
        return index < 0 || row.isNull(index) ? fallback : row.getString(index);
    }

    private static long number(Cursor row, String key, long fallback) {
        int index = row.getColumnIndex(key);
        return index < 0 || row.isNull(index) ? fallback : row.getLong(index);
    }

    private static final class Source {
        final Uri uri;
        final int kind;
        Source(Uri uri, int kind) { this.uri = uri; this.kind = kind; }
    }

    private static String fileName(Uri uri) {
        String name = uri == null ? null : uri.getLastPathSegment();
        if (name == null) return "";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash < 0 && "com.android.externalstorage.documents".equals(uri.getAuthority())) {
            slash = name.indexOf(':');
        }
        return name.substring(slash + 1);
    }

    private static final class Counter {
        boolean metadataUpdated;
        final Set<String> unique = new HashSet<>();
        int visited, imported, failed;
        long publishedAt;
    }

    private static final class Store extends SQLiteOpenHelper {
        Store(Context context, String name) { super(context, name, null, 6); }

        @Override public void onConfigure(SQLiteDatabase db) { db.setForeignKeyConstraintsEnabled(true); }

        volatile boolean edited;
        void updateEdits(SQLiteDatabase db) {
            try(var r=db.rawQuery("SELECT 1 FROM track_edits LIMIT 1",null)){edited=r.moveToFirst();}
        }
        @Override public void onOpen(SQLiteDatabase db) {
            if(android.database.DatabaseUtils.longForQuery(db,"SELECT count(*) FROM sqlite_master WHERE name='visible_tracks' AND type='view'",null)>0)
                updateEdits(db);
            if(!db.isReadOnly()){
                db.execSQL("CREATE INDEX IF NOT EXISTS library_title ON tracks(title COLLATE NOCASE,id)");
                db.execSQL("CREATE INDEX IF NOT EXISTS library_album ON tracks(trim(album) COLLATE NOCASE)");
            }
        }

        @Override public void onCreate(SQLiteDatabase db) {
            // Another process can finish opening the same database before this transaction starts.
            if (db.getVersion() != 0) return;
            db.execSQL("CREATE TABLE sources(uri TEXT PRIMARY KEY,kind INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE tracks(id TEXT PRIMARY KEY,uri TEXT NOT NULL,title TEXT NOT NULL,artist TEXT NOT NULL,"
                    + "album TEXT NOT NULL,duration INTEGER NOT NULL,rate INTEGER NOT NULL,bits INTEGER NOT NULL,mime TEXT NOT NULL,"
                    + "artwork TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0,"
                    + "album_artist TEXT NOT NULL DEFAULT '',track_number INTEGER NOT NULL DEFAULT 0,disc_number INTEGER NOT NULL DEFAULT 0,"
                    + "compilation INTEGER NOT NULL DEFAULT 0,dsd_rate INTEGER NOT NULL DEFAULT 0,dsd_level INTEGER NOT NULL DEFAULT 0,"
                    + "source_name TEXT NOT NULL DEFAULT '',wav_meta_version INTEGER NOT NULL DEFAULT 0,"
                    + "wav_meta_attempts INTEGER NOT NULL DEFAULT 0,wav_meta_after INTEGER NOT NULL DEFAULT 0,"
                    + "cue_start75 INTEGER NOT NULL DEFAULT -1,cue_end75 INTEGER NOT NULL DEFAULT -1,"
                    + "cue_group TEXT NOT NULL DEFAULT '')");
            db.execSQL("CREATE TABLE source_tracks(source TEXT REFERENCES sources(uri) ON DELETE CASCADE,"
                    + "track TEXT REFERENCES tracks(id) ON DELETE CASCADE,scan TEXT NOT NULL,uri TEXT NOT NULL,PRIMARY KEY(source,track))");
            db.execSQL("CREATE INDEX track_sources ON source_tracks(track)");
            db.execSQL("CREATE TABLE favorites(track TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,added INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE recent(track TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,played INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE playlists(id TEXT PRIMARY KEY,name TEXT NOT NULL,created INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE playlist_items(list TEXT REFERENCES playlists(id) ON DELETE CASCADE,"
                    + "track TEXT REFERENCES tracks(id) ON DELETE CASCADE,position INTEGER NOT NULL,PRIMARY KEY(list,track))");
            createPlaybackTables(db);
        }

        @Override public void onUpgrade(SQLiteDatabase db, int from, int to) {
            int committed = db.getVersion();
            if (committed >= to) return;
            from = Math.max(from, committed);
            if (from == 1) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN album_artist TEXT NOT NULL DEFAULT ''");
                db.execSQL("ALTER TABLE tracks ADD COLUMN track_number INTEGER NOT NULL DEFAULT 0");
                db.execSQL("ALTER TABLE tracks ADD COLUMN disc_number INTEGER NOT NULL DEFAULT 0");
                db.execSQL("ALTER TABLE tracks ADD COLUMN compilation INTEGER NOT NULL DEFAULT 0");
                db.execSQL("UPDATE tracks SET modified=0");
            }
            if (from <= 2) createPlaybackTables(db);
            if (from <= 3) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN dsd_rate INTEGER NOT NULL DEFAULT 0");
                db.execSQL("ALTER TABLE tracks ADD COLUMN dsd_level INTEGER NOT NULL DEFAULT 0");
                db.execSQL("UPDATE tracks SET modified=0 WHERE mime LIKE '%dsd%' OR uri LIKE '%.dsf' OR uri LIKE '%.dff'");
            }
            if (from <= 4) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN source_name TEXT NOT NULL DEFAULT ''");
                db.execSQL("ALTER TABLE tracks ADD COLUMN wav_meta_version INTEGER NOT NULL DEFAULT 0");
                db.execSQL("ALTER TABLE tracks ADD COLUMN wav_meta_attempts INTEGER NOT NULL DEFAULT 0");
                db.execSQL("ALTER TABLE tracks ADD COLUMN wav_meta_after INTEGER NOT NULL DEFAULT 0");
            }
            if (from <= 5) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN cue_start75 INTEGER NOT NULL DEFAULT -1");
                db.execSQL("ALTER TABLE tracks ADD COLUMN cue_end75 INTEGER NOT NULL DEFAULT -1");
                db.execSQL("ALTER TABLE tracks ADD COLUMN cue_group TEXT NOT NULL DEFAULT ''");
            }
        }

        private static void createPlaybackTables(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE playback_queue(slot INTEGER PRIMARY KEY,track TEXT NOT NULL,play_order INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE playback_session(id INTEGER PRIMARY KEY,selected INTEGER NOT NULL,position INTEGER NOT NULL,"
                    + "repeat_mode INTEGER NOT NULL,shuffle INTEGER NOT NULL,multiplier INTEGER NOT NULL,absolute_rate INTEGER NOT NULL,"
                    + "preset TEXT NOT NULL,effects TEXT NOT NULL)");
        }
    }
}
