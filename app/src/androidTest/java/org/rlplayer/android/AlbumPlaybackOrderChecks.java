package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class AlbumPlaybackOrderChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        checkGroupingAndRestoration(context);
        checkNaturalCompletion(test, context);
        return "ALBUM_PLAYBACK_ORDER_PASS: multidisc, missing tags, CUE, same-title album isolation, "
                + "previous/next, playback modes, playlist, restore, and real playback through album and playlist end";
    }

    private static void checkGroupingAndRestoration(Context context) throws Exception {
        String fixture = "album-playback-order-" + UUID.randomUUID() + ".db";
        MusicLibrary library = new MusicLibrary(context, fixture);
        try {
            require(library.tracks().isEmpty(), "private fixture DB is empty");
            try (SQLiteDatabase db = SQLiteDatabase.openDatabase(context.getDatabasePath(fixture).getPath(), null,
                    SQLiteDatabase.OPEN_READWRITE)) {
                song(db, "disc2", "Suite", "Performer", "Disc2", 2, 1);
                song(db, "first", "Suite", "Performer", "Disc1", 1, 1);
                song(db, "selected", "Suite", "Performer", "Disc1", 1, 2);
                song(db, "unnumbered", "Suite", "Performer", "Disc1", 1, 0);
                song(db, "otherArtist", "Suite", "Other", "Disc1", 1, 3);
                song(db, "otherFolder", "Suite", "Performer", "another-release", 1, 3);
                song(db, "unknownA", "未知专辑", "Performer", "Disc1", 1, 4);
                song(db, "unknownB", "未知专辑", "Performer", "Disc1", 1, 5);
                song(db, "untagged", "", "", "Disc1", 0, 0);
                song(db, "mix1", "Sessions", "Vocalist", "Sessions/CD1", 1, 1);
                song(db, "mix2", "Sessions", "Ensemble", "Sessions/CD1", 1, 2);
                song(db, "mix3", "Sessions", "", "Sessions/CD2", 2, 1);
                song(db, "unrelatedMix", "Sessions", "Ensemble", "another-release/Sessions", 2, 1);
                song(db, "cue1", "", "", "Disc1", 1, 1);
                song(db, "cue2", "Suite", "", "Disc1", 1, 2);
                song(db, "otherCue", "", "", "Disc1", 1, 1);
                db.execSQL("UPDATE tracks SET cue_group='sheet-one',cue_start75=0 WHERE id IN ('cue1','cue2')");
                db.execSQL("UPDATE tracks SET cue_group='another-sheet',cue_start75=0 WHERE id='otherCue'");
            }
            List<MusicLibrary.Track> album = library.albumTracks(library.trackById("selected"));
            require(ids(album).equals(List.of("first", "selected", "unnumbered", "disc2")),
                    "same album follows disc and track numbers and keeps missing track numbers after numbered tracks");
            require(ids(library.albumTracks(library.trackById("unknownA"))).equals(List.of("unknownA"))
                    && ids(library.albumTracks(library.trackById("untagged"))).equals(List.of("untagged")),
                    "missing album identity never joins unrelated tracks");

            require(ids(library.albumTracks(library.trackById("mix2"))).equals(List.of("mix1", "mix2", "mix3"))
                    && ids(library.albumTracks(library.trackById("mix3"))).equals(List.of("mix1", "mix2", "mix3")),
                    "a dedicated album folder groups different and missing artist tags across discs");
            require(ids(library.albumTracks(library.trackById("cue1"))).equals(List.of("cue1", "cue2"))
                    && ids(library.albumTracks(library.trackById("cue2"))).equals(List.of("cue1", "cue2")),
                    "a CUE group is complete even when the album and artist tags are missing");

            // No AudioTrack, binding or media session is created by this detached service.
            PlaybackService player = new PlaybackService();
            set(player, "library", library);
            set(player, "destroyed", true);
            player.setQueue(album, 1, "", 1, new JSONObject());
            require("selected".equals(player.state().track.id) && !player.state().shuffle && player.state().repeat == 0
                    && player.phoneCastNextIndex(-1, false) == 0 && player.phoneCastNextIndex(1, false) == 2,
                    "first selection defaults to sequential playback and keeps previous and next available");

            set(player, "shuffle", true);
            set(player, "repeat", PlaybackService.REPEAT_ONE);
            player.setQueue(album, 2, "", 1, new JSONObject());
            require("unnumbered".equals(player.state().track.id) && player.state().shuffle
                    && player.state().repeat == PlaybackService.REPEAT_ONE, "a fresh tap preserves explicitly selected modes");

            String playlistId = library.createPlaylistWithTrack("QA playlist", "disc2");
            require(library.addToPlaylist(playlistId, "otherArtist") && library.addToPlaylist(playlistId, "first"),
                    "fixture playlist stores its explicit order");
            List<MusicLibrary.Track> playlist = library.playlistTracks(playlistId);
            player.setQueue(playlist, 1, "", 1, new JSONObject());
            MusicLibrary.PlaybackCheckpoint saved = library.restoration();
            require(saved != null && ids(saved.tracks).equals(List.of("disc2", "otherArtist", "first"))
                    && saved.selected == 1 && saved.shuffle && saved.repeat == PlaybackService.REPEAT_ONE,
                    "playlist retains manual order and its selection survives reload");
            library.savePlayback(new MusicLibrary.PlaybackCheckpoint(saved.tracks, saved.order, saved.selected,
                    1800, saved.repeat, saved.shuffle, saved.multiplier, saved.absoluteRate, saved.preset, saved.effects), true);
            MusicLibrary.PlaybackCheckpoint resumed = library.restoration();
            require(resumed != null && resumed.selected == 1 && resumed.position == 1800
                    && ids(resumed.tracks).equals(ids(playlist)), "resume retains playlist identity, position and order");
        } finally {
            java.lang.reflect.Field store = MusicLibrary.class.getDeclaredField("store");
            store.setAccessible(true);
            ((SQLiteOpenHelper) store.get(library)).close();
            context.deleteDatabase(fixture);
        }
    }

    private static void checkNaturalCompletion(Instrumentation test, Context target) throws Exception {
        List<File> audio = new ArrayList<>();
        List<MusicLibrary.Track> album = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                File file = File.createTempFile("album-order-quiet-", ".wav", target.getCacheDir());
                audio.add(file);
                try (InputStream source = test.getContext().getAssets().open("kernel-silent-24.wav")) {
                    Files.copy(source, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                album.add(new MusicLibrary.Track("qa-order-" + file.getName(), Uri.fromFile(file),
                        "Quiet " + i, "QA", "QA Album", 2000, 44100, 24, "audio/wav", null));
            }
            PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
            AtomicReference<PlaybackService> connected = new AtomicReference<>();
            CountDownLatch bound = new CountDownLatch(1);
            ServiceConnection connection = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                    connected.set(((PlaybackService.LocalBinder) binder).service());
                    bound.countDown();
                }

                @Override public void onServiceDisconnected(ComponentName name) { connected.set(null); }
            };
            require(target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE),
                    "bind the real playback service");
            PlaybackService diagnostic = null;
            try {
                require(bound.await(8, TimeUnit.SECONDS), "connect to the real playback service");
                PlaybackService service = connected.get();
                AtomicReference<PlaybackService.State> before = new AtomicReference<>();
                test.runOnMainSync(() -> before.set(service.state()));
                require(!before.get().playing && !before.get().preparing, "real playback must be idle before the diagnostic");
                isolation.begin(test, service);
                diagnostic = service;
                test.runOnMainSync(() -> {
                    service.setShuffle(false);
                    service.setRepeat(PlaybackService.REPEAT_OFF);
                    service.setQueue(album, 1, "", 1, new JSONObject());
                });
                awaitPlayed(test, service, album.get(1));
                awaitPlayed(test, service, album.get(2));
                awaitStopped(test, service, album.get(2));

                List<MusicLibrary.Track> playlist = List.of(album.get(2), album.get(0), album.get(1));
                test.runOnMainSync(() -> service.setQueue(playlist, 0, "", 1, new JSONObject()));
                for (MusicLibrary.Track track : playlist) awaitPlayed(test, service, track);
                awaitStopped(test, service, playlist.get(2));
            } finally {
                try {
                    if (diagnostic != null) isolation.restoreBeforeUnbind(test, diagnostic);
                } finally {
                    target.unbindService(connection);
                    if (diagnostic != null) isolation.saveAndVerify();
                }
            }
        } finally {
            for (File file : audio) Files.deleteIfExists(file.toPath());
        }
    }

    private static void awaitPlayed(Instrumentation test, PlaybackService player, MusicLibrary.Track expected) {
        awaitState(test, player, state -> state.track != null && expected.id.equals(state.track.id)
                && state.playing && state.positionMs >= 100, "hear " + expected.title);
    }

    private static void awaitStopped(Instrumentation test, PlaybackService player, MusicLibrary.Track last) {
        awaitState(test, player, state -> state.track != null && last.id.equals(state.track.id)
                && !state.playing && !state.preparing && !state.paused, "stop at the end of " + last.title);
    }

    private static void awaitState(Instrumentation test, PlaybackService player,
                                   Predicate<PlaybackService.State> condition, String description) {
        AtomicReference<PlaybackService.State> state = new AtomicReference<>();
        long deadline = SystemClock.uptimeMillis() + 10_000;
        do {
            test.runOnMainSync(() -> state.set(player.state()));
            if (condition.test(state.get())) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(description + ": " + state.get().message + " at " + state.get().positionMs);
    }

    private static void song(SQLiteDatabase db, String id, String album, String artist, String folder, int disc, int position) {
        String uri = "file:///fixture/" + folder + "/" + id + ".wav";
        db.execSQL("INSERT INTO sources(uri,kind) VALUES(?,0)", new Object[]{uri});
        db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified,disc_number,track_number) "
                        + "VALUES(?,?,?,?,?,60000,44100,16,'audio/wav','',0,0,?,?)",
                new Object[]{id, uri, id, artist, album, disc, position});
        db.execSQL("INSERT INTO source_tracks(source,track,scan,uri) VALUES(?,?,'fixture',?)", new Object[]{uri, id, uri});
    }

    private static List<String> ids(List<MusicLibrary.Track> tracks) {
        List<String> ids = new ArrayList<>();
        for (MusicLibrary.Track item : tracks) ids.add(item.id);
        return ids;
    }

    private static void set(PlaybackService player, String name, Object value) throws Exception {
        java.lang.reflect.Field field = PlaybackService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(player, value);
    }

    private static void require(boolean condition, String text) {
        if (!condition) throw new AssertionError(text);
    }
}
