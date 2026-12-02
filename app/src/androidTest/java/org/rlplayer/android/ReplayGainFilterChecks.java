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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class ReplayGainFilterChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        File wav = File.createTempFile("rg-filter-check-", ".wav", context.getCacheDir());
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> reference = new AtomicReference<>();
        CountDownLatch bound = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                reference.set(((PlaybackService.LocalBinder) binder).service());
                bound.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { reference.set(null); }
        };
        boolean attached = false, isolated = false;
        try {
            write(wav);
            MusicLibrary.Track track = new MusicLibrary.Track("rg-" + UUID.randomUUID(), Uri.fromFile(wav),
                    "响度与滤波验证", "Instrumentation", "ReplayGain", 6000, 44100, 16, "audio/wav", null);
            Map<String, String> tags;
            try (java.io.FileInputStream stream = new java.io.FileInputStream(wav)) { tags = ReplayGain.tags(stream); }
            ReplayGain.Adjustment album = ReplayGain.calculate(tags, ReplayGain.ALBUM, 0);
            ReplayGain.Adjustment byTrack = ReplayGain.calculate(tags, ReplayGain.TRACK, 0);
            require(album != null && album.db == -6 && byTrack != null && byTrack.db < -2.5
                    && "true_peak".equals(byTrack.peak), "读取 WAV ID3 增益并优先限制 true peak");
            require(ReplayGain.calculate(Collections.singletonMap("REPLAYGAIN_TRACK_GAIN", "3 dB"), ReplayGain.TRACK, 0) == null,
                    "缺峰值时不增益");
            require(ReplayGain.calculate(tags, ReplayGain.OFF, 0) == null, "默认不处理");
            JSONObject options = new JSONObject().put(ReplayGain.KEY, ReplayGain.ALBUM);
            require(!ReplayGain.playback(context, track, options, 64).has("replayGainAppliedDb"), "PCM→DSD严格旁路");
            JSONObject sourceOnly = new JSONObject(options.toString()).put("playbackMode", "bit_perfect");
            require(!ReplayGain.playback(context, track, sourceOnly, 0).has("replayGainAppliedDb")
                    && !StudioBank.requiresDsp(sourceOnly), "位完美不会启用 ReplayGain DSP");
            LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
            LocalAudio.Rendered gainOutput = audio.render(track.uri, 0, "",
                    ReplayGain.playback(context, track, options, 0));
            try {
                double measured = 20 * Math.log10(rms(gainOutput.wav, 264600, 16) / rms(wav, 264600, 16));
                require(Math.abs(measured + 6) < .12, "原生输出实际应用 −6 dB，实测 " + measured);
            } finally { gainOutput.wav.delete(); }
            double matchedA, matchedB;
            try (FilterAudition.Pair pair = FilterAudition.render(context, track, 750, 2,
                    "poly-sinc-short-lp", "poly-sinc-short-mp", options)) {
                matchedA = rms(pair.a.file, 352800, 24) * pair.a.volume;
                matchedB = rms(pair.b.file, 352800, 24) * pair.b.volume;
                require(pair.rate == 88200 && pair.a.volume <= .25f && pair.b.volume <= .25f && matchedA > 0
                        && Math.abs(20 * Math.log10(matchedA / matchedB)) < .01, "真实滤波输出短片段按 RMS 对齐");
            }
            attached = context.bindService(new Intent(context, PlaybackService.class), connection, Context.BIND_AUTO_CREATE);
            require(attached && bound.await(8, TimeUnit.SECONDS), "连接真实播放服务");
            PlaybackService service = reference.get();
            isolation.begin(test, service);
            isolated = true;
            test.runOnMainSync(() -> {
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.setQueue(Collections.singletonList(track), 0, "", 1, options);
            });
            PlaybackService.State playing = null;
            long expires = SystemClock.elapsedRealtime() + 10000;
            while (SystemClock.elapsedRealtime() < expires) {
                playing = StudioListenChecks.read(test, service);
                if (!playing.error.isEmpty()) throw new AssertionError(playing.error);
                if (playing.presentedFrames > 0 && playing.processingEvidence.contains("ReplayGain -6.00 dB")) break;
                SystemClock.sleep(60);
            }
            require(playing != null && playing.presentedFrames > 0 && playing.processingEvidence.contains("ReplayGain -6.00 dB"),
                    "正常队列实际应用专辑增益并推进共享音轨");
            return "REPLAY_GAIN_FILTER_PASS RG=-6dB truePeak=true bitPerfect=untouched dsd=untouched matchedRms="
                    + matchedA + "/" + matchedB + " playbackFrames=" + playing.presentedFrames;
        } finally {
            try {
                if (isolated) isolation.restoreBeforeUnbind(test, reference.get());
            } finally {
                if (attached) context.unbindService(connection);
                if (isolated) isolation.saveAndVerify();
                wav.delete();
            }
        }
    }

    private static double rms(File file, long frames, int bits) throws Exception {
        try (RandomAccessFile pcm = new RandomAccessFile(file, "r")) {
            PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.read(pcm);
            require(wave.frames == frames && wave.bits == bits && wave.channels == 2, "实际帧数、位深、双声道与预期一致");
            pcm.seek(wave.offset);
            double total = 0;
            try (java.io.BufferedInputStream data = new java.io.BufferedInputStream(new java.io.FileInputStream(pcm.getFD()))) {
                long count = wave.frames * wave.channels;
                for (long i = 0; i < count; i++) {
                    int lower = data.read(), middle = data.read();
                    double sample = bits == 24 ? (lower | (middle << 8) | ((byte) data.read() << 16)) / 8388608.0
                            : (lower | ((byte) middle << 8)) / 32768.0;
                    total += sample * sample;
                }
                return Math.sqrt(total / count);
            }
        }
    }

    private static void write(File file) throws Exception {
        ByteArrayOutputStream tagBytes = new ByteArrayOutputStream();
        try (DataOutputStream tag = new DataOutputStream(tagBytes)) {
            for (String field : new String[]{"REPLAYGAIN_ALBUM_GAIN\0" + "-6 dB", "REPLAYGAIN_ALBUM_PEAK\0" + "0.85",
                    "REPLAYGAIN_TRACK_GAIN\0" + "+4 dB", "REPLAYGAIN_TRACK_TRUE_PEAK\0" + "1.25", "REPLAYGAIN_TRACK_PEAK\0" + "0.4"}) {
                byte[] bytes = field.getBytes(StandardCharsets.ISO_8859_1);
                tag.writeBytes("TXXX"); tag.writeInt(bytes.length + 1); tag.writeShort(0);
                tag.writeByte(0); tag.write(bytes);
            }
        }
        try (DataOutputStream wav = new DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(file)))) {
            int frames = 6 * 44100, size = frames * 4, chunks = tagBytes.size() + 10;
            wav.writeBytes("RIFF"); le(wav, 36 + size + 8 + chunks + (chunks & 1)); wav.writeBytes("WAVEfmt ");
            le(wav, 16); wav.writeShort(Short.reverseBytes((short) 1)); wav.writeShort(Short.reverseBytes((short) 2));
            le(wav, 44100); le(wav, 176400); wav.writeShort(Short.reverseBytes((short) 4)); wav.writeShort(Short.reverseBytes((short) 16));
            wav.writeBytes("data"); le(wav, size);
            for (int i = 0; i < frames; ++i) for (int channel = 0; channel < 2; ++channel) {
                double edge = Math.min(1, Math.min(i, frames - i - 1) / 4410.0);
                int sample = (int) (edge * (200 * Math.sin(2 * Math.PI * (997 + 502 * channel) * i / 44100.0)
                        + 160 * Math.sin(2 * Math.PI * 19200 * i / 44100.0)));
                wav.writeShort(Short.reverseBytes((short) sample));
            }
            wav.writeBytes("id3 "); le(wav, chunks);
            wav.writeBytes("ID3"); wav.writeByte(3); wav.writeShort(0);
            int n = tagBytes.size();
            wav.writeInt(((n >>> 21) << 24) | (((n >>> 14) & 127) << 16) | (((n >>> 7) & 127) << 8) | (n & 127));
            tagBytes.writeTo(wav);
            if ((chunks & 1) != 0) wav.writeByte(0);
        }
    }

    private static void le(DataOutputStream output, int value) throws Exception {
        output.writeInt(Integer.reverseBytes(value));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
