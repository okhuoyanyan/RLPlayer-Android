package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class ColdSeekChecks {
    private static final int RATE = 44100, ENGINE = RATE * 32;
    private static final long COLD = 283601, FORWARD = 309137, BACK = 124783;

    static String precision(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        File source = File.createTempFile("pcm-seek-comparison-", ".wav", context.getCacheDir());
        StringBuilder result = new StringBuilder("PCM_COLD_SEEK_PRECISE");
        try {
            fixture(source, 8, true);
            for (String preset : new String[]{"poly-sinc-short-lp", "poly-sinc-short-mp"}) {
                JSONObject effects = new JSONObject();
                if (preset.endsWith("-mp")) effects.put("volumeDb", -6);
                LocalAudio.Rendered full = null, suffix = null;
                long ms = 4841;
                try {
                    full = audio.renderStreaming(Uri.fromFile(source), ENGINE, preset, effects, 0, ignored -> {}, 0,
                            (wanted, channels, bits, sourceRate, dsd) -> new int[]{176400, 24});
                    suffix = audio.renderStreaming(Uri.fromFile(source), ENGINE, preset, effects, 0, ignored -> {}, ms,
                            (wanted, channels, bits, sourceRate, dsd) -> new int[]{176400, 24});
                    long origin = suffix.facts.getLong("monitorStartFrame");
                    require(origin == (ms * RATE / 1000) * 4
                            && suffix.facts.getLong("monitorSourceReadStartFrame") > 0, "真实非零起读和精确监听原点");
                    compareSuffix(full.wav, suffix.wav, origin);
                    result.append("\n").append(preset).append(" origin=").append(origin)
                            .append(" exactFrames=").append(suffix.facts.getLong("outputFrames"));
                } finally {
                    if (full != null) Files.deleteIfExists(full.wav.toPath());
                    if (suffix != null) Files.deleteIfExists(suffix.wav.toPath());
                }
            }
            LocalAudio.Rendered shaped = audio.renderStreaming(Uri.fromFile(source), ENGINE, "poly-sinc-short-lp",
                    new JSONObject().put("shaper", "NS4"), 0, ignored -> {}, 4841,
                    (wanted, channels, bits, sourceRate, dsd) -> new int[]{176400, 24});
            try {
                require(shaped.facts.getLong("monitorStartFrame") == 0 && !shaped.facts.getBoolean("monitorFastSeekEligible"),
                        "噪声整形保留从曲首的真实历史");
            } finally { Files.deleteIfExists(shaped.wav.toPath()); }
            result.append("\n").append(flacPrecision(test, audio));
            return result.toString();
        } finally { Files.deleteIfExists(source.toPath()); }
    }

    private static String flacPrecision(Instrumentation test, LocalAudio audio) throws Exception {
        File dir = Files.createTempDirectory(test.getTargetContext().getCacheDir().toPath(), "pcm-seek-flac-").toFile();
        File encoded = new File(dir, "source.flac"), decoded = new File(dir, "reference.wav");
        LocalAudio.Rendered full = null, suffix = null;
        try {
            try (var input = test.getContext().getAssets().open("cold-seek-24.flac")) {
                Files.copy(input, encoded.toPath());
            }
            require(decoded.createNewFile() && FlacPcm.decode(encoded, decoded) == 24, "24 位 FLAC 参考全解码");
            JSONObject effect = new JSONObject();
            LocalAudio.SinkFormat format = (rate, channels, bits, sourceRate, dsd) -> new int[]{176400, 24};
            full = audio.renderStreaming(Uri.fromFile(decoded), ENGINE, "poly-sinc-short-lp", effect, 0,
                    ignored -> {}, 0, format);
            suffix = audio.renderStreaming(Uri.fromFile(encoded), ENGINE, "poly-sinc-short-lp", effect, 0,
                    ignored -> {}, 3123, format);
            require(suffix.facts.getBoolean("monitorDirectFlac") && suffix.facts.getLong("monitorSourceReadStartFrame") > 0,
                    "直接从 FLAC 非零源帧预卷，未先落整曲 WAV");
            long origin = suffix.facts.getLong("monitorStartFrame");
            compareSuffix(full.wav, suffix.wav, origin);
            return "FLAC24 direct origin=" + origin + " exactFrames=" + suffix.facts.getLong("outputFrames");
        } finally {
            if (full != null) Files.deleteIfExists(full.wav.toPath());
            if (suffix != null) Files.deleteIfExists(suffix.wav.toPath());
            Files.deleteIfExists(encoded.toPath()); Files.deleteIfExists(decoded.toPath()); Files.deleteIfExists(dir.toPath());
        }
    }

    static String playback(Instrumentation test, boolean tf) throws Exception {
        Context app = test.getTargetContext();
        LocalAudio audio = new LocalAudio(app.getContentResolver(), app.getCacheDir());
        Uri source = null;
        LocalAudio.PcmSource format = null;
        String sourceName = "private silent WAV";
        File synthetic = null;
        if (tf) {
            for (Uri candidate : TfReadChecks.authorizedWaves(app)) {
                LocalAudio.PcmSource possible = audio.sourcePcm(candidate);
                if (possible == null || possible.rate != RATE || possible.channels != 2 || possible.frames < RATE * 315L) continue;
                if (format == null || possible.frames > format.frames) {
                    source = candidate; format = possible; sourceName = TfReadChecks.documentName(candidate);
                }
            }
            require(source != null, "已授权 TF 目录没有至少 315 秒、44.1 kHz 双声道 WAV");
        } else {
            synthetic = File.createTempFile("pcm-seek-session-", ".wav", app.getCacheDir());
            fixture(synthetic, 316, false);
            source = Uri.fromFile(synthetic);
            format = audio.sourcePcm(source);
        }
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(app);
        CountDownLatch connected = new CountDownLatch(1);
        AtomicReference<PlaybackService> reference = new AtomicReference<>();
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                reference.set(((PlaybackService.LocalBinder) binder).service()); connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { reference.set(null); }
        };
        boolean bound = false, diagnostic = false;
        try {
            bound = app.bindService(PlaybackService.intent(app), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(8, TimeUnit.SECONDS), "绑定播放服务");
            PlaybackService service = reference.get();
            PlaybackService.State original = state(test, service);
            require(!original.playing && !original.preparing && !original.buffering, "从暂停/停止状态启动诊断，原会话不打断");
            isolation.begin(test, service); diagnostic = true;
            JSONObject effects = new JSONObject();
            if (tf) effects.put("volumeDb", -42);
            MusicLibrary.Track track = new MusicLibrary.Track("cold-seek-" + UUID.randomUUID(), source, sourceName,
                    "", "", format.frames * 1000 / RATE, RATE, format.bits, "audio/wav", null);
            test.runOnMainSync(() -> {
                service.setQueue(Collections.emptyList(), 0, "", 1, new JSONObject());
                service.enqueue(track);
                service.setProcessing("poly-sinc-short-lp", 32, effects);
                service.seekTo(COLD);
            });
            long clock = SystemClock.elapsedRealtime();
            test.runOnMainSync(service::playPause);
            StringBuilder report = new StringBuilder("PCM_COLD_SEEK_PLAYBACK source=").append(sourceName);
            prove(test, service, "cold", COLD, clock, report);
            for (long position : new long[]{FORWARD, BACK}) {
                clock = SystemClock.elapsedRealtime();
                test.runOnMainSync(() -> service.seekTo(position));
                prove(test, service, position == FORWARD ? "forward" : "backward", position, clock, report);
            }
            return report.toString();
        } finally {
            try {
                if (diagnostic && reference.get() != null) isolation.restoreBeforeUnbind(test, reference.get());
            } finally {
                if (bound) app.unbindService(connection);
                test.waitForIdleSync();
                if (diagnostic) isolation.saveAndVerify();
                if (synthetic != null) Files.deleteIfExists(synthetic.toPath());
            }
        }
    }

    private static void prove(Instrumentation test, PlaybackService service, String label, long expected, long start,
                              StringBuilder report) throws Exception {
        var sourceStream = PlaybackService.class.getDeclaredField("stream");
        sourceStream.setAccessible(true);
        PlaybackService.State first = await(test, service, s -> s.targetRate == ENGINE && s.monitorRate > 0
                && s.presentedFrames > 0 && s.playing && Math.abs(s.positionMs - expected) < 1100, label);
        long firstMs = SystemClock.elapsedRealtime() - start;
        AtomicReference<GrowingPcm> stream = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { stream.set((GrowingPcm) sourceStream.get(service)); }
            catch (IllegalAccessException error) { throw new AssertionError(error); }
        });
        GrowingPcm actual = stream.get();
        require(actual != null && actual.startFrame() > 0 && Math.abs(actual.startPositionMs() - expected) <= 1,
                "native origin honors " + expected + "ms instead of rendering from zero");
        PlaybackService.State advanced = await(test, service, s -> s.playing && s.presentedFrames > first.presentedFrames
                && s.positionMs >= first.positionMs + 170, label + " advances");
        report.append("\n").append(label).append(" requestedMs=").append(expected).append(" firstHeadMs=").append(firstMs)
                .append(" monitorHz=").append(first.monitorRate).append(" positionedMs=").append(first.positionMs)
                .append("→").append(advanced.positionMs).append(" originFrame=").append(actual.startFrame())
                .append(" prerollSourceFrames=").append(actual.reportedFacts().optLong("monitorPrerollSourceFrames"));
    }

    private static PlaybackService.State state(Instrumentation test, PlaybackService service) {
        AtomicReference<PlaybackService.State> s = new AtomicReference<>();
        test.runOnMainSync(() -> s.set(service.state()));
        return s.get();
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService service,
                                                Predicate<PlaybackService.State> condition, String step) {
        long deadline = SystemClock.elapsedRealtime() + 14000;
        PlaybackService.State last = state(test, service);
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.test(last)) return last;
            if (!last.error.isEmpty()) throw new AssertionError(step + ": " + last.error);
            SystemClock.sleep(20); last = state(test, service);
        }
        throw new AssertionError(step + ": position=" + last.positionMs + " head=" + last.presentedFrames + " state=" + last.message);
    }

    private static void fixture(File path, int length, boolean random) throws Exception {
        int frames = RATE * length, bytes = frames * 4;
        ByteBuffer head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        head.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(RATE).putInt(RATE * 4).putShort((short) 4).putShort((short) 16).putInt(0x61746164).putInt(bytes);
        try (RandomAccessFile file = new RandomAccessFile(path, "rw")) {
            file.write(head.array()); file.setLength(44L + bytes);
            if (random) {
                Random generator = new Random(1521006);
                ByteBuffer block = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN);
                for (int offset = 0; offset < frames; offset += 4096) {
                    int count = Math.min(4096, frames - offset);
                    block.clear();
                    for (int i = 0; i < count * 2; i++) block.putShort((short)(generator.nextInt(24001) - 12000));
                    file.write(block.array(), 0, count * 4);
                }
            }
        }
    }

    private static void compareSuffix(File full, File suffix, long origin) throws Exception {
        try (RandomAccessFile left = new RandomAccessFile(full, "r"); RandomAccessFile right = new RandomAccessFile(suffix, "r")) {
            PcmTrackOutput.Wave a = PcmTrackOutput.Wave.read(left), b = PcmTrackOutput.Wave.read(right);
            require(a.frameBytes == b.frameBytes && a.rate == b.rate && a.frames == b.frames + origin, "exact WAV layout");
            left.seek(a.offset + origin * a.frameBytes);
            right.seek(b.offset);
            byte[] x = new byte[8192], y = new byte[8192];
            long bytes = b.frames * b.frameBytes;
            while (bytes > 0) {
                int n = (int) Math.min(bytes, x.length);
                left.readFully(x, 0, n); right.readFully(y, 0, n);
                require(Arrays.equals(x, y), "PCM suffix equals continuous render byte for byte");
                bytes -= n;
            }
        }
    }

    private static void require(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}
