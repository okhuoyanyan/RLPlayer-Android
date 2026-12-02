package org.rlplayer.android;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class EqPreviewPlaybackChecks {
    private static final int RATE = 44100;
    private static final String FILTER = "poly-sinc-short-lp";

    static String run(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        File fixture = File.createTempFile("eq-preview-playback-", ".wav", target.getCacheDir());
        String prefName = "eq-preview-storage-" + UUID.randomUUID();
        SharedPreferences draftStore = target.getSharedPreferences(prefName, 0);
        AtomicReference<PlaybackService> reference = new AtomicReference<>();
        AtomicReference<Dialog> editor = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                reference.set(((PlaybackService.LocalBinder) service).service());
                connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        MainActivity activity = null;
        boolean bound = false;
        boolean isolated = false;
        try {
            writeLongFixture(fixture);
            MusicLibrary.Track track = new MusicLibrary.Track("eq-preview-private-fixture", Uri.fromFile(fixture),
                    "PEQ 试听验收", "", "", 20_000, RATE, 16, "audio/wav", null);
            JSONObject original = new JSONObject().put("volumeDb", -12).put("outputBits", 24).put("crossfeed", "light")
                    .put("eq", new JSONArray().put(band("LS", 440, -2, .7)));
            JSONObject draft = new JSONObject(original.toString()).put("eq", new JSONArray()
                    .put(band("PK", 1700, -3, 1.2)).put(band("HS", 6400, -2, .7)));
            activity = (MainActivity) test.startActivitySync(new Intent(target, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            bound = target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(5, TimeUnit.SECONDS), "bind actual playback service");
            PlaybackService service = reference.get();
            AtomicReference<PlaybackService.State> initial = new AtomicReference<>();
            test.runOnMainSync(() -> initial.set(service.state()));
            require(!initial.get().playing && !initial.get().preparing, "finish any existing playback before running this test");
            isolation.begin(test, service);
            isolated = true;
            test.runOnMainSync(() -> {
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.setShuffle(false);
                service.setQueue(Collections.singletonList(track), 0, FILTER, 2, original);
            });
            Output first = await(test, service, state -> state.multiplier == 2 && state.positionMs >= 500);
            verifyOriginal(first);
            MainActivity host = activity;
            long before = position(test, service);
            long started = SystemClock.elapsedRealtime();
            show(test, editor, host, service, track.id, draft, draftStore);
            click(test, editor.get(), "原采样率 PCM 试听");
            Output preview = await(test, service, state -> state.multiplier == 1);
            verifyPreview(preview);
            verifyPosition(before, started, preview);
            before = position(test, service);
            started = SystemClock.elapsedRealtime();
            click(test, editor.get(), "取消");
            Output canceled = await(test, service, state -> state.multiplier == 2);
            verifyOriginal(canceled);
            verifyPosition(before, started, canceled);
            require(!draftStore.contains("studio_2"), "cancel did not save a draft");

            show(test, editor, host, service, track.id, draft, draftStore);
            click(test, editor.get(), "原采样率 PCM 试听");
            Output second = await(test, service, state -> state.multiplier == 1);
            verifyPreview(second);
            before = position(test, service);
            started = SystemClock.elapsedRealtime();
            click(test, editor.get(), "保存到 C 组");
            Output saved = await(test, service, state -> state.multiplier == 2);
            verifyOriginal(saved);
            verifyPosition(before, started, saved);
            StudioBank edited = StudioBank.load(draftStore, 2);
            require(edited.effects.getJSONArray("eq").length() == 2
                            && edited.effects.getJSONArray("eq").getJSONObject(0).getDouble("hz") == 1700,
                    "save changed the temporary C draft but did not apply it to the original active recipe");
            return "EQ_PREVIEW_PLAYBACK rateSequence=" + first.state.targetRate + "/" + preview.state.targetRate
                    + "/" + canceled.state.targetRate + "/" + second.state.targetRate + "/" + saved.state.targetRate
                    + " eqBands=1/2/1/2/1 route=" + saved.state.outputDevice
                    + " realHeads=" + first.state.presentedFrames + "/" + preview.state.presentedFrames + "/"
                    + canceled.state.presentedFrames + "/" + second.state.presentedFrames + "/" + saved.state.presentedFrames
                    + " finalPositionMs=" + saved.state.positionMs + " originalRecipeRestored=true persistedDraftOnly=true"
                    + " originalQueueAndHistoryRestored=true";
        } finally {
            try {
                test.runOnMainSync(() -> {
                    if (editor.get() != null) editor.get().dismiss();
                });
                if (isolated && reference.get() != null) isolation.restoreBeforeUnbind(test, reference.get());
            } finally {
                if (bound) target.unbindService(connection);
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                try {
                    if (isolated) isolation.saveAndVerify();
                } finally {
                    fixture.delete();
                    target.deleteSharedPreferences(prefName);
                }
            }
        }
    }

    private static void show(Instrumentation test, AtomicReference<Dialog> editor, MainActivity host, PlaybackService service,
                             String trackId, JSONObject effects, SharedPreferences draftStore) {
        test.runOnMainSync(() -> editor.set(EqEditorDialog.show(host, host.ui(), effects, false, "C 组", RATE,
                update -> new StudioBank(2, FILTER, update).save(draftStore, 2),
                update -> service.auditionEq(trackId, update), service::endEqPreview, null)));
        test.waitForIdleSync();
    }

    private static JSONObject band(String type, int hz, double db, double q) throws Exception {
        return new JSONObject().put("type", type).put("hz", hz).put("db", db).put("q", q).put("enabled", true);
    }

    private static void verifyOriginal(Output result) throws Exception {
        require(result.state.targetRate == RATE * 2 && result.state.engineBits == 24
                        && FILTER.equals(result.state.processingFacts.appliedPreset)
                        && result.facts.getInt("eqBands") == 1 && "light".equals(result.facts.getString("crossfeed")),
                "original oversampling preset, width, original PEQ and crossfeed returned");
    }

    private static void verifyPreview(Output result) throws Exception {
        require(result.state.targetRate == RATE && result.state.monitorRate == RATE && result.state.engineBits == 16
                        && result.state.processingFacts.stages.isEmpty() && result.facts.getInt("eqBands") == 2
                        && "off".equals(result.facts.getString("crossfeed"))
                        && Math.abs(result.facts.getDouble("appliedVolumeDb") + 12) < .001,
                "same-rate PCM preview really applied edited PEQ while retaining safe volume and bypassing other DSP");
    }

    private static long position(Instrumentation test, PlaybackService service) {
        AtomicReference<Long> current = new AtomicReference<>();
        test.runOnMainSync(() -> current.set(service.state().positionMs));
        return current.get();
    }

    private static void verifyPosition(long before, long started, Output after) {
        long elapsed = SystemClock.elapsedRealtime() - started;
        require(after.state.positionMs >= before - 180 && after.state.positionMs <= before + elapsed + 350,
                "playback position continuity " + before + " → " + after.state.positionMs + " ms");
    }

    private static Output await(Instrumentation test, PlaybackService service, Predicate<PlaybackService.State> expected)
            throws Exception {
        Field active = PlaybackService.class.getDeclaredField("stream");
        active.setAccessible(true);
        AtomicReference<Output> current = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 13_000;
        do {
            test.runOnMainSync(() -> {
                try {
                    GrowingPcm stream = (GrowingPcm) active.get(service);
                    current.set(new Output(service.state(), stream == null ? null : stream.facts));
                } catch (IllegalAccessException failure) { throw new AssertionError(failure); }
            });
            Output result = current.get();
            require(result.state.error.isEmpty(), result.state.error);
            if (result.facts != null && result.state.renderComplete && result.state.playing
                    && result.state.track != null && result.state.track.id.equals("eq-preview-private-fixture")
                    && result.state.writtenFrames > 0 && result.state.presentedFrames > 0
                    && expected.test(result.state)) return result;
            SystemClock.sleep(45);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("AudioTrack state did not arrive: " + current.get().state.message);
    }

    private static void click(Instrumentation test, Dialog dialog, String text) {
        test.runOnMainSync(() -> {
            android.view.View button = find(dialog.findViewById(android.R.id.content), text);
            require(button != null && button.performClick(), text + " visible and actionable");
        });
        test.waitForIdleSync();
    }

    private static android.view.View find(android.view.View view, String text) {
        if (view instanceof android.widget.TextView && text.contentEquals(((android.widget.TextView) view).getText())) return view;
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                android.view.View result = find(group.getChildAt(i), text);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void writeLongFixture(File file) throws Exception {
        CastFormatChecks.writeSource(file);
        try (RandomAccessFile wav = new RandomAccessFile(file, "rw")) {
            byte[] block = new byte[(int) wav.length() - 44];
            wav.seek(44);
            wav.readFully(block);
            for (int i = 1; i < 4; i++) wav.write(block);
            wav.seek(4);
            wav.writeInt(Integer.reverseBytes((int) wav.length() - 8));
            wav.seek(40);
            wav.writeInt(Integer.reverseBytes((int) wav.length() - 44));
        }
    }

    private static final class Output {
        final PlaybackService.State state;
        final JSONObject facts;
        Output(PlaybackService.State state, JSONObject facts) { this.state = state; this.facts = facts; }
    }

    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}

