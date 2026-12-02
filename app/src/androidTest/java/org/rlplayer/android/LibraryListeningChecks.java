package org.rlplayer.android;

import android.app.Instrumentation;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;
import org.json.JSONArray;

import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.UUID;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class LibraryListeningChecks {
    static String run(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        String fixture = "library-listening-" + UUID.randomUUID();
        String database = fixture + ".db";
        File wave = File.createTempFile(fixture, ".wav", target.getCacheDir());
        Context isolatedPreferences = new ContextWrapper(test.getContext()) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(fixture + "-" + name, mode);
            }
        };
        try {
            writeWave(wave);
            MusicLibrary original = new MusicLibrary(target, database);
            require(original.tracks().isEmpty(), "fresh fixture DB");
            String uri = Uri.fromFile(wave).toString();
            try (SQLiteDatabase db = SQLiteDatabase.openDatabase(target.getDatabasePath(database).getPath(), null,
                    SQLiteDatabase.OPEN_READWRITE)) {
                db.execSQL("INSERT INTO sources(uri,kind) VALUES(?,0)", new Object[]{uri});
                db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified) "
                        + "VALUES('song-stable-id',?,'Fixture','Fixture Artist','Fixture Album',185,44100,16,'audio/wav','',?,0)",
                        new Object[]{uri, wave.length()});
                db.execSQL("INSERT INTO source_tracks(source,track,scan,uri) VALUES(?,'song-stable-id','fixture',?)",
                        new Object[]{uri, uri});
            }
            String track = original.tracks().get(0).id;
            require(original.toggleFavorite(track), "first tap likes track");
            String list = original.createPlaylistWithTrack("测试歌单", track);
            require(!original.addToPlaylist(list, track), "duplicate playlist item ignored");
            try {
                original.createPlaylistWithTrack("不能保留的测试空歌单", "missing-track");
                throw new AssertionError("missing song created a playlist");
            } catch (IllegalArgumentException expected) {
                require(original.playlists().size() == 1, "failed add rolled back playlist creation");
            }

            MusicLibrary reopened = new MusicLibrary(target, database);
            require(track.equals(reopened.favorites().get(0).id) && track.equals(reopened.playlistTracks(list).get(0).id),
                    "favorite and playlist stable track ID survived reopen");
            require(!reopened.toggleFavorite(track) && reopened.favorites().isEmpty(), "second tap removes like");
            reopened.removeFromPlaylist(list, track);
            reopened.deletePlaylist(list);
            require(reopened.playlists().isEmpty() && reopened.tracks().size() == 1 && wave.isFile(),
                    "removing a playlist or relation keeps the library track and original bytes");

            require(ListeningMode.current(isolatedPreferences) == ListeningMode.BIT_PERFECT, "new install defaults to source mode");
            isolatedPreferences.getSharedPreferences("player-ui", Context.MODE_PRIVATE).edit()
                    .putString("studio_active", "{}").commit();
            require(ListeningMode.current(isolatedPreferences) == ListeningMode.BIT_PERFECT, "an unselected mode defaults to source-rate listening even with a saved studio draft");
            ListeningMode.WARM.save(isolatedPreferences);
            require(ListeningMode.current(isolatedPreferences) == ListeningMode.WARM, "style persistence");
            ListeningMode.useStudio(isolatedPreferences);
            require(ListeningMode.current(isolatedPreferences) == ListeningMode.CUSTOM, "explicit studio selection");
            JSONObject saved = new JSONObject().put("outputBits", 16).put("phaseMix", 0.8).put("taps", 500)
                    .put("dsdMultiple", 512).put("eqPreampDb", -1.5)
                    .put("headphoneEq", new JSONObject().put("enabled", true).put("eqPreampDb", -1.0));
            require(ListeningMode.BIT_PERFECT.multiplier(8) == 1
                    && ListeningMode.BIT_PERFECT.preset("old").isEmpty()
                    && onlyBitPerfectMarker(ListeningMode.BIT_PERFECT.options(saved)), "source-rate DSP bypass options");
            require(onlyBitPerfectMarker(ListeningMode.BIT_PERFECT.options(new JSONObject().put("dsdMultiple", 128))),
                    "source mode leaves DSD audition rather than remodulating PCM");

            LocalAudio audio = new LocalAudio(target.getContentResolver(), target.getCacheDir());
            LocalAudio.Rendered direct = audio.render(Uri.fromFile(wave), 0, "", ListeningMode.BIT_PERFECT.options(saved));
            try {
                require(Arrays.equals(Files.readAllBytes(wave.toPath()), Files.readAllBytes(direct.wav.toPath())),
                        "bit-perfect priority preserves input WAV in the app's native path");
            } finally {
                direct.wav.delete();
            }
            ListeningMode[] styles = {ListeningMode.WARM, ListeningMode.BALANCED, ListeningMode.SHARP};
            String[] presets = {"poly-sinc-gauss-medium", "poly-sinc-short-lp", "poly-sinc-long-lp"};
            HashSet<String> rendered = new HashSet<>();
            for (int i = 0; i < styles.length; i++) {
                ListeningMode style = styles[i];
                require(presets[i].equals(style.preset("old")) && style.multiplier(1) == 2 && style.multiplier(32) == 2,
                        "PC filter mapping and active PCM rate");
                JSONObject effective = style.options(saved);
                require(!effective.has("phaseMix") && !effective.has("taps") && effective.getInt("outputBits") == 24
                        && !effective.has("dsdMultiple") && effective.getDouble("eqPreampDb") == -1.5
                        && effective.getJSONObject("headphoneEq").getDouble("eqPreampDb") == -1.0
                        && saved.has("phaseMix") && saved.has("taps") && saved.getInt("dsdMultiple") == 512,
                        "style uses daily PCM settings and keeps earphone EQ without changing the studio bank");
                LocalAudio.Rendered result = audio.render(Uri.fromFile(wave), 88200, style.preset(""), effective);
                try {
                    require(result.facts.getInt("outputRate") == 88200 && result.facts.getJSONArray("stages").length() > 0,
                            "native engine actually applied a style filter");
                    rendered.add(Arrays.toString(java.security.MessageDigest.getInstance("SHA-256").digest(
                            Files.readAllBytes(result.wav.toPath()))));
                } finally {
                    result.wav.delete();
                }
            }
            require(rendered.size() == 3, "all three PC styles produce distinct PCM");
            return "喜欢和歌单重开持久化；原子新建、去重、删除关系保留文件；聆听模式独立保存；三种 PC 滤波产生不同 PCM；源率模式应用内部 PCM 字节一致\n"
                    + checkServiceSwitch(test, target, wave);
        } finally {
            wave.delete();
            target.deleteDatabase(database);
            test.getContext().deleteSharedPreferences(fixture + "-rlplayer_listening");
            test.getContext().deleteSharedPreferences(fixture + "-player-ui");
        }
    }

    private static boolean onlyBitPerfectMarker(JSONObject options) {
        return options.length() == 1 && "bit_perfect".equals(options.opt("playbackMode"));
    }

    private static String checkServiceSwitch(Instrumentation test, Context target, File fixture) throws Exception {
        final int rate = 44100;
        final int seconds = 6;
        ByteBuffer headerAndSamples = ByteBuffer.allocate(44 + rate * seconds * 4).order(ByteOrder.LITTLE_ENDIAN);
        byte[] initial = Files.readAllBytes(fixture.toPath());
        headerAndSamples.put(initial, 0, 44);
        headerAndSamples.putInt(4, headerAndSamples.capacity() - 8).putInt(40, headerAndSamples.capacity() - 44);
        // Private low-level tone with different content in each channel.
        for (int frame = 0; frame < rate * seconds; frame++) {
            headerAndSamples.putShort((short) Math.round(80 * Math.sin(frame * 0.05)));
            headerAndSamples.putShort((short) Math.round(75 * Math.sin(frame * 0.071)));
        }
        Files.write(fixture.toPath(), headerAndSamples.array());
        MusicLibrary.Track track = new MusicLibrary.Track("library-listening-switch", Uri.fromFile(fixture), "Listening QA",
                "", "", seconds * 1000L, rate, 16, "audio/wav", null);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service());
                connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        Activity activity = null;
        boolean bound = false;
        try {
            activity = test.startActivitySync(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            bound = target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(5, TimeUnit.SECONDS), "Bind native playback service");
            PlaybackService player = service.get();
            isolation.begin(test, player);
            JSONObject band = new JSONObject().put("hz", 1000).put("db", -2.5).put("q", 0.8)
                    .put("type", "PK").put("enabled", true);
            JSONObject studio = new JSONObject().put("headphoneEq",
                    new JSONObject().put("enabled", true).put("eq", new JSONArray().put(band)));
            ListeningMode warm = ListeningMode.WARM;
            JSONObject styled = warm.options(studio);
            test.runOnMainSync(() -> player.setQueue(Collections.singletonList(track), 0, warm.preset(""),
                    warm.multiplier(1), styled));
            SwitchOutput first = awaitSwitch(test, player, 2);
            require(first.state.targetRate == rate * 2 && warm.preset("").equals(first.state.processingFacts.appliedPreset)
                    && first.facts.getInt("eqBands") == 1, "style applied real 2x FIR and earphone PEQ");
            ListeningMode source = ListeningMode.BIT_PERFECT;
            JSONObject clean = source.options(studio);
            test.runOnMainSync(() -> player.applyProcessing(source.preset(""), source.multiplier(2), clean));
            SwitchOutput direct = awaitSwitch(test, player, 1);
            require(direct.state.targetRate == rate && direct.state.monitorRate == rate && direct.state.monitorBits == 16
                    && direct.facts.getInt("eqBands") == 0 && direct.state.processingFacts.stages.isEmpty()
                    && !direct.facts.optBoolean("monitorAntiAliased"), "source rate and 16-bit PCM without PEQ leakage");
            require(direct.state.positionMs >= first.state.positionMs - 250, "mode change kept playback position");
            test.runOnMainSync(() -> player.applyProcessing(warm.preset(""), warm.multiplier(1), styled));
            SwitchOutput again = awaitSwitch(test, player, 2);
            require(warm.preset("").equals(again.state.processingFacts.appliedPreset) && again.facts.getInt("eqBands") == 1,
                    "returning to style restored FIR and original PEQ");
            return "LISTENING_SERVICE firstHz=" + first.state.targetRate + " firstHead=" + first.state.presentedFrames
                    + " firstEqBands=" + first.facts.getInt("eqBands") + " directHz=" + direct.state.targetRate
                    + " directHead=" + direct.state.presentedFrames + " directEqBands=" + direct.facts.getInt("eqBands")
                    + " restoredHz=" + again.state.targetRate + " restoredHead=" + again.state.presentedFrames
                    + " restoredEqBands=" + again.facts.getInt("eqBands") + " original session restored";
        } finally {
            try {
                if (service.get() != null) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                if (bound) target.unbindService(connection);
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                isolation.saveAndVerify();
            }
        }
    }

    private static SwitchOutput awaitSwitch(Instrumentation test, PlaybackService player, int multiplier) throws Exception {
        java.lang.reflect.Field active = PlaybackService.class.getDeclaredField("stream");
        active.setAccessible(true);
        AtomicReference<SwitchOutput> observed = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        do {
            test.runOnMainSync(() -> {
                try {
                    GrowingPcm stream = (GrowingPcm) active.get(player);
                    observed.set(new SwitchOutput(player.state(), stream == null ? null : stream.facts));
                } catch (IllegalAccessException error) {
                    throw new AssertionError(error);
                }
            });
            SwitchOutput result = observed.get();
            require(result.state.error.isEmpty(), "mode " + multiplier + "x preparation: " + result.state.error);
            if (result.state.multiplier == multiplier && result.state.playing && result.state.presentedFrames > 0
                    && result.facts != null) return result;
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Mode " + multiplier + "x never reached real AudioTrack presentation: "
                + observed.get().state.message);
    }

    private static final class SwitchOutput {
        final PlaybackService.State state;
        final JSONObject facts;
        SwitchOutput(PlaybackService.State state, JSONObject facts) {
            this.state = state;
            this.facts = facts;
        }
    }

    private static void writeWave(File file) throws Exception {
        int frames = 8192, samples = frames * 4;
        ByteBuffer wave = ByteBuffer.allocate(44 + samples).order(ByteOrder.LITTLE_ENDIAN);
        wave.put(new byte[]{'R','I','F','F'}).putInt(36 + samples)
                .put(new byte[]{'W','A','V','E','f','m','t',' '}).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(44100).putInt(44100 * 4)
                .putShort((short) 4).putShort((short) 16).put(new byte[]{'d','a','t','a'}).putInt(samples);
        for (int frame = 0; frame < frames; frame++) {
            wave.putShort((short) (frame == 2048 ? 10000 : 0));
            wave.putShort((short) (frame == 2048 ? -8000 : 0));
        }
        Files.write(file.toPath(), wave.array());
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
