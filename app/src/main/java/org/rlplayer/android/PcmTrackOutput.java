package org.rlplayer.android;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/** Reads whole, published PCM frames into bounded Android AudioTrack buffers. */
final class PcmTrackOutput implements AutoCloseable {
    interface Listener {
        void ready(long durationMs, String representation);
        void completed();
        void failed(String message);
        default void buffering(boolean waiting) {}
        default void streamingSeekMiss(long positionMs) {}
        default void cueBoundary() {}
    }

    private static final int BLOCK_FRAMES = 1024;
    private final UsbPlaybackTarget usb;
    private final UsbDsfSource nativeDsdSource;
    private volatile int usbDsdRate;
    private volatile UsbExclusive.Session usbSession;
    private volatile String usbStats = "";
    private long nextUsbStatsMs;
    private volatile VerifiedOutputFormats.Format completedSharedFormat;
    private volatile long fadeInFrames, fadeOutFrames;
    private volatile boolean fadeInWritten, fadeOutWritten;
    private volatile long usbCompleted, usbUnderruns, usbSessionStarts, usbModifiedPcmFrames, usbFirstWriteMs = -1;
    private volatile int usbRate, usbBits;
    private volatile float usbGain = 1;
    private long startedAt;
    private final File source;
    private final GrowingPcm growing;
    private boolean auditUsbPayload, sourcePcmUsbCompatibility, processedDsdStartup;
    private int processedDsdPrerollMs;
    private int auditUsbLeftHz, auditUsbRightHz;
    private volatile boolean widenedUsbPcm;
    private final AudioAttributes attributes;
    private final Listener listener;
    private final Thread worker;
    private final AtomicLong seek = new AtomicLong(-1);
    private final AtomicLong cueSeekFrame = new AtomicLong(-1);
    private final AtomicLong usbRevision = new AtomicLong();
    private final AtomicLong clockRevision = new AtomicLong();
    private volatile SharedClockReading clockReading;
    private volatile boolean closed;
    private volatile boolean playing;
    private volatile long positionMs;
    private volatile long monitorFrame;
    private CueTimeline cueTimeline;
    private OutputPolicy policy = new OutputPolicy(new org.json.JSONObject());
    private android.media.AudioDeviceInfo preferred;
    private int bufferFrames;
    void configure(org.json.JSONObject options, android.media.AudioDeviceInfo output){
        preferred=output;
        policy=new OutputPolicy(options);
    }
    int bufferFrames(){return bufferFrames;}
    boolean postProcessed(){return !rawDsdOutput()&&(policy.trim||policy.fade!=0);}
    private volatile RoutedAudioDevice route = RoutedAudioDevice.UNKNOWN;
    private volatile AudioTrack activeSink;
    private volatile long writtenFrames, presentedFrames;
    private volatile long firstPresentationMs = -1;
    private boolean waiting;

    private static final class SharedClockReading {
        final long revision;
        final SharedOutputClock.Snapshot snapshot;
        SharedClockReading(long revision, SharedOutputClock.Snapshot snapshot) {
            this.revision = revision;
            this.snapshot = snapshot;
        }
    }

    PcmTrackOutput(File source, AudioAttributes attributes, Listener listener) {
        this(source, null, attributes, listener, null);
    }

    PcmTrackOutput(GrowingPcm growing, AudioAttributes attributes, Listener listener) {
        this(growing, attributes, listener, null);
    }

    PcmTrackOutput(GrowingPcm growing, AudioAttributes attributes, Listener listener, UsbPlaybackTarget usb) {
        this(growing.file, growing, attributes, listener, usb);
    }

    private PcmTrackOutput(File source, GrowingPcm growing, AudioAttributes attributes, Listener listener, UsbPlaybackTarget usb) {
        this(source, growing, attributes, listener, usb, null);
    }

    static PcmTrackOutput nativeDsd(UsbDsfSource source, Listener listener, UsbPlaybackTarget usb) {
        return new PcmTrackOutput(null, null, null, listener, usb, source);
    }

    private PcmTrackOutput(File source, GrowingPcm growing, AudioAttributes attributes, Listener listener,
                           UsbPlaybackTarget usb, UsbDsfSource nativeDsdSource) {
        this.source = source;
        this.growing = growing;
        this.attributes = attributes;
        this.listener = listener;
        this.usb = usb;
        this.nativeDsdSource = nativeDsdSource;
        worker = new Thread(this::run, "rlplayer-pcm-output");
    }

    void start() {
        startedAt = android.os.SystemClock.elapsedRealtime();
        worker.start();
    }

    void setPlaying(boolean playing) {
        if (this.playing != playing) clockRevision.incrementAndGet();
        this.playing = playing;
        if (growing != null) growing.setHintPlaying(playing);
        if (!playing) invalidateUsb();
        wake();
    }

    void seekTo(long position) {
        positionMs = position;
        seek.set(position);
        clockRevision.incrementAndGet();
        if (growing != null) growing.resetHintPosition();
        invalidateUsb();
        wake();
    }

    void seekCueFrame(long frame) {
        monitorFrame = frame;
        cueSeekFrame.set(frame);
        clockRevision.incrementAndGet();
        if (growing != null) growing.resetHintPosition();
        if (usb != null) invalidateUsb();
        wake();
    }

    long positionMs() { return positionMs; }
    long monitorFrame() { return monitorFrame; }
    void enableUsbPayloadAudit() { auditUsbPayload = true; }
    void enableProcessedDsdStartup(int prerollMs) {
        processedDsdStartup = true;
        processedDsdPrerollMs = prerollMs;
    }
    void enableSparseUsbPayloadAudit(int leftHz, int rightHz) {
        auditUsbLeftHz = leftHz;
        auditUsbRightHz = rightHz;
    }
    void enableSourcePcmUsbCompatibility() { sourcePcmUsbCompatibility = true; }
    boolean widenedUsbPcm() { return widenedUsbPcm; }
    void setCueTimeline(CueTimeline timeline) { cueTimeline = timeline; }
    RoutedAudioDevice route() { return route; }
    long writtenFrames() { return writtenFrames; }
    long presentedFrames() { return presentedFrames; }
    SharedOutputClock.Snapshot sharedOutputClock(int rate) {
        if (usb != null || closed || !playing || rate <= 0) return null;
        SharedClockReading result = clockReading;
        long now = android.os.SystemClock.elapsedRealtime();
        return result != null && result.revision == clockRevision.get()
                && result.snapshot.routeId == route.id
                && now - result.snapshot.sampledAtMs <= SharedOutputClock.MAX_SAMPLE_GAP_MS
                ? result.snapshot : SharedOutputClock.Snapshot.checking(rate, now);
    }
    long startedAt() { return startedAt; }
    long firstPresentationMs() { return firstPresentationMs; }
    long usbCompletedFrames() { return usbCompleted; }
    long usbUnderruns() { return usbUnderruns; }
    long usbSessionStarts() { return usbSessionStarts; }
    long usbFirstWriteMs() { return usbFirstWriteMs; }
    int usbRate() { return usbRate; }
    int usbBits() { return usbBits; }
    int usbDsdRate() { return usbDsdRate; }
    boolean isDopOutput() { return usb != null && usb.dop && usbDsdRate > 0; }
    boolean usbOpen() { return usbSession != null && usbRate > 0; }
    String usbStats() { return usbStats; }
    VerifiedOutputFormats.Format completedSharedFormat() { return completedSharedFormat; }
    void adaptiveFades(int rate, int inMs, int outMs) {
        fadeInFrames = (long) rate * inMs / 1000;
        adaptiveFadeOut(rate, outMs);
    }
    void adaptiveFadeOut(int rate, int outMs) { fadeOutFrames = (long) rate * outMs / 1000; }
    void clearAdaptiveFades() { fadeInFrames = fadeOutFrames = 0; fadeInWritten = fadeOutWritten = false; }
    boolean fadeInWritten() { return fadeInWritten; }
    boolean fadeOutWritten() { return fadeOutWritten; }
    String usbRoute() {
        if (usb == null || usbRate == 0 || (nativeDsdSourceRate() > 0 && usbDsdRate == 0)) return "";
        return usb.label() + (usbDsdRate == 0 ? "" : " · " + usbDsdFormat());
    }

    private String usbDsdFormat() { return usb.dop ? "DoP" : UiStrings.t("原生 DSD"); }

    boolean rawDsdOutput() { return nativeDsdSource != null || growing != null && growing.rawDsdWire; }

    int nativeDsdSourceRate() {
        return nativeDsdSource != null ? nativeDsdSource.dsdRate
                : growing != null && growing.rawDsdWire && growing.inputBits == 1 ? growing.inputRate : 0;
    }
    void usbGain(float value) { usbGain = value; }
    long usbModifiedPcmFrames() { return usbModifiedPcmFrames; }

    private void invalidateUsb() {
        if (usb == null) return;
        usbRevision.incrementAndGet();
        UsbExclusive.Session current = usbSession;
        if (current != null) current.cancel();
    }

    int configuredTrackRate() {
        AudioTrack track = activeSink;
        return track == null ? 0 : track.getSampleRate();
    }

    int configuredTrackEncoding() {
        AudioTrack track = activeSink;
        return track == null ? 0 : track.getAudioFormat();
    }

    @Override public void close() {
        closed = true;
        if (growing != null) growing.setHintPlaying(false);
        invalidateUsb();
        final AudioTrack sink = activeSink;
        if (sink != null) {
            try {
                sink.setVolume(0);
                sink.pause();
            } catch (IllegalStateException ignored) {
                // The output worker is already releasing the sink.
            }
        }
        wake();
    }

    private void wake() {
        synchronized (this) { notifyAll(); }
    }

    private void waitForControl(long millis) throws InterruptedException {
        synchronized (this) {
            if (!closed && seek.get() < 0 && cueSeekFrame.get() < 0) wait(millis);
        }
    }

    private void run() {
        if (nativeDsdSource != null) {
            try (UsbDsfSource dsd = nativeDsdSource) {
                if (closed) return;
                listener.ready(1000 * dsd.samples / dsd.dsdRate, usb.label() + " · " + usbDsdFormat());
                pumpUsb(null, new Wave(2, dsd.dsdRate / 32, 32, 8, 0, dsd.frames), dsd);
            } catch (Exception failure) {
                if (!closed) {
                    String reason = UiStrings.nativeError(failure.getMessage());
                    listener.failed(usb.dop ? UiStrings.f("USB 独占已停止 · %1$s", "DoP · " + reason)
                            : UiStrings.f("USB 原生 DSD 已停止 · %1$s", reason));
                }
            }
            return;
        }
        AudioTrack sink = null;
        try (RandomAccessFile stream = new RandomAccessFile(source, "r")) {
            Wave wave = growing == null ? Wave.read(stream) : growing.wave;
            while (!closed && growing != null && !growing.readyAt(0)) {
                checkProducer();
                waitForControl(25);
            }
            if (closed) return;
            checkProducer();
            if (usb != null) {
                String format = growing.rawDsdWire
                        ? UiStrings.f("USB 独占 · %1$s", usbDsdFormat()) : "USB 独占 PCM";
                listener.ready(growing.fullDurationMs(), format);
                boolean prioritize = growing.rawDsdWire && growing.inputBits == 1 && growing.dsdMultiple == 1024;
                try (AudioWorkerPriority priority = new AudioWorkerPriority(prioritize)) {
                    pumpUsb(stream, wave, null);
                }
                return;
            }
            Sink configured = open(wave, attributes, policy.buffer);
            sink = configured.track;
            activeSink = sink;
            if(preferred!=null && !sink.setPreferredDevice(preferred))throw new IOException("系统拒绝所绑定的输出");
            bufferFrames=sink.getBufferSizeInFrames();
            if (closed) return;
            long duration = growing == null ? wave.durationMs() : growing.fullDurationMs();
            listener.ready(duration, configured.label+(policy.buffer==0?"":" · 缓冲 "+(1000L*bufferFrames/wave.rate)+" ms")
                    +(policy.trim?" · 已微调声道":""));
            pump(stream, wave, configured);
        } catch (Exception failure) {
            if (!closed) {
                String reason = failure.getMessage() == null ? "PCM 输出无法启动" : failure.getMessage();
                listener.failed(usb == null ? reason : UiStrings.f("USB 独占已停止 · %1$s",
                        UiStrings.nativeError(reason)));
            }
        } finally {
            activeSink = null;
            if (sink != null) sink.release();
            source.delete();
        }
    }

    private void checkProducer() throws IOException {
        if (growing != null && growing.failure != null) throw new IOException(growing.failure);
    }

    private void buffering(boolean value) {
        if (waiting == value) return;
        waiting = value;
        listener.buffering(value);
    }

    static void requireSystemFormat(int rate, int channels, int bits) throws IOException {
        AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        try {
            Wave probe = new Wave(channels, rate, bits, channels * bits / 8, 0, 1);
            Sink sink = open(probe, attributes);
            sink.track.release();
        } catch (RuntimeException | IOException error) {
            throw new IOException(UiStrings.f("Android 系统音频不接受 %1$s Hz、%2$s 位、%3$s 声道的配置。请在音乐台选择系统支持的输出规格，或连接支持此规格的 USB DAC 并选择独占输出。", rate, bits, channels), error);
        }
    }

    static boolean acceptsFloat(int rate, int speakers) {
        AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        try {
            Wave probe = new Wave(speakers, rate, 32, speakers * 4, 0, 1, true);
            AudioTrack track = build(probe, channelMask(speakers), AudioFormat.ENCODING_PCM_FLOAT, 4, attributes);
            track.release();
            return true;
        } catch (RuntimeException | IOException unavailable) { return false; }
    }

    private static Sink open(Wave wave, AudioAttributes attributes) throws IOException {
        return open(wave,attributes,0);
    }
    private static Sink open(Wave wave, AudioAttributes attributes, int ms) throws IOException {
        int channels = channelMask(wave.channels);
        if (wave.floating) {
            try {
                return new Sink(build(wave, channels, AudioFormat.ENCODING_PCM_FLOAT, 4, attributes, ms),
                        4, false, "32-bit 浮点 PCM");
            } catch (IllegalArgumentException | IllegalStateException unsupported) {
                for (int bits : new int[]{32, 24, 16}) {
                    try {
                        Wave fallback = new Wave(wave.channels, wave.rate, bits, wave.channels * (bits / 8), 0, wave.frames);
                        Sink integer = open(fallback, attributes, ms);
                        if (!integer.float24)
                            return new Sink(integer.track, integer.sampleBytes, false, bits + "-bit 整数 PCM（浮点输出回退）");
                        integer.track.release();
                    } catch (IllegalArgumentException | IllegalStateException | IOException unavailable) {
                        // Try the next compatible integer container at the same rate.
                    }
                }
                throw new IOException(UiStrings.t("Android 无法打开原采样率的浮点或整数输出"), unsupported);
            }
        }
        RuntimeException error = null;
        if (wave.bits == 16) {
            return new Sink(build(wave, channels, AudioFormat.ENCODING_PCM_16BIT, 2, attributes, ms), 2, false, "16-bit 整数 PCM");
        }
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                if (wave.bits == 24) {
                    return new Sink(build(wave, channels, AudioFormat.ENCODING_PCM_24BIT_PACKED, 3, attributes, ms), 3, false, "24-bit 整数 PCM");
                }
                if (wave.bits == 32) {
                    return new Sink(build(wave, channels, AudioFormat.ENCODING_PCM_32BIT, 4, attributes, ms), 4, false, "32-bit 整数 PCM");
                }
            } catch (IllegalArgumentException | IllegalStateException unsupported) {
                error = unsupported;
            }
        }
        if (wave.bits == 24) {
            return new Sink(build(wave, channels, AudioFormat.ENCODING_PCM_FLOAT, 4, attributes, ms), 4, true, "24-bit 样本精确装入 32-bit 浮点 PCM");
        }
        throw new IOException(UiStrings.f("当前 Android 音频输出无法接收 %1$s-bit 整数 PCM", wave.bits), error);
    }

    private static AudioTrack build(Wave wave, int channels, int encoding, int sampleBytes, AudioAttributes attributes) {
        return build(wave,channels,encoding,sampleBytes,attributes,0);
    }
    private static AudioTrack build(Wave wave,int channels,int encoding,int sampleBytes,AudioAttributes attributes,int ms){
        int minimum = AudioTrack.getMinBufferSize(wave.rate, channels, encoding);
        if (minimum <= 0) throw new IllegalArgumentException(UiStrings.f("当前系统音频输出不接受 %1$s Hz / %2$s 声道", wave.rate, wave.channels));
        int block = sampleBytes * wave.channels * BLOCK_FRAMES;
        AudioFormat format = new AudioFormat.Builder().setEncoding(encoding).setSampleRate(wave.rate)
                .setChannelMask(channels).build();
        AudioTrack track = new AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(Math.max(minimum,ms==0?block*2:(int)((long)wave.rate*ms/1000*sampleBytes*wave.channels))).build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED || track.getSampleRate() != wave.rate
                || (wave.floating && track.getAudioFormat() != encoding)) {
            track.release();
            throw new IllegalStateException(UiStrings.t("Android 无法初始化所选采样率和位深"));
        }
        if (PlaybackService.silentTest()) track.setVolume(0);
        return track;
    }

    private void pumpUsb(RandomAccessFile file, Wave wave, UsbDsfSource raw) throws Exception {
        if (PlaybackService.silentTest()) throw new IOException("USB output disabled for silent tests");
        int block = Math.max(BLOCK_FRAMES, Math.min(16384, wave.rate / 50));
        byte[] data = new byte[block * wave.frameBytes];
        byte[] expanded = null;
        long[] usbProgress = new long[2];
        long read = 0;
        final int rawRate = raw != null ? raw.dsdRate : growing.rawDsdWire ? growing.engineRate : 0;
        // Read enough real PCM for the first queue before enabling the output
        // alternate. Only the verified 019b session uses this longer write.
        byte[] dopPacket = usb.dop && rawRate > 0 ? new byte[Math.multiplyExact(2, data.length)] : null;
        boolean possibleTopRatePcm = rawRate == 0 && wave.channels == 2 && wave.bits == 32
                && UsbExclusive.possibleZiSanHighRatePcm(usb.device, wave.rate);
        boolean possibleProcessedDsd = !usb.dop && processedDsdStartup && raw == null && rawRate > 0
                && UsbExclusive.possibleZiSanHighRatePcm(usb.device, rawRate / 32);
        // Both diagnostic choices and the default collect a real published head
        // before alt selection, with room to fill the 104 ms transport queue.
        int initialFrameLimit = possibleProcessedDsd ? wave.rate * 120 / 1000
                : possibleTopRatePcm ? wave.rate / 25 : 0;
        byte[] initialWire = initialFrameLimit > 0 ? new byte[initialFrameLimit * wave.frameBytes] : null;
        long segment = raw == null ? growing.startFrame() : 0;
        positionMs = raw == null ? growing.startPositionMs() : 0;
        monitorFrame = segment;
        while (!closed) {
            checkProducer();
            long requested = seek.getAndSet(-1);
            long cueFrame = cueSeekFrame.getAndSet(-1);
            if (requested >= 0 || cueFrame >= 0) {
                long absolute = cueFrame >= 0 ? cueFrame : frameAt(requested, wave.rate);
                read = Math.max(0, absolute - segment);
                if (growing != null && growing.alreadyReclaimed(segment + read)) {
                    listener.streamingSeekMiss(cueFrame >= 0 && cueTimeline != null
                            ? cueTimeline.relativeMs(cueTimeline.entryAt(absolute), absolute) : requested);
                    return;
                }
                if (growing != null) growing.consumeAt(segment + read);
            }
            if (!playing) {
                buffering(false);
                waitForControl(120);
                continue;
            }
            if (raw == null && !growing.readyAt(read)) {
                buffering(true);
                waitForControl(20);
                continue;
            }
            buffering(false);
            if ((raw != null || growing.done) && read >= (raw == null ? growing.frames : raw.frames)) {
                if (seek.get() < 0 && !closed) listener.completed();
                return;
            }

            long revision = usbRevision.get();
            UsbPlaybackTarget.LANE.lockInterruptibly();
            long origin = read;
            long sentBefore = writtenFrames;
            long completedBefore = usbCompleted;
            boolean starving = false;
            UsbExclusive.Session session = null;
            try {
                if (!sameUsbRun(revision)) continue;
                int initialFrames = 0;
                if (initialWire != null) {
                    initialFrames = (int) Math.min(growing.frames - read, initialFrameLimit);
                    for (int copied = 0; copied < initialFrames;) {
                        int count = growing.contiguousDsdFrames(read + copied, initialFrames - copied);
                        file.seek(growing.dsdFileOffset(read + copied));
                        file.readFully(initialWire, copied * wave.frameBytes, count * wave.frameBytes);
                        copied += count;
                    }
                    if (!sameUsbRun(revision)) continue;
                }
                session = rawRate == 0 ? usb.open(wave, sourcePcmUsbCompatibility) : usb.openNativeDsd(rawRate);
                widenedUsbPcm = rawRate == 0 && wave.bits == 16 && session.bits == 32;
                if (widenedUsbPcm && expanded == null) expanded = new byte[data.length * 2];
                if (processedDsdPrerollMs > 0 && session.ziSanProcessedDsd1024)
                    session.prepareProcessedDsdPreroll(processedDsdPrerollMs);
                if (auditUsbPayload) session.enablePayloadAudit();
                else if (auditUsbLeftHz > 0) session.enableSparsePayloadAudit(auditUsbLeftHz, auditUsbRightHz);
                usbSession = session;
                usbRate = session.rate;
                usbBits = session.bits;
                usbDsdRate = rawRate;
                usbSessionStarts++;
                nextUsbStatsMs = 0;
                if (!sameUsbRun(revision)) {
                    session.cancel();
                    continue;
                }
                try (AudioWorkerPriority priority = new AudioWorkerPriority(session.highRateZiSanPcm || session.highRateZiSanDop
                        || processedDsdStartup && session.ziSanProcessedDsd1024)) {
                    while (sameUsbRun(revision)) {
                        checkProducer();
                        long available = raw == null ? growing.frames : raw.frames;
                        if (read >= available) {
                            if (raw != null || growing.done) {
                                session.finish();
                                updateUsbStats(session, sentBefore, completedBefore, origin + segment, wave.rate, usbProgress, true);
                                if (sameUsbRun(revision)) {
                                    listener.completed();
                                    return;
                                }
                                break;
                            }
                            starving = true;
                            break;
                        }
                        boolean usePrefill = session.highRateZiSanPcm
                                || processedDsdStartup && session.ziSanProcessedDsd1024;
                        boolean firstBufferedWrite = usePrefill && initialFrames > 0 && read == origin;
                        int frames = firstBufferedWrite ? initialFrames : (int) Math.min(available - read, block);
                        if (raw == null && !firstBufferedWrite) frames = growing.contiguousDsdFrames(read, frames);
                        int bytes = frames * wave.frameBytes;
                        byte[] input = firstBufferedWrite ? initialWire : data;
                        float blockGain = usbGain;
                        if (raw == null) {
                            if (!firstBufferedWrite) {
                                file.seek(growing.dsdFileOffset(read));
                                file.readFully(input, 0, bytes);
                            }
                            if (rawRate == 0) {
                                policy.apply(input,frames,wave,read);
                                prepareUsbPayload(input,bytes,wave.channels,wave.bits,blockGain);
                            }
                        } else {
                            raw.seek(read);
                            if (raw.read(data, 0, bytes) != bytes) throw new IOException(UiStrings.t("DSF 音频提前结束"));
                        }
                        if (!sameUsbRun(revision)) break;
                        if(dopPacket!=null){
                            int length=DopWire.pack(input,bytes,dopPacket,session.bits);
                            session.write(dopPacket,0,length);
                        }else if (widenedUsbPcm) {
                            expandPcm16To32(input, bytes, expanded);
                            session.write(expanded, 0, bytes * 2);
                        } else {
                            session.write(input, 0, bytes);
                        }
                        if (rawRate == 0 && (blockGain != 1f || policy.trim || policy.fade!=0)) usbModifiedPcmFrames += frames;
                        read += frames;
                        updateUsbStats(session, sentBefore, completedBefore, origin + segment, wave.rate, usbProgress, false);
                    }
                }
            } catch (Exception interrupted) {
                if (sameUsbRun(revision)) throw interrupted;
            } finally {
                try {
                    if (session != null) {
                        updateUsbStats(session, sentBefore, completedBefore, origin + segment, wave.rate, usbProgress, true);
                        read = origin + (usbCompleted - completedBefore);
                        usbSession = null;
                        usbDsdRate = 0;
                        session.close();
                    }
                } finally {
                    UsbPlaybackTarget.LANE.unlock();
                }
            }
            if (starving && sameUsbRun(revision)) {
                usbUnderruns++;
                growing.underrun();
                if (growing.requiresSustainedRawDsd())
                    throw new IOException(UiStrings.t("当前滤波和 DSD 倍率无法连续供给 USB DAC。请选择较低倍率或更轻的滤波。"));
                buffering(true);
            }
        }
    }

    private boolean sameUsbRun(long revision) {
        return !closed && playing && seek.get() < 0 && cueSeekFrame.get() < 0 && usbRevision.get() == revision;
    }

    private void updateUsbStats(UsbExclusive.Session session, long sentBefore, long completedBefore,
                                long origin, int rate, long[] progress, boolean forceSnapshot) {
        try {
            if (session.highRateZiSanPcm || session.highRateZiSanDop) {
                session.progress(progress);
                long now = android.os.SystemClock.elapsedRealtime();
                if (forceSnapshot || now >= nextUsbStatsMs) {
                    usbStats = session.stats();
                    nextUsbStatsMs = now + 100;
                }
            } else {
                String snapshot = session.stats();
                JSONObject report = new JSONObject(snapshot);
                usbStats = snapshot;
                progress[0] = report.optLong("submittedFrames");
                progress[1] = report.optLong("completedFrames");
            }
            if(usb.dop&&usbDsdRate!=0){progress[0]/=2;progress[1]/=2;}
            long sent = Math.max(0, progress[0]);
            long completed = Math.min(sent, Math.max(0, progress[1]));
            writtenFrames = Math.max(writtenFrames, sentBefore + sent);
            usbCompleted = Math.max(usbCompleted, completedBefore + completed);
            if (completed > 0 && usbFirstWriteMs < 0) usbFirstWriteMs = android.os.SystemClock.elapsedRealtime() - startedAt;
            if (seek.get() < 0 && cueSeekFrame.get() < 0) {
                long absolute = origin + completed;
                CueTimeline timeline = cueTimeline;
                if (timeline != null && timeline.entryAt(absolute) != timeline.entryAt(monitorFrame))
                    listener.cueBoundary();
                monitorFrame = absolute;
                positionMs = absolute * 1000 / rate;
                if (growing != null) growing.consumeAt(origin + completed);
            }
        } catch (Exception unavailable) {
            // Native write/finish owns error reporting; never invent frame counts.
        }
    }

    static void expandPcm16To32(byte[] source, int length, byte[] destination) {
        for (int input = 0, output = 0; input < length; input += 2, output += 4) {
            destination[output] = 0;
            destination[output + 1] = 0;
            destination[output + 2] = source[input];
            destination[output + 3] = source[input + 1];
        }
    }

    static void prepareUsbPayload(byte[] bytes, int length, int channels, int bits, float gain) {
        if ((bits != 16 && bits != 24 && bits != 32) || channels < 1 || channels > 8 || length < 0
                || length > bytes.length || length % (channels * (bits / 8)) != 0
                || !Float.isFinite(gain) || gain < 0 || gain > 1) {
            throw new IllegalArgumentException(UiStrings.t("USB PCM 样本或帧边界无效"));
        }
        // USB uses signed little-endian packed containers, already aligned by the native writer.
        // At 0 dB, leave every bit untouched, including low bits of negative 32-bit values.
        if (gain == 1) return;
        int width = bits / 8;
        int shift = 32 - bits;
        for (int offset = 0; offset < length; offset += width) {
            int value = 0;
            for (int b = 0; b < width; b++) value |= (bytes[offset + b] & 255) << (8 * b);
            value = value << shift >> shift;
            int scaled = (int) Math.round(value * (double) gain);
            for (int b = 0; b < width; b++) bytes[offset + b] = (byte) (scaled >> (8 * b));
        }
    }

    private static long frameAt(long positionMs, int rate) {
        return positionMs * rate / 1000;
    }

    private void pump(RandomAccessFile stream, Wave wave, Sink output) throws IOException, InterruptedException {
        AudioTrack track = output.track;
        byte[] chunk = new byte[BLOCK_FRAMES * wave.frameBytes];
        ByteBuffer floatSource = wave.floating ? ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN) : null;
        boolean convertFloat = wave.floating && track.getAudioFormat() != AudioFormat.ENCODING_PCM_FLOAT;
        ByteBuffer buffer = ByteBuffer.allocateDirect(BLOCK_FRAMES * wave.channels * output.sampleBytes);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        buffer.limit(0);
        long segment = growing == null ? 0 : growing.startFrame();
        monitorFrame = segment;
        int cueIndex = cueTimeline == null ? -1 : cueTimeline.firstIndex();
        long origin = 0;
        long read = 0;
        long submittedBytes = 0;
        int sinkFrameBytes = output.sampleBytes * wave.channels;
        long head = 0;
        long wraps = 0;
        boolean started = false;
        SharedOutputClock clock = new SharedOutputClock(wave.rate);
        android.media.AudioTimestamp audioTimestamp = new android.media.AudioTimestamp();
        long observedRevision = -1, nextClockAt = 0;
        int observedRoute = -1;
        boolean interruptedClock = false;
        boolean fadeInInBuffer = false, fadeOutInBuffer = false;
        stream.seek(wave.offset);
        while (!closed) {
            checkProducer();
            boolean complete = growing == null || growing.done;
            long available = growing == null ? wave.frames : growing.frames;
            long requested = seek.getAndSet(-1);
            long cueFrame = cueSeekFrame.getAndSet(-1);
            if (requested >= 0 || cueFrame >= 0) {
                if (started) track.pause();
                track.flush();
                long local = Math.max(0, (cueFrame >= 0 ? cueFrame : frameAt(requested, wave.rate)) - segment);
                origin = Math.min(complete ? available : Math.max(wave.frames - segment, available), local);
                read = origin;
                if (growing != null && growing.alreadyReclaimed(segment + origin)) {
                    listener.streamingSeekMiss(requested);
                    return;
                }
                if (growing != null) growing.consumeAt(segment + origin);
                submittedBytes = 0;
                stream.seek(wave.offset + origin * wave.frameBytes);
                buffer.clear();
                buffer.limit(0);
                fadeInInBuffer = fadeOutInBuffer = false;
                started = false;
                head = 0;
                wraps = 0;
            }
            if (!playing) {
                route = RoutedAudioDevice.UNKNOWN;
                if (started) {
                    track.pause();
                    started = false;
                }
                buffering(false);
                waitForControl(120);
                continue;
            }
            if (!started) {
                if (!complete && !growing.readyAt(read) && !buffer.hasRemaining()) {
                    buffering(true);
                    waitForControl(25);
                    continue;
                }
                buffering(false);
                if (closed) return;
                if(preferred!=null)track.setVolume(0);
                track.play();
                if(preferred!=null){
                    long until=android.os.SystemClock.elapsedRealtime()+1000;
                    while(!closed && android.os.SystemClock.elapsedRealtime()<until){
                        var current=track.getRoutedDevice();
                        if(current!=null&&current.getId()==preferred.getId())break;
                        waitForControl(10);
                    }
                    if(closed)return;
                    checkRoute(track);
                    if(!PlaybackService.silentTest())track.setVolume(1);
                }
                started = true;
            }
            RoutedAudioDevice updatedRoute = RoutedAudioDevice.update(route, track.getRoutedDevice());
            if (updatedRoute != route) route = updatedRoute;
            long nextHead = Integer.toUnsignedLong(track.getPlaybackHeadPosition());
            if (nextHead < head && head - nextHead > (1L << 31)) wraps += 1L << 32;
            head = nextHead;
            long position = Math.min(origin + submittedBytes / sinkFrameBytes, origin + wraps + head);
            positionMs = 1000 * (segment + position) / wave.rate;
            if (cueSeekFrame.get() < 0) monitorFrame = segment + position;
            if (cueTimeline != null && cueSeekFrame.get() < 0) {
                int currentCue = cueTimeline.entryAt(segment + position);
                if (currentCue != cueIndex) {
                    cueIndex = currentCue;
                    listener.cueBoundary();
                }
            }
            presentedFrames = Math.min(submittedBytes / sinkFrameBytes, wraps + head);
            if (presentedFrames > 0 && firstPresentationMs < 0)
                firstPresentationMs = android.os.SystemClock.elapsedRealtime() - startedAt;
            if (growing != null && seek.get() < 0) growing.consumeAt(segment + position);
            long revision = clockRevision.get();
            long now = android.os.SystemClock.elapsedRealtime();
            if (revision != observedRevision || route.id != observedRoute) {
                if (observedRoute >= 0 && route.id != observedRoute) clearAdaptiveFades();
                clock.reset();
                clockReading = new SharedClockReading(revision, SharedOutputClock.Snapshot.checking(wave.rate, now));
                observedRevision = revision;
                observedRoute = route.id;
            }
            if (now >= nextClockAt && seek.get() < 0) {
                try {
                    boolean hasTimestamp = track.getTimestamp(audioTimestamp);
                    boolean endOfInput = complete && read >= available && !buffer.hasRemaining();
                    SharedOutputClock.Snapshot snapshot = clock.sample(now, presentedFrames,
                            submittedBytes / sinkFrameBytes - presentedFrames, observedRoute, track.getUnderrunCount(),
                            hasTimestamp ? audioTimestamp.framePosition : -1,
                            hasTimestamp ? audioTimestamp.nanoTime : -1, endOfInput);
                    clockReading = new SharedClockReading(revision, snapshot);
                    interruptedClock |= snapshot.status == SharedOutputClock.Status.INTERRUPTED;
                } catch (IllegalStateException unavailable) {
                    clock.reset();
                    clockReading = new SharedClockReading(revision, SharedOutputClock.Snapshot.checking(wave.rate, now));
                }
                nextClockAt = now + 1000;
            }
            if (!buffer.hasRemaining() && read < available) {
                int frames = (int) Math.min(available - read, BLOCK_FRAMES);
                if (growing != null && growing.streamingDsd) {
                    frames = growing.contiguousDsdFrames(read, frames);
                    stream.seek(growing.dsdFileOffset(read));
                }
                int count = frames * wave.frameBytes;
                stream.readFully(chunk, 0, count);
                policy.apply(chunk,frames,wave,segment+read);
                long fadeOut = policy.fade>0?0:fadeOutFrames, fadeIn = policy.fade>0?0:fadeInFrames;
                boolean faded = (fadeOut > 0 || fadeIn > 0) && AdaptiveBoundary.apply(chunk, frames, wave.channels,
                        wave.bits / 8, segment + read, wave.frames, fadeIn, fadeOut);
                fadeInInBuffer = faded && fadeIn > 0 && segment + read < fadeIn;
                fadeOutInBuffer = faded && fadeOut > 0 && segment + read + frames > wave.frames - fadeOut;
                buffer.clear();
                if (convertFloat) {
                    floatSource.clear().limit(count);
                    FloatPlayback.quantize(floatSource, buffer, output.sampleBytes * 8);
                } else if (output.float24) {
                    for (int i = 0; i < count; i += 3) {
                        int sample = (chunk[i] & 255) | ((chunk[i + 1] & 255) << 8) | (chunk[i + 2] << 16);
                        buffer.putFloat(sample * 0x1.0p-23f);
                    }
                } else buffer.put(chunk, 0, count);
                buffer.flip();
                read += count / wave.frameBytes;
            }
            if (!buffer.hasRemaining() && complete && read >= available && position >= available) {
                if (!closed && seek.get() < 0 && cueSeekFrame.get() < 0) {
                    String category = FloatDecodePolicy.category(route.type);
                    if (!interruptedClock && (FloatDecodePolicy.USB.equals(category) || FloatDecodePolicy.BLUETOOTH.equals(category))) {
                        VerifiedOutputFormats.Route type = FloatDecodePolicy.USB.equals(category)
                                ? VerifiedOutputFormats.Route.USB_SHARED : VerifiedOutputFormats.Route.BLUETOOTH;
                        completedSharedFormat = VerifiedOutputFormats.shared(type, sharedOutputClock(wave.rate), track.getSampleRate(),
                                route.id, track.getAudioFormat(), track.getChannelCount(), presentedFrames);
                    }
                    listener.completed();
                }
                else if (!closed && cueSeekFrame.get() >= 0) continue;
                return;
            }
            if (!buffer.hasRemaining() && !complete && read >= available
                    && position >= origin + submittedBytes / sinkFrameBytes) {
                interruptedClock = true;
                growing.underrun();
                route = RoutedAudioDevice.UNKNOWN;
                clockReading = new SharedClockReading(revision, clock.sourceStarved(now, route.id, presentedFrames));
                track.pause();
                started = false;
                buffering(true);
                waitForControl(25);
                continue;
            }
            if (closed) return;
            checkRoute(track);
            int bytes = buffer.hasRemaining() ? track.write(buffer, buffer.remaining(), AudioTrack.WRITE_NON_BLOCKING) : 0;
            if (bytes < 0) throw new IOException(UiStrings.f("Android 音频写入失败（%1$s）", bytes));
            if (bytes > 0) {
                if (fadeInInBuffer && fadeInFrames > 0) fadeInWritten = true;
                if (fadeOutInBuffer && fadeOutFrames > 0) fadeOutWritten = true;
            }
            writtenFrames += (submittedBytes + bytes) / sinkFrameBytes - submittedBytes / sinkFrameBytes;
            submittedBytes += bytes;
            if (bytes == 0) waitForControl(8);
        }
    }

    private void checkRoute(AudioTrack track)throws IOException{
        if(preferred==null)return;
        var active=track.getRoutedDevice();
        if(active==null||active.getId()!=preferred.getId()){
            track.setVolume(0);
            track.pause();
            track.flush();
            throw new IOException("所绑定的输出设备已离开，播放已停止");
        }
    }

    private static int channelMask(int channels) throws IOException {
        switch (channels) {
            case 1: return AudioFormat.CHANNEL_OUT_MONO;
            case 2: return AudioFormat.CHANNEL_OUT_STEREO;
            case 4: return AudioFormat.CHANNEL_OUT_QUAD;
            case 6: return AudioFormat.CHANNEL_OUT_5POINT1;
            case 8: return AudioFormat.CHANNEL_OUT_7POINT1_SURROUND;
            default: throw new IOException(UiStrings.f("当前播放路径不支持 %1$s 声道布局", channels));
        }
    }

    private static final class Sink {
        final AudioTrack track;
        final int sampleBytes;
        final boolean float24;
        final String label;

        Sink(AudioTrack track, int sampleBytes, boolean float24, String label) {
            this.track = track;
            this.sampleBytes = sampleBytes;
            this.float24 = float24;
            this.label = label;
        }
    }

    static final class Wave {
        final int channels, rate, bits, frameBytes;
        final long offset, frames;
        final boolean floating;

        Wave(int channels, int rate, int bits, int frameBytes, long offset, long frames) {
            this(channels, rate, bits, frameBytes, offset, frames, false);
        }

        Wave(int channels, int rate, int bits, int frameBytes, long offset, long frames, boolean floating) {
            this.floating = floating;
            this.channels = channels;
            this.rate = rate;
            this.bits = bits;
            this.frameBytes = frameBytes;
            this.offset = offset;
            this.frames = frames;
        }

        long durationMs() { return 1000 * frames / rate; }

        static Wave read(RandomAccessFile stream) throws IOException {
            return read(stream, false);
        }

        static Wave readInput(RandomAccessFile stream) throws IOException {
            return read(stream, true);
        }

        private static Wave read(RandomAccessFile stream, boolean allowFloat) throws IOException {
            if (stream.readInt() != 0x52494646) throw new IOException(UiStrings.t("播放器需要 RIFF PCM 输出"));
            stream.readInt();
            if (stream.readInt() != 0x57415645) throw new IOException(UiStrings.t("PCM 输出不是 WAV"));
            int channels = 0, rate = 0, bits = 0, frameBytes = 0;
            boolean floating = false;
            while (stream.getFilePointer() + 8 <= stream.length()) {
                int kind = stream.readInt();
                long bytes = Integer.toUnsignedLong(Integer.reverseBytes(stream.readInt()));
                long offset = stream.getFilePointer();
                if (bytes > stream.length() - offset) throw new IOException(UiStrings.t("PCM 输出文件未写完"));
                if (kind == 0x666d7420 && bytes >= 16) {
                    int format = unsignedShort(stream);
                    channels = unsignedShort(stream);
                    rate = Integer.reverseBytes(stream.readInt());
                    stream.readInt();
                    frameBytes = unsignedShort(stream);
                    bits = unsignedShort(stream);
                    format = WaveSampleFormat.resolve(stream, format, bytes, bits);
                    floating = format == 3;
                    if (format != 1 && !(floating && allowFloat))
                        throw new IOException(UiStrings.t("处理后的 WAV 不是整数 PCM"));
                }
                if (kind == 0x64617461) {
                    if (channels < 1 || rate <= 0 || frameBytes <= 0 || frameBytes != channels * (bits / 8)
                            || (floating ? bits != 32 && bits != 64 : bits != 16 && bits != 24 && bits != 32) || bytes % frameBytes != 0 || bytes == 0) {
                        throw new IOException(UiStrings.t("处理后的 WAV 帧或采样格式无效"));
                    }
                    return new Wave(channels, rate, bits, frameBytes, offset, bytes / frameBytes, floating);
                }
                stream.seek(offset + bytes + (bytes & 1));
            }
            throw new IOException(UiStrings.t("处理后的 WAV 缺少音频数据"));
        }

        private static int unsignedShort(RandomAccessFile stream) throws IOException {
            return Short.toUnsignedInt(Short.reverseBytes(stream.readShort()));
        }
    }
}
