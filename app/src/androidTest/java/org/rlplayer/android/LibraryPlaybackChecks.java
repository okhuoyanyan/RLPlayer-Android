package org.rlplayer.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

final class LibraryPlaybackChecks {
    private static final int GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;

    static String run(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        try (InputStream request = new ParcelFileDescriptor.AutoCloseInputStream(test.getUiAutomation().executeShellCommand(
                "am start -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity"))) {
            while (request.read() != -1) { /* Wait for the private fixture owner to be dispatched. */ }
        }
        waitFor(() -> target.checkUriPermission(FixtureDocuments.tree(), android.os.Process.myPid(),
                android.os.Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED,
                "fixture document capability");
        String database = "quiet-fixture-" + UUID.randomUUID() + ".db";
        MusicLibrary library = new MusicLibrary(target, database);
        library.importDirectory(FixtureDocuments.tree(), GRANT);
        waitFor(() -> !library.scanState().running, "SAF tree scan timeout");
        List<MusicLibrary.Track> imported = library.tracks();
        require(imported.size() == 2, "two tracks from nested SAF tree: " + library.scanState().message);
        List<MusicLibrary.Track> album = library.albumTracks(imported.get(0));
        require(album.size() == 2, "same album artist groups both performers");
        MusicLibrary.Track mp3 = album.get(0);
        MusicLibrary.Track aac = album.get(1);
        require("Z opening".equals(mp3.title) && "A finale".equals(aac.title), "disc order takes precedence over name");
        require(mp3.trackNumber == 2 && mp3.discNumber == 1 && aac.trackNumber == 1 && aac.discNumber == 2,
                "disc and track retained");
        require("First Singer".equals(mp3.artist) && "Second Singer".equals(aac.artist)
                && "Compilation Ensemble".equals(mp3.albumArtist), "song and album artist tags");
        require(mp3.sampleRate == 44100 && aac.sampleRate == 48000 && mp3.durationMs >= 3500, "real rates and duration");
        require(mp3.artwork != null, "embedded image decoded and persisted");

        Uri selected = DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, FixtureDocuments.FIRST);
        library.importFiles(Arrays.asList(selected, selected), GRANT);
        waitFor(() -> !library.scanState().running, "SAF single source timeout");
        require(library.tracks().size() == 2, "tree and repeated direct document dedup");
        library.setFavorite(mp3.id, true);
        library.recordPlayback(aac.id);
        String playlist = library.createPlaylist("quiet queue");
        library.addToPlaylist(playlist, mp3.id);
        library.addToPlaylist(playlist, aac.id);
        library.moveInPlaylist(playlist, 1, 0);
        library.renamePlaylist(playlist, "quiet edited");
        MusicLibrary reopened = new MusicLibrary(target, database);
        require(reopened.favorites().get(0).id.equals(mp3.id) && reopened.recent().get(0).id.equals(aac.id),
                "favorites and recents persisted");
        require("quiet edited".equals(reopened.playlists().get(0).name)
                && reopened.playlistTracks(playlist).get(0).id.equals(aac.id), "playlist name and order persisted");
        reopened.rescan();
        reopened.cancelScan();
        require(!reopened.scanState().running && reopened.tracks().size() == 2, "cancel preserves indexed content");
        reopened.rescan();
        waitFor(() -> !reopened.scanState().running, "persistent-grant rescan timeout");
        require(reopened.tracks().size() == 2 && !reopened.scanState().message.contains("未读完"), "persisted SAF rescan");

        Activity visible = test.startActivitySync(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        try {
            checkPlayback(test, target, album, reopened, database, isolation);
        } finally {
            test.runOnMainSync(visible::finish);
            test.waitForIdleSync();
            isolation.saveAndVerify();
            reopened.deletePlaylist(playlist);
        }
        return "SAF 持久授权和去重、双碟标签/封面、收藏/最近/歌单、默认 24-bit WAV/FLAC 播放、"
                + "MP3/AAC 原生 DSP、暂停/续播/定位、队列编辑和静默恢复、正式队列与最近播放快照一致";
    }

    private static void checkPlayback(Instrumentation test, Context target, List<MusicLibrary.Track> album,
                                      MusicLibrary isolated, String database, PlaybackTestIsolation isolation) throws Exception {
        AtomicReference<PlaybackService> connected = new AtomicReference<>();
        CountDownLatch bound = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                connected.set(((PlaybackService.LocalBinder) binder).service());
                bound.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { connected.set(null); }
        };
        require(target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE), "bind playback service");
        try {
            require(bound.await(8, TimeUnit.SECONDS), "playback service connection");
            PlaybackService service = connected.get();
            isolation.begin(test, service);
            checkDefaultPcm(test, target, service, "kernel-silent-24.wav", "audio/wav", "WAV PCM");
            checkDefaultPcm(test, target, service, "kernel-silent-24.flac", "audio/flac", "FLAC 24-bit 无损解码");
            JSONObject mute = new JSONObject().put("volumeDb", -60);
            test.runOnMainSync(() -> service.setQueue(album, 0, "", 2, mute));
            awaitState(test, service, state -> state.playing && state.positionMs > 180
                    && state.targetRate == 88200 && state.processingEvidence.contains("RLPlayer DSP"), "MP3 → 88200 Hz");
            test.runOnMainSync(() -> {
                service.playPause();
                service.seekTo(1500);
                service.applyProcessing("", 2, mute);
            });
            awaitState(test, service, state -> state.paused && Math.abs(state.positionMs - 1500) <= 150,
                    "apply DSP preserves paused time");
            test.runOnMainSync(service::playPause);
            awaitState(test, service, state -> state.playing && state.positionMs > 1550, "resume after seeking");
            test.runOnMainSync(service::next);
            awaitState(test, service, state -> state.playing && state.index == 1 && state.targetRate == 96000
                    && state.processingEvidence.contains("RLPlayer DSP"), "AAC → 96000 Hz");
            test.runOnMainSync(service::previous);
            awaitState(test, service, state -> state.playing && state.index == 0, "previous follows album order");
            test.runOnMainSync(() -> {
                service.setShuffle(true);
                service.setRepeat(PlaybackService.REPEAT_ALL);
                service.next();
            });
            awaitState(test, service, state -> state.playing && state.index == 1 && state.shuffle
                    && state.repeat == PlaybackService.REPEAT_ALL, "shuffle and repeat state");
            test.runOnMainSync(() -> {
                service.setShuffle(false);
                service.setQueue(album, 0, "", 1, new JSONObject());
            });
            awaitState(test, service, state -> state.playing && state.processingEvidence.contains("系统解码直通"), "system path discloses DSP off");
            test.runOnMainSync(service::stop);
            awaitState(test, service, state -> !state.playing && !state.preparing && state.processingEvidence.isEmpty(), "stop clears active output");
            checkQueueRestoration(test, target, service, album, isolated, database);
        } finally {
            try {
                if (connected.get() != null) isolation.restoreBeforeUnbind(test, connected.get());
            } finally {
                target.unbindService(connection);
            }
        }
    }

    private static void checkDefaultPcm(Instrumentation test, Context target, PlaybackService service,
                                        String asset, String mime, String label) throws Exception {
        File file = File.createTempFile("quiet-fixture-", asset.substring(asset.lastIndexOf('.')), target.getCacheDir());
        try {
            try (InputStream source = test.getContext().getAssets().open(asset)) {
                Files.copy(source, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            MusicLibrary.Track track = new MusicLibrary.Track(asset, Uri.fromFile(file), asset, "", "",
                    2000, 44100, 24, mime, null);
            test.runOnMainSync(() -> service.setQueue(Collections.singletonList(track), 0,
                    "poly-sinc-short-lp", 1, new JSONObject()));
            awaitState(test, service, state -> state.playing && state.positionMs > 120 && state.targetRate == 44100
                    && state.processingEvidence.contains(label) && state.processingEvidence.contains("24-bit"),
                    "default 1× reaches AudioTrack: " + asset);
        } finally {
            test.runOnMainSync(service::stop);
            file.delete();
        }
    }

    private static void checkQueueRestoration(Instrumentation test, Context target, PlaybackService service,
                                              List<MusicLibrary.Track> album, MusicLibrary isolated, String database)
            throws Exception {
        MusicLibrary.Track first = album.get(0);
        MusicLibrary.Track second = album.get(1);
        test.runOnMainSync(() -> {
            service.playNext(first);
            service.enqueue(second);
            service.moveQueueItem(1, 3);
            service.removeQueueItem(0);
        });
        awaitState(test, service, state -> !state.playing && state.paused && state.index == 0
                && state.queue.size() == 3 && state.queue.get(0).id.equals(second.id)
                && state.queue.get(1).id.equals(second.id) && state.queue.get(2).id.equals(first.id),
                "queue edits preserve duplicate slots, current removal stays paused");
        MusicLibrary.PlaybackCheckpoint saved = new MusicLibrary.PlaybackCheckpoint(Arrays.asList(second, first, second),
                Arrays.asList(0, 2, 1), 2, 1375, PlaybackService.REPEAT_ALL, true, 1, 0, "", "{}");
        isolated.savePlayback(saved, true);
        MusicLibrary.PlaybackCheckpoint reopened = new MusicLibrary(target, database).restoration();
        require(reopened != null && reopened.tracks.size() == 3 && reopened.selected == 2 && reopened.position == 1375
                && reopened.order.equals(saved.order), "persistent duplicate queue slots, playback order, and paused time");
        test.runOnMainSync(() -> {
            service.stop();
            try {
                service.restoreFrom(reopened);
            } catch (org.json.JSONException impossible) {
                throw new AssertionError(impossible);
            }
        });
        awaitState(test, service, state -> state.paused && !state.preparing && !state.playing
                && state.positionMs == 1375 && state.index == 2 && state.shuffle, "restored session waits for user without playing");
        test.runOnMainSync(service::playPause);
        awaitState(test, service, state -> state.playing && state.positionMs >= 1375 && state.index == 2,
                "restored session resumes at saved seek point");
    }

    private static void awaitState(Instrumentation test, PlaybackService service, Predicate<PlaybackService.State> check,
                                   String description) {
        AtomicReference<PlaybackService.State> last = new AtomicReference<>();
        waitFor(() -> {
            test.runOnMainSync(() -> last.set(service.state()));
            PlaybackService.State state = last.get();
            require(state.error.isEmpty(), description + ": " + state.error);
            return check.test(state);
        }, description);
    }

    private static void waitFor(BooleanSupplier predicate, String description) {
        long end = SystemClock.elapsedRealtime() + 18_000;
        while (SystemClock.elapsedRealtime() < end) {
            if (predicate.getAsBoolean()) return;
            SystemClock.sleep(40);
        }
        throw new AssertionError(description);
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
