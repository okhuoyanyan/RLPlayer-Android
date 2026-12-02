package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Collections;

/** Owns the DSP producer and consumes its published blocks in order. */
final class PhoneCastAudio implements MobileRtaNet.Source {
    static final class Request {
        final Context context;
        final MusicLibrary.Track track;
        final long positionMs;
        final PlaybackService.Processing processing;

        Request(Context context, MusicLibrary.Track track, long positionMs, PlaybackService.Processing processing) {
            this.context = context;
            this.track = track;
            this.positionMs = Math.max(0, positionMs);
            this.processing = processing;
        }

        Request at(long positionMs) { return new Request(context, track, positionMs, processing); }
    }

    private final Thread producer;
    private volatile GrowingPcm stream;
    private volatile String failure;
    private volatile boolean producerEnded, closed;
    private RandomAccessFile reader;
    private long consumed;
    private RlNetFrames format;

    PhoneCastAudio(Request request) {
        producer = new Thread(() -> produce(request), "RLNet-DSP");
        producer.start();
    }

    private void produce(Request request) {
        File decoded = null, staged = null;
        try {
            Context context = request.context;
            MusicLibrary.Track track = request.track;
            PlaybackService.Processing options = request.processing;
            long at = request.positionMs;
            File cache = new File(context.getCacheDir(), "phone-cast");
            if (!cache.isDirectory() && !cache.mkdirs()) throw new IOException(UiStrings.t("无法建立 RLNet 手机缓存"));
            LocalAudio local = new LocalAudio(context, cache);
            Uri source = track.uri;
            LocalAudio.PcmSource pcm = local.sourcePcm(source);
            LocalAudio.DsdSource dsd = pcm == null ? local.sourceDsd(source) : null;
            if (dsd == null && (track.sourceDsdRate > 0 || AudioMetadata.dsdName(track.sourceName, track.mimeType))) {
                staged = local.stage(source, LocalAudio.MAX_RIFF_BYTES);
                source = Uri.fromFile(staged);
                dsd = local.sourceDsd(source);
                if (dsd == null) throw new IOException(UiStrings.t("手机引擎无法识别此 DSD 音源"));
            }
            if (dsd != null) {
                options = options.forDsdSource(dsd.level);
                if (track.isCueTrack()) throw new IOException(UiStrings.t("DSD 音源暂不支持 CUE 分轨投放"));
                if (options.dsd == 0 && "bit_perfect".equals(options.effects.optString("playbackMode"))) {
                    local.streamRlNetDsdSource(source, dsd, at, this::publish);
                    return;
                }
                if (options.dsd > 0 && dsd.level >= 1024)
                    throw new IOException(UiStrings.t("当前音源已达到 DSD1024，无法继续升频。"));
                if (options.dsd > 0 && dsd.level == 64 && !LocalAudio.incompatibleDsdConversionEffects(options.effects)) {
                    local.streamDsd64RlNet(source, options.dsd, options.effects, this::publish, at);
                    return;
                }
                decoded = File.createTempFile("rl-dsd-input-", ".wav", cache);
                local.decodeDsd(source, decoded, options.dsd > 0);
                source = Uri.fromFile(decoded);
            } else if (pcm == null) {
                if (track.isCueTrack()) throw new IOException(UiStrings.t("RLNet 的 CUE 分轨需要 PCM WAV 或 FLAC 音源"));
                decoded = File.createTempFile("rl-decoded-input-", ".wav", cache);
                PlatformPcmDecoder.decode(context, source, decoded);
                source = Uri.fromFile(decoded);
            }
            if (options.dsd > 0) {
                local.streamPcmDsdWire(source, track, options.dsd, options.effects, (timeline, plan) -> publish(plan),
                        at, null, track.isCueTrack() ? Collections.singletonList(
                                new CueTimeline.Entry(0, track.cueStart75, track.cueEnd75)) : Collections.emptyList());
            } else {
                JSONObject effects = ReplayGain.playback(context, track, options.effects, 0);
                local.streamRlNetPcm(source, track, options, effects, at, this::publish);
            }
        } catch (Exception | LinkageError error) {
            failure = error.getMessage() == null ? UiStrings.t("手机 RLNet 音频处理失败") : error.getMessage();
        } finally {
            if (decoded != null) decoded.delete();
            if (staged != null) staged.delete();
            producerEnded = true;
            if (closed && stream != null) stream.file.delete();
        }
    }

    private void publish(GrowingPcm plan) { stream = plan; }

    @Override public RlNetFrames format() throws IOException {
        checkFailure();
        GrowingPcm plan = stream;
        if (format == null && plan != null) {
            format = new RlNetFrames(plan.wave.rate, plan.wave.bits, plan.wave.channels,
                    plan.rawDsdWire ? plan.engineRate : 0);
        }
        return format;
    }

    @Override public int dsdMultiple() { return stream == null || !stream.rawDsdWire ? 0 : stream.dsdMultiple; }

    @Override public int validBits() {
        GrowingPcm plan = stream;
        if (plan == null) return 0;
        JSONObject facts = plan.reportedFacts();
        return facts == null ? plan.engineValidBits : facts.optInt("engineValidBits", plan.engineValidBits);
    }

    @Override public long startPositionMs() {
        GrowingPcm plan = stream;
        return plan == null ? 0 : plan.startFrame() * 1000 / plan.wave.rate;
    }

    @Override public long totalFrames() {
        GrowingPcm plan = stream;
        return plan == null ? 0 : plan.done ? plan.frames : Math.max(plan.frames, plan.wave.frames - plan.startFrame());
    }

    @Override public long available() throws IOException {
        checkFailure();
        GrowingPcm plan = stream;
        return plan == null ? 0 : plan.frames - consumed;
    }

    @Override public boolean done() throws IOException {
        checkFailure();
        return stream != null && stream.done;
    }

    @Override public boolean ready() throws IOException {
        checkFailure();
        GrowingPcm plan = stream;
        if (plan == null) return false;
        // A small phone-side reserve lets the receiver start while the next DSP block is still in flight.
        if (plan.rawDsdWire && plan.dsdMultiple >= 256 && plan.inputBits > 1)
            return plan.readyAt(0);
        return plan.frames >= plan.wave.rate / 3;
    }

    private void checkFailure() throws IOException {
        if (failure != null) throw new IOException(failure);
        GrowingPcm plan = stream;
        if (plan != null && plan.failure != null) throw new IOException(plan.failure);
        if (producerEnded && (plan == null || !plan.done))
            throw new IOException(UiStrings.t("手机音频处理提前结束"));
    }

    @Override public void read(byte[] bytes, int offset, int frames) throws IOException {
        GrowingPcm plan = stream;
        if (plan == null || frames <= 0 || frames > available()) throw new IOException(UiStrings.t("RLNet 音频缓存还未就绪"));
        if (reader == null) reader = new RandomAccessFile(plan.file, "r");
        while (frames > 0) {
            int count = plan.contiguousDsdFrames(consumed, frames);
            int length = count * plan.wave.frameBytes;
            reader.seek(plan.dsdFileOffset(consumed));
            reader.readFully(bytes, offset, length);
            consumed += count;
            offset += length;
            frames -= count;
        }
        plan.consumeAt(plan.startFrame() + consumed);
    }

    @Override public void close() throws IOException {
        closed = true;
        producer.interrupt();
        try { if (reader != null) reader.close(); }
        finally { if (producerEnded && stream != null) stream.file.delete(); }
    }
}
