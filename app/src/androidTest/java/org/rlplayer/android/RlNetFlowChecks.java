package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import org.json.JSONObject;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class RlNetFlowChecks {
    private RlNetFlowChecks() {}

    static String run(Instrumentation test, Bundle args) throws Exception {
        Context context = test.getTargetContext();
        boolean network = args.containsKey("rlnet_fixture");
        boolean virtual = args.containsKey("rlnet_virtual_endpoint");
        boolean sdm = args.containsKey("rlnet_sdm");
        check(!(virtual && sdm), "the virtual audio endpoint accepts only PCM for these tests");
        boolean fromPlaying = args.containsKey("rlnet_source_playing");
        check(!fromPlaying || virtual, "an active phone handoff uses only the quiet PCM fixture");
        boolean portrait = "portrait".equals(args.getString("rlnet_layout"));
        SharedPreferences mode = context.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        SharedPreferences ui = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        Map<String, ?> originalMode = mode.getAll(), originalUi = ui.getAll();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        String store = "rlnet-ui-fixture-" + UUID.randomUUID();
        RemoteModeCredentials vault = new RemoteModeCredentials(context, store);
        File source = File.createTempFile("phone-only-", virtual ? ".wav" : ".flac", context.getCacheDir());
        MainActivity host = null;
        PlaybackService saved = null;
        int originalOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        try {
            if (virtual) writeQuietWave(source);
            else try (InputStream stream = test.getContext().getAssets().open("cold-seek-24.flac")) {
                Files.copy(stream, source.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            MusicLibrary.Track track = new MusicLibrary.Track("rlnet-only-phone", Uri.fromFile(source),
                    "Silver Current", "RLPlayer", "Session 40", 5000, 44100, 24, virtual ? "audio/wav" : "audio/flac", null);
            StudioBank pcmBank = new StudioBank(4, "poly-sinc-short-lp", new JSONObject());
            StudioBank bank = sdm ? pcmBank.withDsd(true, 128) : pcmBank;
            ListeningMode.CUSTOM.save(context);
            bank.save(ui, 0);
            bank.saveActive(ui, 0);
            ui.edit().putBoolean("live_studio", true).putInt("bank", 0).putInt("applied_bank", 0).commit();
            MainActivity activity = PcLibraryHandoffChecks.launchForeground(test, context);
            host = activity;
            originalOrientation = activity.getRequestedOrientation();
            SignalChainChecks.orient(test, activity, !portrait);
            await(() -> StudioListenChecks.activityIsBound(test, activity), 9000, "playback service");
            PlaybackService player = activity.outputService();
            PlaybackService.State initial = StudioListenChecks.read(test, player);
            check(!initial.playing && !initial.preparing, "user is already playing audio");
            isolation.begin(test, player);
            saved = player;
            RemoteModeController controller = (RemoteModeController) field(MainActivity.class, "remoteController").get(activity);
            field(RemoteModeController.class, "credentials").set(controller, vault);
            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                player.setProcessing(bank.preset, bank.multiplier, bank.playbackEffects());
                player.stagePhoneCastQueue(List.of(track), 0, 0);
                activity.navigate(MainActivity.NOW);
            });
            await(() -> onUi(test, () -> activity.room().getHeight() > 0), 4000, "view layout");
            test.waitForIdleSync();
            int gap = onUi(test, () -> {
                View button = find(activity.room(), UiStrings.t("投放"));
                Rect room = new Rect(), action = new Rect();
                check(button != null && button.getGlobalVisibleRect(action) && activity.room().getGlobalVisibleRect(room),
                        "cast action outside visible playback area");
                ImageView art = (ImageView) find(activity.room(), UiStrings.t("专辑封面 · 查看曲目资料"));
                check(art != null && art.getWidth() > 0 && art.getHeight() == art.getWidth(), "cover is not square");
                return Math.round((room.bottom - action.bottom) / context.getResources().getDisplayMetrics().density);
            });
            check(gap >= 0 && gap <= 18, "bottom gap " + gap + " dp");
            capture(test, activity, "now", portrait);
            StudioListenChecks.press(test, activity, UiStrings.t("投放"));
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("UPnP 投放"))
                    && ExperienceUiChecks.has(test, UiStrings.t("遥控电脑版")), 5000, "separate cast and remote control entries");
            check(!ExperienceUiChecks.has(test, "在电脑继续听"), "retired PC-library handoff is still offered in casting");
            if (!network) {
                // The first cast menu is separate from the RLNet destination sheet.
                RemoteModeUiChecks.screenshot(test, activity, "rl-cast");
                return "layout=" + (portrait ? "portrait" : "landscape") + " bottomGapDp=" + gap;
            }
            String pcName = args.getString("rlnet_fixture");
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("更多输出"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("RLNet 电脑"));
            await(() -> ExperienceUiChecks.has(test, pcName), 11000, "discovered PC");
            capture(test, activity, "cast", portrait);
            if (fromPlaying) {
                test.runOnMainSync(() -> player.setQueue(List.of(track), 0, bank.preset, bank.multiplier, bank.playbackEffects()));
                await(() -> {
                    PlaybackService.State local = StudioListenChecks.read(test, player);
                    return local.playing && local.positionMs >= 275;
                }, 16000, "phone is physically playing before cast");
            }
            ExperienceUiChecks.selectSheetOption(test, pcName);
            await(() -> onUi(test, () -> activity.phoneCastState() != null && activity.phoneCastState().renderedFrames > 0),
                    60000, "first rendered phone frame");
            check(!onUi(test, activity::remoteMode), "casting switched to remote library");
            Field job = field(RemoteModeController.class, "phoneCast");
            PhoneCastAudio.Request reference = onUi(test, () -> {
                try { return (PhoneCastAudio.Request) job.get(controller); }
                catch (IllegalAccessException failure) { throw new AssertionError(failure); }
            });
            check(reference != null && (!fromPlaying || reference.positionMs >= 275) && !StudioListenChecks.read(test, player).playing,
                    "phone did not hand playback to PC at its current position");
            JSONObject grant = vault.read();
            String address = grant.getString("address"), token = grant.getString("token");
            check(address.equals(args.getString("rlnet_origin")), "wrong discovery target");
            check(remote(address, "/library?q=Silver%20Current", token).getJSONArray("items").length() == 0,
                    "fixture PC contains the phone song");
            await(() -> onUi(test, () -> activity.phoneCastState() == null), 20000, "phone stream completion");
            JSONObject result = remote(address, "/rlnet/status", token);
            check("finished".equalsIgnoreCase(result.optString("state")), "receiver state " + result.optString("state"));
            check((sdm ? "sdm" : "pcm").equals(result.optString("format"))
                    && result.optInt("dsdBitRate") == (sdm ? 5644800 : 0), "receiver format");
            long frames = result.getLong("receivedFrames");
            Reference expected = renderedReference(reference);
            check(result.getInt("rate") == 176400 && frames == expected.frames && result.getLong("renderedFrames") == frames
                            && expected.digest.equals(result.optString("transportFnv64")),
                    "receiver does not match local 4x render: " + frames + "@" + result.optInt("rate")
                            + " expected " + expected.frames + " / " + expected.digest + " received " + result.optString("transportFnv64"));
            String output = result.optString("output");
            check(virtual ? output.contains("VBMatrix In 2") && result.optBoolean("exactOutput")
                            && result.optInt("outputRate") == 176400 && result.optInt("outputBits") == 24
                          : "Null".equals(output), "wrong test output: " + output);
            if (args.containsKey("rlnet_live_changes")) {
                StudioListenChecks.press(test, activity, UiStrings.t("投放"));
                ExperienceUiChecks.selectSheetOption(test, UiStrings.t("更多输出"));
                ExperienceUiChecks.selectSheetOption(test, UiStrings.t("RLNet 电脑"));
                ExperienceUiChecks.selectSheetOption(test, pcName);
                await(() -> onUi(test, () -> activity.phoneCastState() != null && activity.phoneCastState().renderedFrames > 0),
                        16000, "replay to trusted PC");
                test.runOnMainSync(activity::toggleLocal);
                await(() -> onUi(test, () -> activity.phoneCastState() != null
                        && activity.phoneCastState().phase == MobileRtaNet.Phase.PAUSED), 5000, "PC paused");
                test.runOnMainSync(() -> activity.saveBank(bank.withPcm(2, bank.preset, bank.effects)));
                await(() -> onUi(test, () -> activity.phoneCastState() != null && activity.phoneCastState().rate == 88200
                        && activity.phoneCastState().phase == MobileRtaNet.Phase.PAUSED), 14000, "changed phone settings while paused");
                test.runOnMainSync(activity::toggleLocal);
                await(() -> onUi(test, () -> activity.phoneCastState() != null && activity.phoneCastState().rate == 88200
                        && activity.phoneCastState().renderedFrames > 0), 10000, "PC rendered new sample rate");
                check(!StudioListenChecks.read(test, player).playing && remote(address, "/rlnet/status", token).getInt("rate") == 88200,
                        "new settings played on wrong output");
                test.runOnMainSync(activity::stopPhoneCast);
            }
            test.runOnMainSync(activity::chooseListeningMode);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("遥控模式"));
            ExperienceUiChecks.selectSheetOption(test, pcName);
            await(() -> onUi(test, activity::remoteMode), 12000, "one-tap trusted reconnection");
            test.runOnMainSync(() -> activity.navigate(MainActivity.LIBRARY));
            check(remote(address, "/library?q=Desk%20Reference", token).getJSONArray("items").length() == 1,
                    "PC-only track missing from remote library");
            await(() -> onUi(test, () -> find(activity.room(), "Desk Reference") != null), 10000, "PC-only title in remote library UI");
            capture(test, activity, "library", portrait);
            test.runOnMainSync(() -> activity.navigate(MainActivity.STUDIO));
            JSONObject desk = remote(address, "/studio", token);
            check(desk.optJSONArray("slots") != null && desk.getJSONArray("slots").length() == 4, "PC banks");
            capture(test, activity, "studio", portrait);
            return "layout=" + (portrait ? "portrait" : "landscape") + " bottomGapDp=" + gap + " pcSongMatches=0 input=" + (virtual ? "WAV44100" : "FLAC44100")
                    + " pcRate=176400 pcReceived=" + frames + " pcRendered=" + result.getLong("renderedFrames")
                    + " format=" + result.optString("format") + " dsdBitRate=" + result.optInt("dsdBitRate")
                    + " fromPlaying=" + fromPlaying + " sourceStartMs=" + reference.positionMs
                    + " pcOutput=" + output + " exact=" + result.optBoolean("exactOutput")
                    + " sourceWaits=" + result.optLong("sourceWaitEvents") + " fingerprint=" + result.optString("transportFnv64") + " remotePcOnlySong=1 remoteBanks=4"
                    + " changed2xWhilePaused=" + args.containsKey("rlnet_live_changes");
        } finally {
            if (host != null) {
                MainActivity ending = host;
                int orientation = originalOrientation;
                test.runOnMainSync(() -> { ending.stopPhoneCast(); ending.setRequestedOrientation(orientation); });
            }
            StudioListenChecks.restorePrefs(mode, originalMode);
            StudioListenChecks.restorePrefs(ui, originalUi);
            if (saved != null) isolation.restoreBeforeUnbind(test, saved);
            if (host != null) test.runOnMainSync(host::finish);
            context.deleteSharedPreferences(store);
            source.delete();
            if (saved != null) isolation.saveAndVerify();
        }
    }

    private record Reference(long frames, String digest) {}

    private static void writeQuietWave(File file) throws Exception {
        int rate = 44100, frames = rate * 5;
        java.nio.ByteBuffer data = java.nio.ByteBuffer.allocate(44 + frames * 6).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x46464952).putInt(36 + frames * 6).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(rate).putInt(rate * 6).putShort((short) 6).putShort((short) 24)
                .putInt(0x61746164).putInt(frames * 6);
        for (int n = 0; n < frames; ++n) for (int channel = 0; channel < 2; ++channel) {
            int value = (int) Math.round((channel == 0 ? 65 : 117)
                    * Math.sin(2 * Math.PI * (channel == 0 ? 431 : 617) * n / rate));
            data.put((byte) value).put((byte) (value >> 8)).put((byte) (value >> 16));
        }
        Files.write(file.toPath(), data.array());
    }

    private static Reference renderedReference(PhoneCastAudio.Request request) throws Exception {
        try (PhoneCastAudio source = new PhoneCastAudio(request)) {
            long limit = SystemClock.elapsedRealtime() + 25000, frames = 0, hash = 0xcbf29ce484222325L;
            RlNetFrames format;
            while ((format = source.format()) == null) {
                check(SystemClock.elapsedRealtime() < limit, "reference DSP format timed out");
                SystemClock.sleep(5);
            }
            byte[] bytes = new byte[4096 * format.frameBytes];
            while (true) {
                int count = (int) Math.min(4096, source.available());
                if (count == 0) {
                    if (source.done()) break;
                    check(SystemClock.elapsedRealtime() < limit, "reference DSP samples timed out");
                    SystemClock.sleep(2);
                    continue;
                }
                source.read(bytes, 0, count);
                for (int i = 0; i < count * format.frameBytes; ++i)
                    hash = (hash ^ (bytes[i] & 255)) * 0x100000001b3L;
                frames += count;
            }
            // The FIR engine flushes its filter tail after the last source sample.
            long songFrames = 882000 - request.positionMs * format.rate / 1000;
            check(frames >= songFrames && frames < songFrames + 2000, "unexpected reference duration: " + frames);
            return new Reference(frames, Long.toUnsignedString(hash));
        }
    }

    private static JSONObject remote(String address, String path, String token) throws Exception {
        return RemoteModeTransport.json(address, "GET", path, token, null);
    }

    private static void capture(Instrumentation test, MainActivity activity, String label, boolean portrait) throws Exception {
        if (portrait) { RemoteModeUiChecks.screenshot(test, activity, "rl-" + label); return; }
        android.view.Window window = activity.getWindow();
        if (label.equals("cast")) {
            Field destination = field(MainActivity.class, "destinationSheet");
            PlayerSheet sheet = onUi(test, () -> {
                try { return (PlayerSheet) destination.get(activity); }
                catch (IllegalAccessException failure) { throw new AssertionError(failure); }
            });
            check(sheet != null && onUi(test, sheet::showing), "RLNet destination sheet is not showing");
            window = ((PlayerDialog) field(PlayerSheet.class, "dialog").get(sheet)).getWindow();
        }
        test.waitForIdleSync();
        SystemClock.sleep(220);
        android.graphics.Bitmap rendered = MobileRefinementChecks.copyWindow(test, window);
        File file = File.createTempFile("remote-ui-rl-" + label + "-", ".png", activity.getCacheDir());
        try (java.io.OutputStream output = Files.newOutputStream(file.toPath())) {
            check(rendered.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output), "UI capture failed");
        } finally { rendered.recycle(); }
        Bundle evidence = new Bundle();
        evidence.putString("stream", "\nREMOTE_UI_CAPTURE_RL-" + label.toUpperCase(java.util.Locale.ROOT) + "=" + file + "\n");
        test.sendStatus(0, evidence);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static View find(View view, String text) {
        if (text.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())
                || view instanceof android.widget.TextView label && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); ++i) {
            View match = find(group.getChildAt(i), text);
            if (match != null) return match;
        }
        return null;
    }

    private static <T> T onUi(Instrumentation test, Supplier<T> operation) {
        AtomicReference<T> value = new AtomicReference<>();
        test.runOnMainSync(() -> value.set(operation.get()));
        return value.get();
    }

    private static void await(BooleanSupplier ready, int timeout, String condition) {
        long end = SystemClock.elapsedRealtime() + timeout;
        do {
            if (ready.getAsBoolean()) return;
            SystemClock.sleep(45);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError("Timed out waiting for " + condition);
    }

    private static void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
