package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

final class WavLibraryUpgradeChecks {
    static String run(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        try (InputStream request = new ParcelFileDescriptor.AutoCloseInputStream(test.getUiAutomation().executeShellCommand(
                "am start -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity"))) {
            while (request.read() != -1) { /* Wait for the fixture provider activity. */ }
        }
        Uri tagged = document(FixtureDocuments.TAGGED_WAV);
        Uri plain = document(FixtureDocuments.CAST_WAV);
        Uri unavailable = document("unavailable-wav-upgrade.wav");
        long deadline = SystemClock.elapsedRealtime() + 5000;
        while (target.checkUriPermission(tagged, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            require(SystemClock.elapsedRealtime() < deadline, "SAF fixture permission");
            SystemClock.sleep(50);
        }
        String id = MusicLibrary.trackId(target, tagged);
        String plainId = MusicLibrary.trackId(target, plain);
        String failedId = MusicLibrary.trackId(target, unavailable);
        String name = "wav-upgrade-test-" + UUID.randomUUID() + ".db";
        File database = target.getDatabasePath(name);
        File artwork = new File(target.getFilesDir(), name + "-art");
        MusicLibrary library = new MusicLibrary(target, name);
        try {
            require(artwork.mkdirs(), "private fixture artwork directory");
            try (SQLiteDatabase db = target.openOrCreateDatabase(name, Context.MODE_PRIVATE, null)) {
                createV4(db);
                addV4(db, tagged, id, "wav-library-upgrade-tagged", "", "");
                addV4(db, plain, plainId, "保留的曲名", "手动演出者", "原专辑");
                addV4(db, unavailable, failedId, "离线曲", "", "");
                db.execSQL("INSERT INTO favorites VALUES(?,12)", new String[]{id});
                db.execSQL("INSERT INTO recent VALUES(?,34)", new String[]{id});
                db.execSQL("INSERT INTO playlists VALUES('legacy','旧歌单',10)");
                db.execSQL("INSERT INTO playlist_items VALUES('legacy',?,0)", new String[]{id});
                db.execSQL("INSERT INTO playback_queue VALUES(0,?,0)", new String[]{id});
                db.execSQL("INSERT INTO playback_session VALUES(1,0,4200,0,0,8,0,'poly-sinc-short-lp','{}')");
                db.setVersion(4);
            }
            MusicLibrary.Track old = library.trackById(id);
            require(old != null && old.artwork == null && old.artist.isEmpty(), "v4 metadata is initially unchanged");
            require(state(database, id)[0] == 0, "v5 queued the legacy record");
            File lockFile = new File(artwork, "wav-metadata.lock");
            try (RandomAccessFile process = new RandomAccessFile(lockFile, "rw");
                 FileLock lock = process.getChannel().lock()) {
                require(library.repairWavMetadataBatch() > 0 && state(database, id)[0] == 0,
                        "contending process does not reread or claim the row");
            }
            Thread.currentThread().interrupt();
            try {
                library.repairWavMetadataBatch();
                throw new AssertionError("interrupted batch should cancel");
            } catch (OperationCanceledException expected) {
                Thread.interrupted();
                require(state(database, id)[0] == 0, "canceled batch must retain pending state");
            } finally {
                Thread.interrupted();
            }
            long revision = library.metadataRevision();
            require(library.repairWavMetadataBatch() > 0, "one unavailable row scheduled for later retry");
            require(library.metadataRevision() == revision + 1, "one effective update revision per batch");
            MusicLibrary.Track refreshed = library.trackById(id);
            require(refreshed != null && refreshed.id.equals(id) && refreshed.title.equals("RIFF Title")
                            && refreshed.artist.equals("RIFF Artist") && refreshed.album.equals("RIFF Album")
                            && refreshed.artwork != null && refreshed.sourceName.equals(FixtureDocuments.TAGGED_WAV),
                    "legacy WAV received actual INFO fields and embedded image");
            MusicLibrary.Track preserved = library.trackById(plainId);
            require(preserved.title.equals("保留的曲名") && preserved.artist.equals("手动演出者")
                            && preserved.album.equals("原专辑") && preserved.artwork == null && state(database, plainId)[0] == 1,
                    "valid tagless WAV keeps better old metadata and is complete");
            require(library.favorites().get(0).id.equals(id) && library.recent().get(0).id.equals(id)
                            && library.playlistTracks("legacy").get(0).id.equals(id),
                    "favorite, recent and playlist still reference the original track ID");
            MusicLibrary.PlaybackCheckpoint saved = library.restoration();
            require(saved.selected == 0 && saved.position == 4200 && saved.multiplier == 8
                    && saved.tracks.get(0).id.equals(id) && saved.tracks.get(0).artwork != null, "saved queue/session preserved");

            MusicLibrary.Track missing = new MusicLibrary.Track("temporary-queue-row", Uri.parse("file:///temporary.wav"),
                    "Temporary", "", "", 2, 44100, 16, "audio/wav", null);
            List<MusicLibrary.Track> queue = library.refreshQueueMetadata(Arrays.asList(old, missing, old));
            require(queue.size() == 3 && queue.get(0).artwork != null && queue.get(1) == missing
                    && queue.get(0) == queue.get(2), "batch queue API retains order, duplicate and unavailable selection");
            require(state(database, failedId)[0] == 0 && state(database, failedId)[1] == 1,
                    "denied source scheduled retry without marking complete");
            long updatedRevision = library.metadataRevision();
            library.repairWavMetadataBatch();
            require(state(database, failedId)[1] == 1 && updatedRevision == library.metadataRevision(),
                    "an immediate re-open does not repeat the denied read");
            for (int retry = 0; retry < 2; retry++) {
                try (SQLiteDatabase db = SQLiteDatabase.openDatabase(database.getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
                    db.execSQL("UPDATE tracks SET wav_meta_after=1 WHERE id=?", new String[]{failedId});
                }
                library.repairWavMetadataBatch();
            }
            require(state(database, failedId)[0] == -1 && state(database, failedId)[1] == 3
                    && library.repairWavMetadataBatch() == -1 && library.metadataRevision() == updatedRevision,
                    "unavailable WAV has a durable failed state and bounded retry budget");
            return "WAV_LIBRARY_UPGRADE schema=4→5 info=true embeddedCover=true taglessComplete=true stableId=true"
                    + " queueFavoritesPlaylistRetained=true queueBatchMetadata=true contention=true cancel=true deniedAttempts=3";
        } finally {
            File[] own = artwork.listFiles();
            if (own != null) for (File item : own) Files.deleteIfExists(item.toPath());
            Files.deleteIfExists(artwork.toPath());
            target.deleteDatabase(name);
        }
    }

    private static Uri document(String name) {
        return DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, name);
    }

    private static long[] state(File database, String id) {
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(database.getPath(), null, SQLiteDatabase.OPEN_READONLY);
             Cursor row = db.rawQuery("SELECT wav_meta_version,wav_meta_attempts FROM tracks WHERE id=?", new String[]{id})) {
            require(row.moveToFirst(), "metadata row exists");
            return new long[]{row.getLong(0), row.getLong(1)};
        }
    }

    private static void addV4(SQLiteDatabase db, Uri uri, String id, String title, String artist, String album) {
        db.execSQL("INSERT INTO sources VALUES(?,0)", new String[]{uri.toString()});
        db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified)"
                + " VALUES(?,?,?,?,?,5000,44100,16,'audio/wav','',0,11)",
                new String[]{id, uri.toString(), title, artist, album});
        db.execSQL("INSERT INTO source_tracks VALUES(?,?,'old',?)", new String[]{uri.toString(), id, uri.toString()});
    }

    private static void createV4(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sources(uri TEXT PRIMARY KEY,kind INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE tracks(id TEXT PRIMARY KEY,uri TEXT NOT NULL,title TEXT NOT NULL,artist TEXT NOT NULL,"
                + "album TEXT NOT NULL,duration INTEGER NOT NULL,rate INTEGER NOT NULL,bits INTEGER NOT NULL,mime TEXT NOT NULL,"
                + "artwork TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0,"
                + "album_artist TEXT NOT NULL DEFAULT '',track_number INTEGER NOT NULL DEFAULT 0,disc_number INTEGER NOT NULL DEFAULT 0,"
                + "compilation INTEGER NOT NULL DEFAULT 0,dsd_rate INTEGER NOT NULL DEFAULT 0,dsd_level INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE source_tracks(source TEXT REFERENCES sources(uri) ON DELETE CASCADE,"
                + "track TEXT REFERENCES tracks(id) ON DELETE CASCADE,scan TEXT NOT NULL,uri TEXT NOT NULL,PRIMARY KEY(source,track))");
        db.execSQL("CREATE INDEX track_sources ON source_tracks(track)");
        db.execSQL("CREATE TABLE favorites(track TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,added INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE recent(track TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,played INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE playlists(id TEXT PRIMARY KEY,name TEXT NOT NULL,created INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE playlist_items(list TEXT REFERENCES playlists(id) ON DELETE CASCADE,"
                + "track TEXT REFERENCES tracks(id) ON DELETE CASCADE,position INTEGER NOT NULL,PRIMARY KEY(list,track))");
        db.execSQL("CREATE TABLE playback_queue(slot INTEGER PRIMARY KEY,track TEXT NOT NULL,play_order INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE playback_session(id INTEGER PRIMARY KEY,selected INTEGER NOT NULL,position INTEGER NOT NULL,"
                + "repeat_mode INTEGER NOT NULL,shuffle INTEGER NOT NULL,multiplier INTEGER NOT NULL,absolute_rate INTEGER NOT NULL,"
                + "preset TEXT NOT NULL,effects TEXT NOT NULL)");
    }

    static void writeTaggedFixture(File destination) throws IOException {
        ByteArrayOutputStream waveData = new ByteArrayOutputStream();
        try (DataOutputStream wave = new DataOutputStream(waveData)) {
            wave.writeBytes("WAVE");
            ByteArrayOutputStream fmtData = new ByteArrayOutputStream();
            try (DataOutputStream fmt = new DataOutputStream(fmtData)) {
                fmt.writeShort(Short.reverseBytes((short) 1)); fmt.writeShort(Short.reverseBytes((short) 2));
                fmt.writeInt(Integer.reverseBytes(44100)); fmt.writeInt(Integer.reverseBytes(176400));
                fmt.writeShort(Short.reverseBytes((short) 4)); fmt.writeShort(Short.reverseBytes((short) 16));
            }
            chunk(wave, "fmt ", fmtData.toByteArray());
            chunk(wave, "data", new byte[4096]);
            ByteArrayOutputStream infoData = new ByteArrayOutputStream();
            try (DataOutputStream info = new DataOutputStream(infoData)) {
                info.writeBytes("INFO");
                chunk(info, "INAM", "RIFF Title\0".getBytes(StandardCharsets.US_ASCII));
                chunk(info, "IART", "RIFF Artist\0".getBytes(StandardCharsets.US_ASCII));
                chunk(info, "IPRD", "RIFF Album\0".getBytes(StandardCharsets.US_ASCII));
            }
            chunk(wave, "LIST", infoData.toByteArray());
            ByteArrayOutputStream imageData = new ByteArrayOutputStream();
            Bitmap image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
            try {
                image.eraseColor(0xff296258);
                require(image.compress(Bitmap.CompressFormat.PNG, 100, imageData), "produce fixture PNG");
            } finally {
                image.recycle();
            }
            ByteArrayOutputStream apicData = new ByteArrayOutputStream();
            try (DataOutputStream apic = new DataOutputStream(apicData)) {
                apic.writeByte(0); apic.writeBytes("image/png"); apic.writeByte(0);
                apic.writeByte(3); apic.writeByte(0); apic.write(imageData.toByteArray());
            }
            ByteArrayOutputStream tagData = new ByteArrayOutputStream();
            try (DataOutputStream tag = new DataOutputStream(tagData)) {
                int length = 10 + apicData.size();
                tag.writeBytes("ID3"); tag.write(new byte[]{3, 0, 0});
                for (int shift : new int[]{21, 14, 7, 0}) tag.writeByte((length >> shift) & 127);
                tag.writeBytes("APIC"); tag.writeInt(apicData.size()); tag.writeShort(0); tag.write(apicData.toByteArray());
            }
            chunk(wave, "id3 ", tagData.toByteArray());
        }
        try (DataOutputStream output = new DataOutputStream(Files.newOutputStream(destination.toPath()))) {
            chunk(output, "RIFF", waveData.toByteArray());
        }
    }

    private static void chunk(DataOutputStream data, String id, byte[] payload) throws IOException {
        data.writeBytes(id); data.writeInt(Integer.reverseBytes(payload.length)); data.write(payload);
        if ((payload.length & 1) != 0) data.writeByte(0);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}

