package org.rlplayer.android;

import android.os.SystemClock;
import org.json.JSONObject;

import java.io.File;

/** The writer publishes complete frames only. A reader can seek within this private PCM cache. */
final class GrowingPcm {
    private int requestedUsbPcmRate, requestedUsbPcmBits;
    void usbPcmRequest(int rate, int bits) { requestedUsbPcmRate = rate; requestedUsbPcmBits = bits; }
    int requestedUsbPcmRate() { return requestedUsbPcmRate; }
    int requestedUsbPcmBits() { return requestedUsbPcmBits; }

    static final int RAW_DSD_STARTUP_RING_SECONDS = 8;
    private static final int RAW_DSD_STARTUP_LIMIT_MS = 15_000;
    private static final int RAW_DSD_STARTUP_OBSERVATION_MS = 5_500;

    final File file;
    final PcmTrackOutput.Wave wave;
    int engineRate, dsdMultiple, sourceRate;
    int engineBits, engineValidBits;
    int inputRate, inputBits;
    boolean remotePcm;
    String sourceFormat;
    final long sourceFrames;
    volatile long frames;
    volatile long scannedFrames;
    volatile boolean done;
    volatile String failure;
    volatile JSONObject facts;
    private volatile JSONObject progressFacts;
    private JSONObject dsdConversion;

    // Set before the playback callback publishes the plan to the main thread.
    void convertedDsd(JSONObject conversion) {
        dsdConversion = conversion;
        engineRate = conversion.optInt("dsdRate", conversion.optInt("outputRate"));
        dsdMultiple = conversion.optInt("dsdLevel");
        engineBits = engineValidBits = inputBits = 1;
        inputRate = conversion.optInt("sourceDsdRate");
        sourceRate = conversion.optInt("intermediatePcmRate");
        sourceFormat = conversion.optString("sourceFormat", "DSD");
    }

    private void mergeConversion(JSONObject target) throws org.json.JSONException {
        if (dsdConversion == null) return;
        target.put("dsdConversion", dsdConversion);
        target.put("sourceFormat", sourceFormat);
        target.put("sourceDsdRate", inputRate);
        target.put("sourceDsdLevel", 64);
        target.put("decodedPcmRate", sourceRate);
        target.put("generatedDsdRate", engineRate);
        target.put("engineBits", 1);
        target.put("engineValidBits", 1);
    }
    boolean streamingDsd, rawDsdWire, networkDsdPcm, preparedSource;
    DspHintSession dspHints; // Set before publishing this plan to playback.
    private long plannedStartFrame;
    private int ringFrames;
    private volatile long consumerFrame;
    private volatile long monitorUnderruns;

    void enableDsdStreaming(long startFrame, int ringFrames) {
        streamingDsd = true;
        plannedStartFrame = startFrame;
        consumerFrame = startFrame;
        this.ringFrames = ringFrames;
    }

    void consumeAt(long frame) {
        if (streamingDsd) consumerFrame = Math.max(consumerFrame, frame);
    }

    long bufferCapacityFrames() { return ringFrames; }
    long bufferedFrames() { return Math.max(0, renderedUntilFrame() - consumerFrame); }
    void setHintPlaying(boolean playing) {
        if (dspHints == null) return;
        if (!playing && firstOutputAt != 0) gpuStartupHintInterrupted = true;
        dspHints.setPlaying(playing);
    }
    void resetHintPosition() {
        if (dspHints == null) return;
        gpuStartupHintInterrupted = true;
        dspHints.seek();
    }
    long monitorUnderruns() { return monitorUnderruns; }
    long firstPcmBlockAt() { return firstOutputAt; }

    boolean waitingForDsdSeek() {
        return streamingDsd && consumerFrame > renderedUntilFrame();
    }

    long dsdSeekTargetMs() { return consumerFrame * 1000 / wave.rate; }

    boolean alreadyReclaimed(long absoluteFrame) { return streamingDsd && absoluteFrame < consumerFrame; }

    void awaitDsdCapacity(long absoluteEnd) {
        if (dspHints != null) dspHints.checkControl();
        while (absoluteEnd - consumerFrame > ringFrames) {
            if (retryRawDsdWithCpu) throw new RetryRawDsdWithCpu();
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException(UiStrings.t("已停止 DSD 流式转换"));
            if (failure != null) throw new java.util.concurrent.CancellationException(failure);
            if (extendedRawDsdStartup() && !rawDsdStarted) rawDsdStartupBackpressure = true;
            java.util.concurrent.locks.LockSupport.parkNanos(15_000_000L);
            if (dspHints != null) dspHints.checkControl();
        }
        if (retryRawDsdWithCpu) throw new RetryRawDsdWithCpu();
    }

    void publishDsdBlock(long absoluteEnd) { publish(absoluteEnd - plannedStartFrame); }

    int contiguousDsdFrames(long relativeFrame, int requested) {
        if (!streamingDsd) return requested;
        return (int) Math.min(requested, ringFrames - (plannedStartFrame + relativeFrame) % ringFrames);
    }

    long dsdFileOffset(long relativeFrame) {
        long physical = streamingDsd ? (plannedStartFrame + relativeFrame) % ringFrames : relativeFrame;
        return wave.offset + physical * wave.frameBytes;
    }

    private volatile long firstOutputAt, firstOutputFrames, finishedAt;
    private volatile long measuredAt, lastPublishedAt;
    private volatile boolean gpuStartTrial, retryRawDsdWithCpu, gpuStartupHintInterrupted;
    private long rawDsdWarmAt, rawDsdWarmFrames;
    private long rawDsdWindowAt, rawDsdWindowFrames, rawDsdPreviousWindowAt, rawDsdPreviousWindowFrames;
    private long rawDsdTailAt, rawDsdTailFrames;
    private volatile boolean rawDsdStartupBackpressure;
    private volatile double rawDsdTerminalRealtimeX;
    volatile double rawDsdStartupMeasuredX;
    volatile long rawDsdStartupMeasuredMs, rawDsdStartupBufferedFrames, rawDsdStartupRequiredFrames;
    volatile String rawDsdStartupDecision = "";

    static final class RetryRawDsdWithCpu extends RuntimeException {}

    void enableRawDsdGpuStartTrial() { gpuStartTrial = true; }

    boolean gpuStartupHintTrial() {
        if (!gpuStartTrial || rawDsdStarted || retryRawDsdWithCpu || gpuStartupHintInterrupted
                || done || failure != null || !extendedRawDsdStartup()
                || wave.frames - plannedStartFrame <= 30L * wave.rate) return false;
        JSONObject observed = progressFacts;
        return observed != null && observed.optBoolean("usedGpu");
    }

    void resetForRawDsdCpuRetry() {
        frames = 0;
        progressFacts = null;
        firstOutputAt = firstOutputFrames = finishedAt = lastPublishedAt = measuredAt = measuredFrames = 0;
        rawDsdStableSinceMs = rawDsdWarmAt = rawDsdWarmFrames = 0;
        rawDsdWindowAt = rawDsdWindowFrames = rawDsdPreviousWindowAt = rawDsdPreviousWindowFrames = 0;
        rawDsdTailAt = rawDsdTailFrames = 0;
        rawDsdStartupBackpressure = false;
        rawDsdTerminalRealtimeX = rawDsdStartupMeasuredX = 0;
        rawDsdStartupMeasuredMs = rawDsdStartupBufferedFrames = rawDsdStartupRequiredFrames = 0;
        rawDsdStartupDecision = "";
        recentRealtimeX = startupConservativeX = 0;
        preparationReason = "gpu_throughput_cpu_retry";
        gpuStartTrial = false;
        retryRawDsdWithCpu = false;
    }

    private long measuredFrames;
    private volatile double recentRealtimeX;
    private volatile double startupConservativeX;
    private volatile boolean continuousOnly;
    private volatile boolean rawDsdStarted;
    private boolean finishShortRawPcmBeforePlayback;
    private long rawDsdCheckAt, rawDsdDeclineAt, rawDsdDeclineFrames;
    private volatile boolean rawDsdCpuPreferred;

    boolean preferCpuDsdInterpolation() {
        return preferCpuDsdInterpolation(SystemClock.elapsedRealtime());
    }

    boolean preferCpuDsdInterpolation(long now) {
        if (rawDsdCpuPreferred || !rawDsdStarted || done || consumerFrame <= plannedStartFrame)
            return rawDsdCpuPreferred;
        if (now - rawDsdCheckAt < 750) return false;
        rawDsdCheckAt = now;
        long available = bufferedFrames();
        if (wave.frames - renderedUntilFrame() <= 4L * wave.rate || available >= ringFrames * 9L / 10) {
            rawDsdDeclineAt = 0;
            return false;
        }
        if (rawDsdDeclineAt == 0 || available > rawDsdDeclineFrames) {
            rawDsdDeclineAt = now;
            rawDsdDeclineFrames = available;
            return false;
        }
        long lost = rawDsdDeclineFrames - available;
        rawDsdCpuPreferred = (now - rawDsdDeclineAt >= 4500 && lost >= wave.rate * 14L / 100)
                || (now - rawDsdDeclineAt >= 1500 && available < wave.rate && lost >= wave.rate / 5);
        return rawDsdCpuPreferred;
    }
    private long rawDsdStableSinceMs;
    private volatile String preparationReason = "measuring";

    GrowingPcm(File file, PcmTrackOutput.Wave wave, int engineRate, int dsdMultiple, int sourceRate, long sourceFrames,
               int engineBits, int engineValidBits, int inputRate, int inputBits, String sourceFormat) {
        this.file = file;
        this.wave = wave;
        this.engineRate = engineRate;
        this.dsdMultiple = dsdMultiple;
        this.sourceRate = sourceRate;
        this.sourceFrames = sourceFrames;
        this.inputRate = inputRate;
        this.inputBits = inputBits;
        this.sourceFormat = sourceFormat;
        this.engineBits = engineBits;
        this.engineValidBits = engineValidBits == 0 ? engineBits : engineValidBits;
    }

    void publish(long frames) { publish(frames, SystemClock.elapsedRealtime()); }

    void publish(long frames, long now) {
        if (frames <= this.frames) return;
        if (firstOutputAt == 0) {
            firstOutputFrames = frames;
            firstOutputAt = now;
            measuredFrames = frames;
            measuredAt = firstOutputAt;
        } else if (dsdMultiple != 0) {
            if (now - measuredAt >= 450) {
                recentRealtimeX = 1000.0 * (frames - measuredFrames) / wave.rate / (now - measuredAt);
                measuredAt = now;
                measuredFrames = frames;
            }
        }
        if (!rawDsdStarted && extendedRawDsdStartup()) {
            if (rawDsdWindowAt == 0) {
                rawDsdWindowAt = rawDsdPreviousWindowAt = rawDsdTailAt = now;
                rawDsdWindowFrames = rawDsdPreviousWindowFrames = rawDsdTailFrames = frames;
            } else if (now - rawDsdWindowAt >= 1_000) {
                rawDsdTailAt = rawDsdPreviousWindowAt;
                rawDsdTailFrames = rawDsdPreviousWindowFrames;
                rawDsdPreviousWindowAt = rawDsdWindowAt;
                rawDsdPreviousWindowFrames = rawDsdWindowFrames;
                rawDsdWindowAt = now;
                rawDsdWindowFrames = frames;
            }
            // Combine roughly two to three seconds of real publications before judging the tail.
            if (now - rawDsdTailAt >= 2_000)
                rawDsdTerminalRealtimeX = 1000.0 * (frames - rawDsdTailFrames) / wave.rate / (now - rawDsdTailAt);
        }
        lastPublishedAt = now;
        this.frames = frames;
    }

    void scan(long frames) {
        if (frames > scannedFrames) scannedFrames = frames;
    }

    long startFrame() {
        if (streamingDsd) return plannedStartFrame;
        JSONObject info = reportedFacts();
        return info == null ? 0 : info.optLong("monitorStartFrame");
    }

    long renderedUntilFrame() { return startFrame() + frames; }

    long startPositionMs() { return (1000 * startFrame() + wave.rate - 1) / wave.rate; }

    long fullDurationMs() { return wave.durationMs(); }

    boolean fastSeekEligible() {
        JSONObject info = reportedFacts();
        return dsdConversion == null && info != null && info.optBoolean("monitorFastSeekEligible");
    }

    boolean scanning() { return scannedFrames > 0 && frames == 0 && !done; }

    boolean requiresSustainedRawDsd() { return rawDsdWire && (inputBits > 1 || dsdMultiple == 1024); }

    boolean extendedRawDsdStartup() {
        return rawDsdWire && dsdMultiple == 1024 && inputBits == 1 && ringFrames > 4L * wave.rate;
    }

    boolean readyAt(long offset) { return readyAt(offset, SystemClock.elapsedRealtime()); }

    boolean readyAt(long offset, long now) {
        if (retryRawDsdWithCpu) return false;
        if (done) return true;
        if (finishShortRawPcmBeforePlayback) return false;
        long available = frames;
        long ahead = available - offset;
        if (dsdMultiple == 0) {
            long reserve = remotePcm && offset == 0 ? 3L * wave.rate : wave.rate / 12;
            if (ringFrames > 0) reserve = Math.min(reserve, ringFrames / 2);
            return ahead >= Math.max(1, reserve);
        }
        if (streamingDsd) {
            if (requiresSustainedRawDsd() && !rawDsdStarted) {
                long remaining = wave.frames - plannedStartFrame - offset;
                boolean full = ahead >= ringFrames * 95L / 100;
                boolean extended = extendedRawDsdStartup();
                boolean backpressured = extended ? rawDsdStartupBackpressure : full;
                long measureAt = backpressured ? Math.min(now, lastPublishedAt) : now;
                double unadjustedRate = observedRealtimeX(measureAt);
                double elapsedRate = unadjustedRate;
                if (gpuStartTrial && firstOutputAt != 0 && now - firstOutputAt >= 900 && rawDsdWarmAt == 0) {
                    rawDsdWarmAt = measureAt;
                    rawDsdWarmFrames = available;
                }
                if (gpuStartTrial && rawDsdWarmAt != 0 && measureAt - rawDsdWarmAt >= 1000)
                    elapsedRate = Math.max(elapsedRate, 1000.0 * (available - rawDsdWarmFrames)
                            / wave.rate / (measureAt - rawDsdWarmAt));
                double conservative = Math.min(elapsedRate, recentRealtimeX);
                boolean expired = extended && firstOutputAt > 0 && now - firstOutputAt >= RAW_DSD_STARTUP_LIMIT_MS;
                if (now - firstOutputAt < 900 || recentRealtimeX <= 0 || ahead < wave.rate) {
                    preparationReason = "measuring";
                    if (expired) refuseRawDsdStartup(ahead);
                    return false;
                }
                startupConservativeX = conservative * 0.92;
                if (inputBits > 1 && dsdMultiple == 1024 && wave.frames <= 15L * wave.rate
                        && startupConservativeX < 1.0) {
                    if (wave.frames - plannedStartFrame > ringFrames) {
                        preparationReason = "insufficient_throughput";
                        fail(UiStrings.t("这段音频无法在现有缓冲内预生成，当前滤波和 DSD 倍率无法连续供给 USB DAC。请选择较低倍率或更轻的滤波。"));
                    } else {
                        // Starting USB can reduce DSP throughput. A complete short segment already
                        // fitted in this ring needs no CPU production during playback.
                        preparationReason = "short_raw_pcm_prebuffer";
                        finishShortRawPcmBeforePlayback = true;
                    }
                    return false;
                }
                long reserve = wave.rate / 4;
                boolean coversRemainder = ahead >= Math.min(remaining,
                        Math.ceil(remaining * (1.0 - startupConservativeX)) + reserve);
                boolean fresh = !extended || backpressured || now - lastPublishedAt <= 750;
                long advancingClock = extended ? measureAt : now;
                if (startupConservativeX >= 1.02 && fresh) {
                    if (rawDsdStableSinceMs == 0) rawDsdStableSinceMs = advancingClock;
                } else {
                    rawDsdStableSinceMs = 0;
                }
                long quickStartCapacity = extended ? 4L * wave.rate : ringFrames;
                boolean sustained = rawDsdStableSinceMs > 0 && (advancingClock - rawDsdStableSinceMs >= 2250
                        || ahead >= Math.min(5L * wave.rate, quickStartCapacity * 95L / 100)
                        && startupConservativeX >= 1.40);
                boolean shortSource = remaining <= 15L * wave.rate;
                boolean boundedDsdSource = inputBits == 1 && dsdMultiple == 1024
                        && wave.frames <= 30L * wave.rate && ahead >= 2L * wave.rate && coversRemainder;
                boolean measuredCoverage = extended && boundedRawDsdStart(ahead, remaining, measureAt, unadjustedRate) && fresh;
                boolean mayStart = shortSource ? coversRemainder || startupConservativeX >= 1.0
                        : sustained || boundedDsdSource || measuredCoverage;
                if (!mayStart) {
                    preparationReason = extended ? "building_buffer" : "insufficient_throughput";
                    if (remaining > ahead && (extended ? backpressured || expired : full && rawDsdStableSinceMs == 0))
                        refuseRawDsdStartup(ahead);
                    return false;
                }
                if (extended) {
                    rawDsdStartupBufferedFrames = ahead;
                    rawDsdStartupDecision = sustained ? "sustained_throughput" : "bounded_realtime";
                }
                rawDsdStarted = true;
            }
            if (ahead < Math.min(wave.frames - plannedStartFrame - offset, wave.rate * (monitorUnderruns == 0 ? 1L : 3L))) {
                preparationReason = "building_buffer";
                return false;
            }
            preparationReason = "dsd_streaming";
            return ahead > 0;
        }
        if (continuousOnly) return false;
        long elapsed = now - firstOutputAt;
        if (firstOutputAt == 0 || elapsed < 900 || recentRealtimeX <= 0) return false;
        if (now - measuredAt > 1100) {
            preparationReason = "insufficient_throughput";
            return false;
        }
        double conservative = .8 * Math.min(observedRealtimeX(now), recentRealtimeX);
        if (conservative >= 1.0 && ahead >= 2L * wave.rate) {
            startupConservativeX = conservative;
            preparationReason = "sustained_throughput";
            return true;
        }
        double remaining = Math.max(0, wave.frames - available) / (wave.rate * Math.max(1e-9, conservative));
        if (ahead >= 3L * wave.rate && remaining + 2.0 <= (double)ahead / wave.rate) {
            startupConservativeX = conservative;
            preparationReason = "buffer_covers_remaining";
            return true;
        }
        preparationReason = conservative < 1.0 ? "insufficient_throughput" : "building_buffer";
        return false;
    }

    private boolean boundedRawDsdStart(long ahead, long remaining, long measureAt, double overallRate) {
        rawDsdStartupMeasuredMs = Math.max(0, measureAt - firstOutputAt);
        double measured = Math.min(overallRate, rawDsdTerminalRealtimeX);
        rawDsdStartupMeasuredX = measured;
        // Reserve 1.5 seconds of signal after accounting for the projected whole-segment deficit.
        // Discount the slower of the full and trailing samples by one percentage point.
        double fractionMissing = 1.0 - Math.max(0.0, Math.min(1.0, measured - .01));
        rawDsdStartupRequiredFrames = Math.min(remaining,
                (long) Math.ceil(remaining * fractionMissing) + wave.rate * 3L / 2);
        return measured >= .97 && rawDsdStartupMeasuredMs >= RAW_DSD_STARTUP_OBSERVATION_MS
                && ahead >= Math.max(6L * wave.rate, rawDsdStartupRequiredFrames);
    }

    private void refuseRawDsdStartup(long ahead) {
        JSONObject observed = reportedFacts();
        if (gpuStartTrial && observed != null && observed.optBoolean("usedGpu")
                && observed.optLong("gpuDispatchBlocks") > 0) {
            preparationReason = "gpu_throughput_cpu_retry";
            retryRawDsdWithCpu = true;
            return;
        }
        preparationReason = "insufficient_throughput";
        String reason = UiStrings.t("当前滤波和 DSD 倍率无法连续供给 USB DAC。请选择较低倍率或更轻的滤波。");
        if (extendedRawDsdStartup()) {
            rawDsdStartupBufferedFrames = ahead;
            rawDsdStartupDecision = preparationReason;
            if (rawDsdStartupMeasuredX > 0) reason += UiStrings.f(" · 生成速度 %.2f×", rawDsdStartupMeasuredX);
        }
        fail(reason);
    }

    String preparationMode() {
        if (dsdMultiple == 0) return "progressive";
        if (streamingDsd) return "dsd_streaming";
        return continuousOnly || preparationReason.equals("insufficient_throughput") ||
                preparationReason.equals("completed_before_start") ? "pre_generate" : "adaptive";
    }

    String preparationReason() { return dsdMultiple == 0 ? "pcm_progressive" : preparationReason; }

    double recentRealtimeX() { return recentRealtimeX; }

    double observedRealtimeX() {
        long now = finishedAt == 0 ? SystemClock.elapsedRealtime() : finishedAt;
        return observedRealtimeX(now);
    }

    private double observedRealtimeX(long now) {
        long start = firstOutputAt;
        if (start == 0 || now - start < 350) return 0;
        return 1000.0 * (frames - firstOutputFrames) / wave.rate / (now - start);
    }

    double conservativeRealtimeX() { return .8 * Math.min(observedRealtimeX(), recentRealtimeX); }
    double startupConservativeX() { return startupConservativeX; }

    void underrun() {
        if (streamingDsd) { monitorUnderruns++; return; }
        if (dsdMultiple != 0) {
            continuousOnly = true;
            preparationReason = "underrun_wait_for_completion";
        }
    }

    void publishInitialFacts(String json) {
        if (facts != null || (!streamingDsd && progressFacts != null)) return;
        try {
            JSONObject parsed = new JSONObject(json);
            if (!parsed.optBoolean("ok") || parsed.optInt("monitorRate") != wave.rate
                    || parsed.optInt("monitorBits") != wave.bits) {
                throw new IllegalStateException(UiStrings.t("原生 PCM 的格式与输出计划不符"));
            }
            mergeConversion(parsed);
            if (dspHints != null) parsed.put("adpf", AndroidDspHints.json(dspHints.facts()));
            progressFacts = parsed;
        } catch (org.json.JSONException malformed) {
            throw new IllegalStateException(UiStrings.t("无法读取原生 PCM 的处理数据"), malformed);
        }
    }

    JSONObject reportedFacts() {
        JSONObject completed = facts;
        return completed == null ? progressFacts : completed;
    }

    void finish(JSONObject facts) {
        try {
            mergeConversion(facts);
        } catch (org.json.JSONException malformed) {
            throw new IllegalStateException(UiStrings.t("无法记录 DSD 转换事实"), malformed);
        }
        this.facts = facts;
        publish(facts.optLong("outputFrames", frames));
        if (dsdMultiple != 0 && !streamingDsd && !continuousOnly && !preparationReason.equals("sustained_throughput") &&
                !preparationReason.equals("buffer_covers_remaining")) preparationReason = "completed_before_start";
        finishedAt = SystemClock.elapsedRealtime();
        done = true;
    }

    void fail(String reason) { failure = reason; }
}
