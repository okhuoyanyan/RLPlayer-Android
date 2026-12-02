package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class CuePlaybackChecks {
    private static final int RATE = 44100;

    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "cue-playback-").toFile();
        File wave = new File(dir, "source.wav"), flac = new File(dir, "source.flac"), decoded = new File(dir, "reference.wav");
        File extracted = new File(dir, "excerpt.wav");
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> boundService = new AtomicReference<>();
        CountDownLatch available = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                boundService.set(((PlaybackService.LocalBinder) binder).service()); available.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { boundService.set(null); }
        };
        boolean bound = false, isolated = false;
        try {
            Files.write(wave.toPath(), fixture());
            try (InputStream source = test.getContext().getAssets().open("usb-quiet-16.flac")) {
                Files.copy(source, flac.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.createFile(decoded.toPath());
            FlacPcm.decode(flac, decoded);
            compareRange(wave, wave, extracted, false);
            compareRange(flac, decoded, extracted, true);
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && available.await(8, TimeUnit.SECONDS), "连接真实播放服务");
            PlaybackService player = boundService.get();
            PlaybackService.State original = state(test, player);
            require(!original.playing && !original.preparing, "验收前暂停原用户会话");
            isolation.begin(test, player);
            isolated = true;
            MusicLibrary.Track first = track(wave, "CUE 一", 25, 175),
                    second = track(wave, "CUE 二", 175, -1);
            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                player.setQueue(Arrays.asList(first, second), 0, "", 1, new JSONObject());
            });
            await(test, player, s -> s.playing && s.index == 0 && s.positionMs > 120 && s.durationMs == 2000);
            test.runOnMainSync(() -> player.seekTo(850));
            await(test, player, s -> s.playing && s.index == 0 && s.positionMs >= 870 && s.positionMs < 1600);
            PcmTrackOutput firstSink = sink(test, player);
            PlaybackService.State next = await(test, player, s -> s.playing && s.index == 1
                    && s.positionMs >= 90 && s.positionMs < 1100);
            require(next.track.id.equals(second.id) && next.durationMs == 3666
                    && next.processingEvidence.contains("同源分轨连续播放") && sink(test, player) == firstSink,
                    "真实同一工作者和 AudioTrack 连续呈现、相对进度切换到下一 CUE");
            test.runOnMainSync(() -> player.seekTo(2300));
            await(test, player, s -> s.playing && s.index == 1 && s.positionMs >= 2350);
            test.runOnMainSync(player::previous);
            await(test, player, s -> s.playing && s.index == 0 && s.positionMs >= 70 && s.positionMs < 1500);
            test.runOnMainSync(player::next);
            await(test, player, s -> s.playing && s.index == 1 && s.positionMs >= 70 && s.positionMs < 1500);
            await(test, player, s -> s.playing && s.index == 1 && s.positionMs >= 3300);
            await(test, player, s -> !s.playing && !s.preparing && !s.paused);

            MusicLibrary.Track flacTrack = track(flac, "FLAC 分轨", 75, 225);
            test.runOnMainSync(() -> player.setQueue(Collections.singletonList(flacTrack), 0, "", 1, new JSONObject()));
            await(test, player, s -> s.playing && s.positionMs >= 120 && s.durationMs == 2000
                    && s.processingFacts.sourceFormat.equals("FLAC"));
            test.runOnMainSync(() -> player.seekTo(1300));
            await(test, player, s -> s.playing && s.positionMs >= 1350 && s.positionMs < 1900);
            await(test, player, s -> !s.playing && !s.preparing && !s.paused);

            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_ONE);
                player.setQueue(Arrays.asList(first, second), 0, "", 1, new JSONObject());
            });
            await(test, player, s -> s.playing && s.index == 0 && s.positionMs >= 1700 && s.durationMs == 2000);
            await(test, player, s -> s.playing && s.index == 0 && s.positionMs > 30 && s.positionMs < 400);
            test.runOnMainSync(() -> {
                player.stop();
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setQueue(Arrays.asList(first, second), 0, "", 1, new JSONObject());
            });
            await(test, player, s -> s.playing && s.index == 0 && s.positionMs > 200);
            test.runOnMainSync(() -> player.removeQueueItem(1));
            PlaybackService.State removed = await(test, player, s -> !s.playing && !s.preparing && !s.paused);
            require(removed.index == 0 && removed.queue.size() == 1, "删除预接的同源下一首后不会继续播旧分段");

            test.runOnMainSync(() -> {
                try {
                    player.restoreFrom(new MusicLibrary.PlaybackCheckpoint(Arrays.asList(first, second),
                            Collections.emptyList(), 1, 1200, PlaybackService.REPEAT_OFF, false, 1, 0, "", "{}"));
                } catch (org.json.JSONException malformed) { throw new AssertionError(malformed); }
            });
            PlaybackService.State restored = state(test, player);
            require(restored.paused && !restored.playing && restored.positionMs == 1200 && restored.index == 1,
                    "进程恢复等价路径只恢复 CUE 相对进度，不自行出声");
            test.runOnMainSync(player::playPause);
            await(test, player, s -> s.playing && s.index == 1 && s.positionMs >= 1250 && s.positionMs < 3300);
            JSONObject eq = new JSONObject().put("eq", new org.json.JSONArray().put(
                    new JSONObject().put("hz", 997).put("db", -3).put("q", 1.2)));
            test.runOnMainSync(() -> player.setQueue(Collections.singletonList(first), 0, "poly-sinc-short-lp", 4, eq));
            PlaybackService.State processed = await(test, player, s -> s.playing && s.positionMs >= 50
                    && s.renderComplete && s.processingFacts.engineVerified);
            require(processed.durationMs == 2000 && processed.targetRate == RATE * 4
                    && processed.processingFacts.sourceRate == RATE && !processed.processingFacts.stages.isEmpty()
                    && processed.processingEvidence.contains("CUE 分轨"),
                    "真实分轨经 4× DSP，源率及相对时长保留");
            test.runOnMainSync(() -> player.seekTo(1100));
            await(test, player, s -> s.playing && s.positionMs >= 1150 && s.positionMs <= 2000 && s.index == 0);
            test.runOnMainSync(player::stop);
            JSONObject dsd = new JSONObject().put("dsdMultiple", 64);
            test.runOnMainSync(() -> player.setQueue(Collections.singletonList(first), 0, "", 1, dsd));
            PlaybackService.State remodulated = await(test, player, s -> s.playing && s.dsdMultiple == 64 && s.presentedFrames > 0);
            require(remodulated.track.id.equals(first.id) && Math.abs(remodulated.durationMs - 2000) <= 25
                    && remodulated.processingEvidence.contains("CUE 分轨"), "DSD 试听只调制当前 CUE 分轨");
            return "CUE_PLAYBACK nativeWavExact=true flacSeekExact=true flacPlayback=true sharedAudioTrackSame=true relativeSeek=true"
                    + " previousNext=true eof=true repeatOne=true removedSuccessor=true resumeRelative=true"
                    + " fourTimesDsp=true relativeDspSeek=true remodulatedDsdCue=true originalSessionRestored=true";
        } finally {
            try {
                if (isolated && boundService.get() != null) isolation.restoreBeforeUnbind(test, boundService.get());
            } finally {
                if (bound) context.unbindService(connection);
                try {
                    if (isolated) { test.waitForIdleSync(); isolation.saveAndVerify(); }
                } finally {
                    for (File item : new File[]{extracted, decoded, flac, wave}) Files.deleteIfExists(item.toPath());
                    Files.deleteIfExists(dir.toPath());
                }
            }
        }
    }

    private static void compareRange(File source, File reference, File extracted, boolean flac) throws Exception {
        try (RandomAccessFile expected = new RandomAccessFile(reference, "r");
             ParcelFileDescriptor in = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
             ParcelFileDescriptor out = ParcelFileDescriptor.open(extracted,
                     ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE)) {
            PcmTrackOutput.Wave format = PcmTrackOutput.Wave.read(expected);
            long first = CueTimeline.frame(7, format.rate);
            long end = Math.min(format.frames, first + 3359);
            require(end > first + 20, "独立对照段有实际采样");
            long[] progress = {0};
            JSONObject facts = new JSONObject(NativeDsp.renderCuePcm(in.getFd(), out.getFd(), first, end, format.rate, flac,
                    written -> progress[0] = written));
            try (RandomAccessFile result = new RandomAccessFile(extracted, "r")) {
                PcmTrackOutput.Wave actual = PcmTrackOutput.Wave.read(result);
                int size = Math.toIntExact((end - first) * format.frameBytes);
                byte[] a = new byte[size], b = new byte[size];
                expected.seek(format.offset + first * format.frameBytes);
                result.seek(actual.offset);
                expected.readFully(a);
                result.readFully(b);
                require(facts.getLong("outputFrames") == end - first && actual.frames == end - first
                        && progress[0] == end - first && actual.rate == format.rate && Arrays.equals(a, b),
                        "CUE 精确首/尾采样及原始 PCM 内容一致");
            }
        }
    }

    private static PcmTrackOutput sink(Instrumentation test, PlaybackService player) throws Exception {
        Field field = PlaybackService.class.getDeclaredField("pcm");
        field.setAccessible(true);
        AtomicReference<PcmTrackOutput> value = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { value.set((PcmTrackOutput) field.get(player)); }
            catch (IllegalAccessException error) { throw new AssertionError(error); }
        });
        return value.get();
    }

    private static MusicLibrary.Track track(File source, String title, long start, long end) {
        return new MusicLibrary.Track("qa-cue-" + start, Uri.fromFile(source), title, "", "CUE test", 0, RATE, 16,
                source.getName().endsWith(".flac") ? "audio/flac" : "audio/wav",
                null, "", 0, 0, false, 0, 0, source.getName(), start, end);
    }

    static byte[] fixture() {
        int frames = RATE * 6, size = frames * 4;
        ByteBuffer result = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN);
        result.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + size)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 2).putInt(RATE).putInt(4 * RATE).putShort((short) 4).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(size);
        for (int n = 0; n < frames; n++) {
            result.putShort((short) (Math.sin(n * .071) * 128));
            result.putShort((short) (Math.cos(n * .118) * 128));
        }
        return result.array();
    }

    private static PlaybackService.State state(Instrumentation test, PlaybackService player) {
        AtomicReference<PlaybackService.State> snapshot = new AtomicReference<>();
        test.runOnMainSync(() -> snapshot.set(player.state()));
        return snapshot.get();
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService player, Predicate<PlaybackService.State> condition) {
        long deadline = SystemClock.elapsedRealtime() + 12000;
        PlaybackService.State last;
        do {
            last = state(test, player);
            require(last.error.isEmpty(), last.error);
            if (condition.test(last)) return last;
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("CUE timeout at " + last.index + " pos=" + last.positionMs + " duration=" + last.durationMs);
    }

    private static void require(boolean condition, String reason) { if (!condition) throw new AssertionError(reason); }
}
