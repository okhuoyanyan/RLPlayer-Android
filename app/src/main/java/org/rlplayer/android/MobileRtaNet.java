package org.rlplayer.android;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Network;
import android.net.Uri;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class MobileRtaNet {
    public enum Phase { STARTING, STREAMING, PAUSED, DRAINING, FINISHED, STOPPED, FAILED }

    public static final class State {
        public final Phase phase;
        public final long sentFrames, renderedFrames, totalFrames, startPositionMs;
        public final int rate, bits, validBits, channels, dsdRate, dsdMultiple;
        // wire* = 电脑端实际收到的 RLNet 线上格式；rate/bits/channels 保持源格式供位置换算。
        public final int wireRate, wireBits, wireChannels, wireDsdBitRate;
        // 原始音源格式（用于“线上格式 ← 源格式”标注）；rate/bits 是手机 DSP 送出的线上格式。
        public final int sourceRate, sourceBits, sourceDsdRate;
        public final boolean physicalOutput;
        public final MusicLibrary.Track track;
        public final String detail;

        State(Phase phase, long sentFrames, long renderedFrames, long totalFrames, long startPositionMs,
              RlNetFrames format, int validBits, int dsdMultiple, MusicLibrary.Track track, boolean physicalOutput, String detail) {
            this(phase, sentFrames, renderedFrames, totalFrames, startPositionMs, format, validBits, dsdMultiple,
                    track, physicalOutput, detail, 0, 0, 0, 0, 0, 0, 0);
        }

        State(Phase phase, long sentFrames, long renderedFrames, long totalFrames, long startPositionMs,
              RlNetFrames format, int validBits, int dsdMultiple, MusicLibrary.Track track, boolean physicalOutput, String detail,
              int wireRate, int wireBits, int wireChannels, int wireDsdBitRate,
              int sourceRate, int sourceBits, int sourceDsdRate) {
            this.phase = phase;
            this.sentFrames = sentFrames;
            this.renderedFrames = renderedFrames;
            this.totalFrames = totalFrames;
            this.startPositionMs = startPositionMs;
            rate = format == null ? 0 : format.rate;
            bits = format == null ? 0 : format.bits;
            channels = format == null ? 0 : format.channels;
            dsdRate = format == null ? 0 : format.dsdRate;
            this.validBits = validBits;
            this.dsdMultiple = dsdMultiple;
            this.track = track;
            this.physicalOutput = physicalOutput;
            this.detail = detail;
            this.wireRate = wireRate;
            this.wireBits = wireBits;
            this.wireChannels = wireChannels;
            this.wireDsdBitRate = wireDsdBitRate;
            this.sourceRate = sourceRate;
            this.sourceBits = sourceBits;
            this.sourceDsdRate = sourceDsdRate;
        }

        public boolean isActive() {
            return phase == Phase.STARTING || phase == Phase.STREAMING || phase == Phase.PAUSED || phase == Phase.DRAINING;
        }

        public long positionMs() { return rate == 0 ? startPositionMs : startPositionMs + renderedFrames * 1000 / rate; }
        public long durationMs() { return rate == 0 ? track == null ? 0 : track.durationMs : startPositionMs + totalFrames * 1000 / rate; }
    }

    private MobileRtaNet() { }

    static State starting(PhoneCastAudio.Request request) {
        return new State(Phase.STARTING, 0, 0, 0, request == null ? 0 : request.positionMs, null, 0, 0,
                request == null ? null : request.track, false, "");
    }

    static State unavailable(String detail) {
        return new State(Phase.FAILED, 0, 0, 0, 0, null, 0, 0, null, false, detail);
    }

    interface Source extends AutoCloseable {
        RlNetFrames format() throws IOException;
        long startPositionMs();
        long totalFrames();
        long available() throws IOException;
        boolean done() throws IOException;
        default boolean ready() throws IOException { return available() > 0; }
        void read(byte[] data, int offset, int frames) throws IOException;
        default int dsdMultiple() { return 0; }
        default int validBits() { return 0; }
        @Override void close() throws IOException;
    }

    interface Wire {
        JSONObject request(String operation, byte[] payload) throws Exception;
    }

    private interface OpenSource {
        Source open() throws IOException;
    }

    private static final class LegacyWav implements Source {
        private final InputStream input;
        private final RtaNetWav wav;
        private final RlNetFrames format;
        private final long start;

        LegacyWav(ContentResolver resolver, Uri uri, double seconds) throws IOException {
            InputStream opened = resolver.openInputStream(uri);
            if (opened == null) throw new IOException(UiStrings.t("无法打开手机音频文件"));
            input = new BufferedInputStream(opened);
            try {
                wav = RtaNetWav.read(input);
                start = wav.seek(seconds);
                format = new RlNetFrames(wav.rate, wav.bits, wav.channels, 0);
            } catch (IOException | RuntimeException error) {
                input.close();
                throw error;
            }
        }

        @Override public RlNetFrames format() { return format; }
        @Override public long startPositionMs() { return start * 1000 / format.rate; }
        @Override public long totalFrames() { return wav.totalFrames - start; }
        @Override public long available() { return wav.availableFrames(); }
        @Override public boolean done() { return true; }
        @Override public int validBits() { return format.bits; }
        @Override public void read(byte[] data, int offset, int frames) throws IOException { wav.readFrames(data, offset, frames); }
        @Override public void close() throws IOException { input.close(); }
    }

    static final class Session {
        private final boolean modern;
        private final Consumer<State> observer;
        private final Supplier<Wire> connection;
        private final AtomicBoolean stop = new AtomicBoolean();
        private final int id = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        private final AtomicReference<Boolean> requestedPause = new AtomicReference<>();
        private volatile boolean remotePaused;
        private volatile Boolean pauseAwaitingAck;
        private RlNetFrames format;
        private int wireRate, wireBits, wireChannels, wireDsdBitRate;
        private Wire wire;
        private long sent, rendered, lastProgressNs, lastStatusNs;
        private String output = "";
        private String lastStage = "";
        private Phase lastPhase;
        private boolean started, outputBegan, endSent, physicalOutput;
        private long drainDeadline, pauseDeadline;

        Session(String address, String token, Supplier<Network> network, boolean modern, Consumer<State> observer) {
            this(() -> {
                Network route = network.get();
                return (operation, bytes) -> modern
                        ? RemoteModeTransport.rlNet(route, address, operation, token, bytes)
                        : RemoteModeTransport.rtaNet(route, address, operation, token, bytes);
            }, modern, observer);
        }

        Session(Supplier<Wire> connection, boolean modern, Consumer<State> observer) {
            this.connection = connection;
            this.modern = modern;
            this.observer = observer;
        }

        void cancel() { stop.set(true); }

        void setPaused(boolean paused) { if (modern) requestedPause.set(paused); }
        boolean isPaused() {
            Boolean request = requestedPause.get();
            Boolean acknowledgement = pauseAwaitingAck;
            return request != null ? request : acknowledgement != null ? acknowledgement : remotePaused;
        }

        void run(ContentResolver resolver, Uri uri, double seconds) {
            run(() -> new LegacyWav(resolver, uri, seconds), null);
        }

        void run(PhoneCastAudio.Request request) {
            run(() -> new PhoneCastAudio(request), request);
        }

        private void run(OpenSource sourceFactory, PhoneCastAudio.Request request) {
            Phase result = Phase.FAILED;
            String detail = "";
            Source source = null;
            PowerManager.WakeLock cpu = null;
            try {
                checkCancelled();
                wire = connection.get();
                if (request != null) {
                    PowerManager power = request.context.getSystemService(PowerManager.class);
                    if (power != null) {
                        cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RLPlayer:phone-cast");
                        cpu.acquire();
                    }
                }
                source = sourceFactory.open();
                awaitFirstBlock(source, request);
                if (modern) requireOutputFormat();
                checkCancelled();
                started = true;
                JSONObject start = checked("start", format.marker(id, 1, 0, 0));
                captureWire(start);
                physicalOutput = start.optBoolean("physicalOutput", physicalOutput);
                int advertised = start.optInt("maxBatchBytes", RlNetFrames.BATCH);
                final ByteBuffer batch = ByteBuffer.allocate(format.batchCapacity(advertised)).order(ByteOrder.LITTLE_ENDIAN);
                int sequence = 0;
                while (true) {
                    checkCancelled();
                    if (awaitPlayback(source, request)) continue;
                    long available = source.available();
                    if (available == 0 && source.done()) break;
                    if (available < RlNetFrames.FRAMES_PER_PACKET && !source.done()) {
                        poll(source, request, 100);
                        Thread.sleep(15);
                        continue;
                    }
                    batch.clear();
                    long frames = 0;
                    boolean done = source.done();
                    while (available > 0) {
                        int count = (int) Math.min(RlNetFrames.FRAMES_PER_PACKET, available);
                        int bytes = count * format.frameBytes;
                        if (count < RlNetFrames.FRAMES_PER_PACKET && !done || batch.remaining() < RlNetFrames.HEADER + bytes) break;
                        format.putHeader(batch, id, 0, sequence, sent + frames, count);
                        source.read(batch.array(), batch.position(), count);
                        batch.position(batch.position() + bytes);
                        ++sequence;
                        frames += count;
                        available -= count;
                    }
                    if (frames == 0) throw new IOException(UiStrings.t("RLNet 无法打包手机音频帧"));
                    JSONObject last = send(Arrays.copyOf(batch.array(), batch.position()), source, request);
                    sent += frames;
                    update(last, source, request);
                }
                JSONObject end = send(format.marker(id, 2, sequence, sent), source, request);
                update(end, source, request);
                endSent = true;
                drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
                while (true) {
                    checkCancelled();
                    if (awaitPlayback(source, request)) continue;
                    if (System.nanoTime() >= drainDeadline) break;
                    JSONObject status = checked("status", null);
                    String stage = status.optString("state");
                    update(status, source, request);
                    if ("finished".equals(stage)) {
                        if (status.optLong("receivedFrames") != sent || status.optLong("renderedFrames") != sent)
                            throw new IOException(UiStrings.t("电脑未确认播放全部 RLNet 音频帧"));
                        result = Phase.FINISHED;
                        break;
                    }
                    Thread.sleep(75);
                }
                if (result != Phase.FINISHED) throw new IOException(UiStrings.t("等待电脑播放完成超时"));
            } catch (Exception failure) {
                if (stop.get()) result = Phase.STOPPED;
                else detail = failure.getMessage() == null ? UiStrings.t("手机音频连接已断开") : failure.getMessage();
            } finally {
                try {
                    if (started && result != Phase.FINISHED) stopReceiver();
                    if (source != null) {
                        try { source.close(); }
                        catch (IOException ignored) { }
                    }
                } finally {
                    if (cpu != null && cpu.isHeld()) cpu.release();
                    notifyState(result, source, request, detail);
                }
            }
        }

        private void awaitFirstBlock(Source source, PhoneCastAudio.Request request) throws Exception {
            while (true) {
                checkCancelled();
                format = source.format();
                boolean paused = isPaused();
                notifyState(paused ? Phase.PAUSED : Phase.STARTING, source, request, "");
                if (format != null && (source.ready() || source.done()) && !paused) {
                    if (source.available() > 0) return;
                    throw new IOException(UiStrings.t("手机音源没有可投放的音频帧"));
                }
                Thread.sleep(20);
            }
        }

        private void requireOutputFormat() throws Exception {
            String query = format.dsdRate == 0 ? "capabilities?rate=" + format.rate : "capabilities";
            JSONObject capabilities = wire.request(query, null);
            if (!capabilities.optBoolean("ok") || capabilities.optInt("protocol") < 2) throw problem(capabilities);
            physicalOutput = capabilities.optBoolean("physicalOutput", true);
            if (accepts(capabilities, format)) return;
            String requested = format.dsdRate > 0 ? "DSD " + format.dsdRate + " bit/s"
                    : "PCM " + format.rate + " Hz · " + format.bits + " bit";
            String reason = capabilities.optString(format.dsdRate > 0 ? "sdmReason" : "reason",
                    capabilities.optString("reason"));
            throw new IOException(UiStrings.f("电脑当前输出不支持手机的 %1$s · %2$s 声道", requested, format.channels)
                    + (reason.isEmpty() ? "" : " " + reason));
        }

        private static boolean accepts(JSONObject capabilities, RlNetFrames format) {
            boolean dsd = format.dsdRate != 0;
            JSONArray formats = capabilities.optJSONArray(dsd ? "sdm" : "pcm");
            for (int index = 0; formats != null && index < formats.length(); ++index) {
                JSONObject offered = formats.optJSONObject(index);
                if (offered == null || offered.optInt("channels") != format.channels) continue;
                if (dsd && offered.optInt("bitRate") == format.dsdRate) return true;
                if (!dsd && offered.optInt("rate") == format.rate && offered.optInt("bits") == format.bits) return true;
            }
            JSONArray range = capabilities.optJSONArray("pcmRateRange");
            return !dsd && range != null && range.length() == 2
                    && format.rate >= range.optInt(0) && format.rate <= range.optInt(1)
                    && "null".equalsIgnoreCase(capabilities.optString("backend"));
        }

        private JSONObject checked(String operation, byte[] bytes) throws Exception {
            JSONObject response = wire.request(operation, bytes);
            if (!response.optBoolean("ok") || response.optInt("stream") != id) throw problem(response);
            return response;
        }

        private byte[] controlMarker() {
            return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(id).array();
        }

        private JSONObject send(byte[] bytes, Source source, PhoneCastAudio.Request request) throws Exception {
            while (true) {
                checkCancelled();
                if (awaitPlayback(source, request)) continue;
                try { return checked("frames", bytes); }
                catch (RemoteModeTransport.Failure failure) {
                    if (failure.status != 429) throw failure;
                    poll(source, request, 100);
                    Thread.sleep(35);
                }
            }
        }

        private boolean awaitPlayback(Source source, PhoneCastAudio.Request request) throws Exception {
            Boolean desired = requestedPause.getAndSet(null);
            if (desired != null && (desired != remotePaused || pauseAwaitingAck != null)) {
                try {
                    pauseAwaitingAck = desired;
                    pauseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    update(checked(desired ? "pause" : "resume", controlMarker()), source, request);
                } catch (RemoteModeTransport.Failure failure) {
                    if (!endSent || failure.status != 409) throw failure;
                    update(checked("status", null), source, request);
                    if (!"finished".equals(lastStage)) throw failure;
                }
            }
            if ("finished".equals(lastStage) || !remotePaused && pauseAwaitingAck == null) return false;
            if (pauseAwaitingAck != null && System.nanoTime() > pauseDeadline)
                throw new IOException(UiStrings.t("电脑未确认 RLNet 暂停或续播"));
            poll(source, request, pauseAwaitingAck == null ? 700 : 60);
            Thread.sleep(30);
            return true;
        }

        private void stopReceiver() {
            try {
                JSONObject status = checked("stop", controlMarker());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!"stopped".equals(status.optString("state")) && !"finished".equals(status.optString("state"))
                        && !"failed".equals(status.optString("state")) && System.nanoTime() < deadline) {
                    Thread.sleep(60);
                    status = checked("status", null);
                }
                rendered = Math.max(rendered, status.optLong("renderedFrames"));
            } catch (Exception ignored) { }
        }

        private void poll(Source source, PhoneCastAudio.Request request, long intervalMs) throws Exception {
            long now = System.nanoTime();
            if (now - lastStatusNs < TimeUnit.MILLISECONDS.toNanos(intervalMs)) return;
            lastStatusNs = now;
            update(checked("status", null), source, request);
        }

        private void checkCancelled() throws IOException {
            if (stop.get()) throw new IOException(UiStrings.t("RLNet 手机投放已停止"));
        }

        private void captureWire(JSONObject status) {
            int rate = status.optInt("rate", 0);
            int bits = status.optInt("bits", 0);
            int channels = status.optInt("channels", 0);
            int dsd = status.optInt("dsdBitRate", 0);
            if (rate > 0) wireRate = rate;
            if (bits > 0) wireBits = bits;
            if (channels > 0) wireChannels = channels;
            if (dsd > 0) wireDsdBitRate = dsd;
        }

        private void update(JSONObject status, Source source, PhoneCastAudio.Request request) throws IOException {
            captureWire(status);
            String stage = status.optString("state");
            lastStage = stage;
            if ("failed".equals(stage) || "stopped".equals(stage)) throw problem(status);
            boolean wasPaused = remotePaused;
            remotePaused = status.optBoolean("paused", remotePaused);
            Boolean expected = pauseAwaitingAck;
            if (expected != null && (expected == remotePaused || "finished".equals(stage))) pauseAwaitingAck = null;
            if (endSent && wasPaused && !remotePaused) drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
            rendered = Math.max(rendered, status.optLong("renderedFrames"));
            output = status.optString("output", output);
            if (remotePaused) {
                notifyState(Phase.PAUSED, source, request, output);
                return;
            }
            if ("streaming".equals(stage)) {
                if (!outputBegan) {
                    outputBegan = true;
                    notifyState(Phase.STREAMING, source, request, output);
                } else notifyState(endSent ? Phase.DRAINING : Phase.STREAMING, source, request, output);
            } else if ("finished".equals(stage) && !outputBegan && rendered > 0) {
                outputBegan = true;
                notifyState(Phase.STREAMING, source, request, output);
            }
        }

        private static IOException problem(JSONObject status) {
            String detail = status.optString("detail", status.optString("reason", status.optString("error")));
            return new IOException(detail.isEmpty() ? UiStrings.t("电脑已停止接收手机音频") : detail);
        }

        private void notifyState(Phase phase, Source source, PhoneCastAudio.Request request, String detail) {
            long now = System.nanoTime();
            if (phase == lastPhase && now - lastProgressNs < TimeUnit.MILLISECONDS.toNanos(180)) return;
            lastPhase = phase;
            lastProgressNs = now;
            long start = format == null ? request == null ? 0 : request.positionMs : source.startPositionMs();
            observer.accept(new State(phase, sent, rendered, source == null ? 0 : source.totalFrames(), start, format,
                    source == null ? 0 : source.validBits(), source == null ? 0 : source.dsdMultiple(),
                    request == null ? null : request.track, physicalOutput, detail,
                    wireRate, wireBits, wireChannels, wireDsdBitRate,
                    request == null || request.track == null ? 0 : request.track.sampleRate,
                    request == null || request.track == null ? 0 : request.track.bitsPerSample,
                    request == null || request.track == null ? 0 : request.track.sourceDsdRate));
        }
    }
}
