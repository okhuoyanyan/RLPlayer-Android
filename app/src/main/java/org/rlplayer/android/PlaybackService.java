package org.rlplayer.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class PlaybackService extends Service {
    public static final int REPEAT_OFF = 0, REPEAT_ALL = 1, REPEAT_ONE = 2;
    private static final String CHANNEL = "rlplayer.playback";
    private static final String ACTION = "org.rlplayer.android.PLAYBACK.";
    static final int NOTIFICATION = 114;
    static final String NOTIFICATION_TRACK_ID = "org.rlplayer.android.mediaTrackId";
    static final int MAX_NATIVE_RATE = 1_536_000;
    private static final String USB_PREFS = "rlplayer_usb_output";
    private static final float USB_DEFAULT_GAIN = 0.06309573f;
    static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    public static Intent intent(Context context) { return new Intent(context, PlaybackService.class); }

    public final class LocalBinder extends Binder {
        public PlaybackService service() { return PlaybackService.this; }
    }

    public static final class FilterStage {
        public final int inputRate, outputRate, tapsPerPhase;
        public final boolean usesFixed;

        private FilterStage(JSONObject stage) {
            this(stage.optInt("inputRate"), stage.optInt("outputRate"),
                    stage.optInt("tapsPerPhase"), stage.optBoolean("usesFixed"));
        }

        private FilterStage(int inputRate, int outputRate, int tapsPerPhase, boolean usesFixed) {
            this.inputRate = inputRate;
            this.outputRate = outputRate;
            this.tapsPerPhase = tapsPerPhase;
            this.usesFixed = usesFixed;
        }
    }

    public static final class ProcessingFacts {
        public final String sourceDecoder, sourceFormat, requestedPreset, appliedPreset, requestedBackend,
                gpuDevice, outputDevice, mode, peakPolicy, preparationMode, monitorEncoding,
                requestedSdmModulator, appliedSdmModulator, appliedSdmDither, preparationReason;
        public final boolean verifiedSource, engineVerified, usedGpu, usbExclusive, usbSessionActive;
        public final boolean pcmSamplesUnchanged, pcmEffectsChanged;
        public final double appliedPcmGainDb;
        public final int gpuFilterStageMask;
        public final String usbStats;
        public final int usbRate, usbBits, requestedUsbPcmRate, requestedUsbPcmBits;
        public final long usbCompletedFrames, usbUnderruns, usbFirstWriteMs, usbSessionStarts, sourceRenderElapsedMs;
        public final long renderedOutputFrames;
        public final float usbGain;
        public final String usbVolumeMode;
        public final boolean usbPcmSourceDirect, usbPcmDigitalUnity, usbPcm16In32;
        public final long usbModifiedPcmFrames;
        public final String inputSampleFormat, dspSampleFormat;
        public final int integerQuantizationStages;
        public final boolean floatPlaybackSource, floatPlaybackBypass;
        public final int audioTrackEncoding;
        public final long floatPlaybackClampedSamples, floatPlaybackNonFiniteSamples;
        public final boolean streamingDsd;
        public final long firstPcmBlockMs, firstTransportMs, bufferedMonitorFrames, producedDsdFrames,
                monitorUnderruns, bufferCapacityFrames, completedMonitorFrames, firstOutputSourceDsdFrames, firstOutputSourcePcmFrames, dsdSourceFramesRead;
        public final long dsdCpuInterpolationBlocks;
        public final int dsdLiveCpuSwitches;
        public final double dsdTranscodeMs, dsdExtractMs, streamGpuWallMs;
        public final String streamGpuFallback, streamGpuStage, streamSdmExecution, streamSdmExecutionFallback;
        public final String decodePreference;
        public final String platformPcmEncoding;
        public final boolean usbNativeDsdRequested, usbNativeDsdActive, usbDop;
        public final int usbNativeDsdRate;
        public final int sourceRate, sourceBits, sourcePcmRate, targetRate, engineBits, engineValidBits,
                monitorRate, monitorBits, gpuDispatchBlocks, sdmOrder, audioBufferFrames, audioTrackRate, androidRouteType, sourcePcmBits;
        public final int[] routeAdvertisedRates;
        public final double peakGainDb, peakExtraAttenuationDb, productionRealtimeX, recentRealtimeX,
                conservativeRealtimeX, startupConservativeX, sdmDitherLsb;
        public final double rawDsdStartupMeasuredX;
        public final long rawDsdStartupMeasuredMs, rawDsdStartupBufferedFrames, rawDsdStartupRequiredFrames;
        public final String rawDsdStartupDecision;
        public final double pcmDsdFirMs, pcmDsdModulationMs;
        public final int pcmDsdModulationThreads;
        public final long pcmDsdFirSimdOutputs, pcmDsdOverlappedBlocks;
        public final long peakProtectedBlocks, peakTriggeredBlocks;
        public final List<FilterStage> stages;
        final DspHintSession.Facts adpf;

        private ProcessingFacts(PlaybackService service, State state, GrowingPcm stream, JSONObject facts) {
            adpf = stream == null || stream.dspHints == null ? null : stream.dspHints.facts();
            streamingDsd = stream != null && stream.streamingDsd;
            firstPcmBlockMs = !streamingDsd || stream.firstPcmBlockAt() == 0 || service.sourceRenderStartedAt == 0
                    ? -1 : stream.firstPcmBlockAt() - service.sourceRenderStartedAt;
            long firstTransport = service.pcm == null ? -1 : service.usbExclusiveRequested()
                    ? service.pcm.usbFirstWriteMs() : service.pcm.firstPresentationMs();
            firstTransportMs = !streamingDsd || firstTransport < 0 ? -1 : service.pcm.startedAt() + firstTransport - service.sourceRenderStartedAt;
            bufferedMonitorFrames = streamingDsd ? stream.bufferedFrames() : 0;
            bufferCapacityFrames = streamingDsd ? stream.bufferCapacityFrames() : 0;
            monitorUnderruns = streamingDsd ? stream.monitorUnderruns() : 0;
            if (!streamingDsd) producedDsdFrames = 0;
            else if ((stream.done || stream.rawDsdWire && stream.inputBits > 1) && facts != null)
                producedDsdFrames = facts.optLong("generatedDsdFrames");
            else producedDsdFrames = Math.min(stream.sourceFrames * (stream.dsdMultiple / 64),
                    stream.frames * stream.engineRate / stream.wave.rate);
            completedMonitorFrames = service.pcm == null ? 0 : service.usbExclusiveRequested()
                    ? service.pcm.usbCompletedFrames() : service.pcm.presentedFrames();
            streamGpuFallback = !streamingDsd || facts == null ? "" : facts.optString("gpuFallbackReason");
            firstOutputSourceDsdFrames = !streamingDsd || facts == null ? 0 : facts.optLong("firstOutputSourceDsdFrames");
            dsdSourceFramesRead = !streamingDsd || facts == null ? 0 : facts.optLong("sourceDsdFramesRead");
            firstOutputSourcePcmFrames = !streamingDsd || facts == null ? 0 : facts.optLong("firstOutputSourceFrames");
            dsdCpuInterpolationBlocks = facts == null ? 0 : facts.optLong("dsdCpuInterpolationBlocks");
            dsdLiveCpuSwitches = facts == null ? 0 : facts.optInt("dsdLiveCpuSwitches");
            dsdTranscodeMs = !streamingDsd || facts == null ? 0 : facts.optDouble("transcodeMs", 0);
            dsdExtractMs = !streamingDsd || facts == null ? 0 : facts.optDouble("extractMs", 0);
            streamGpuWallMs = !streamingDsd || facts == null ? 0 : facts.optDouble("gpuDispatchWallMs", 0);
            streamGpuStage = !streamingDsd || facts == null ? "" : facts.optString("gpuStage");
            pcmDsdFirMs = facts == null ? 0 : facts.optDouble("sourceFirMs", 0);
            pcmDsdModulationMs = facts == null ? 0 : facts.optDouble("modulationMs", 0);
            pcmDsdModulationThreads = facts == null ? 0 : facts.optInt("modulationWorkerThreads");
            pcmDsdFirSimdOutputs = facts == null ? 0 : facts.optLong("pcmDsdFirSimdOutputs");
            pcmDsdOverlappedBlocks = facts == null ? 0 : facts.optLong("overlappedInterpolationBlocks");
            streamSdmExecution = !streamingDsd || facts == null ? "" : facts.optString("sdmExecution");
            streamSdmExecutionFallback = !streamingDsd || facts == null ? "" : facts.optString("sdmExecutionFallback");
            boolean platform = !service.activePlatformSource.isEmpty();
            boolean android = service.system != null;
            int nativeDsdSourceRate = service.pcm == null ? 0 : service.pcm.nativeDsdSourceRate();
            verifiedSource = stream != null || nativeDsdSourceRate > 0;
            engineVerified = facts != null;
            // These fields describe the native renderer's actual result.
            appliedPcmGainDb = facts == null ? Double.NaN : facts.optDouble("appliedVolumeDb");
            String crossfeed = facts == null ? "" : facts.optString("crossfeed");
            pcmEffectsChanged = service.pcm!=null&&service.pcm.postProcessed()
                    || stream!=null&&stream.preparedSource || facts != null && (Double.isFinite(appliedPcmGainDb) && appliedPcmGainDb != 0
                    || facts.optDouble("headphonePreampDb", 0) != 0 || facts.optInt("eqBands") > 0
                    || facts.optDouble("ispTrim", 0) != 0 || facts.optDouble("loudBass", 0) != 0
                    || facts.optInt("cleanup") != 0 || facts.optInt("irTaps") > 0
                    || !crossfeed.isEmpty() && !"off".equals(crossfeed)
                    || !"none".equals(facts.optString("dither", "none"))
                    || !"none".equals(facts.optString("noiseShaping", "none")));
            pcmSamplesUnchanged = facts != null && facts.optLong("outputFrames") > 0
                    && facts.optString("inputSampleFormat").startsWith("pcm_int")
                    && facts.optInt("inputRate") > 0 && facts.optInt("inputRate") == facts.optInt("outputRate")
                    && facts.optInt("inputBits") > 0 && facts.optInt("inputBits") <= facts.optInt("validBits")
                    && !facts.has("integerQuantizationStages") && facts.optInt("eqBands", -1) == 0
                    && "off".equals(crossfeed) && !pcmEffectsChanged
                    && "none".equals(facts.optString("dither")) && "none".equals(facts.optString("noiseShaping"));
            decodePreference = service.activeDecodePreference;
            platformPcmEncoding = service.activePlatformEncoding;
            sourceDecoder = platform ? service.activeCompressedDecoder : verifiedSource ? "RLPlayer" : android ? "Android MediaPlayer" : "";
            sourceFormat = nativeDsdSourceRate > 0 ? stream == null ? "DSF" : stream.sourceFormat : platform || stream == null
                    ? state.track == null ? "" : state.track.mimeType : stream.sourceFormat;
            sourceRate = nativeDsdSourceRate > 0 ? nativeDsdSourceRate
                    : stream != null ? stream.inputRate : state.track == null ? 0 : state.track.sampleRate;
            sourceBits = nativeDsdSourceRate > 0 ? 1
                    : stream != null ? stream.inputBits : state.track == null ? 0 : state.track.bitsPerSample;
            sourcePcmRate = stream == null ? 0 : stream.sourceRate;
            inputSampleFormat = nativeDsdSourceRate > 0 ? "dsd1" : facts == null ? "" : facts.optString("inputSampleFormat");
            dspSampleFormat = facts == null ? "" : facts.optString("dspSampleFormat");
            audioTrackEncoding = service.pcm == null ? 0 : service.pcm.configuredTrackEncoding();
            floatPlaybackSource = facts != null && facts.optBoolean("floatPlaybackSource");
            floatPlaybackBypass = floatPlaybackSource && audioTrackEncoding == AudioFormat.ENCODING_PCM_FLOAT;
            integerQuantizationStages = floatPlaybackSource && audioTrackEncoding != 0 && !floatPlaybackBypass
                    ? 1 : floatPlaybackSource && audioTrackEncoding == 0 ? -1
                    : facts == null ? -1 : facts.optInt("integerQuantizationStages", -1);
            floatPlaybackClampedSamples = facts == null ? -1 : facts.optLong("floatPlaybackClampedSamples", -1);
            floatPlaybackNonFiniteSamples = facts == null ? -1 : facts.optLong("floatPlaybackNonFiniteSamples", -1);
            JSONObject conversion = facts == null ? null : facts.optJSONObject("dsdConversion");
            sourcePcmBits = conversion == null ? streamingDsd && stream.inputBits == 1 && facts != null ? facts.optInt("intermediatePcmBits", 64) : 0
                    : conversion.optInt("intermediatePcmBits");
            boolean dsdConversion = streamingDsd && stream.inputBits == 1 || LocalAudio.isDsd64Source(state.track) && LocalAudio.supportsDsd64Conversion(state.dsdMultiple);
            requestedPreset = dsdConversion ? "" : service.processing.requestedPreset();
            mode = nativeDsdSourceRate > 0 ? "raw-dsd" : service.processing.dsd != 0 ? "dsd" : android ? "system" : "pcm";
            String requestedModulation = StudioBank.option(service.processing.effects, "sdmModulator");
            requestedSdmModulator = "dsd".equals(mode)
                    ? requestedModulation.isEmpty() ? "dsd5" : requestedModulation : "";
            JSONObject modulatorFacts = conversion != null ? conversion : facts;
            appliedSdmModulator = modulatorFacts == null ? "" : modulatorFacts.optString("sdmModulator");
            appliedSdmDither = modulatorFacts == null ? "" : modulatorFacts.optString("sdmDither");
            sdmOrder = modulatorFacts == null ? 0 : modulatorFacts.optInt("effectiveOrder");
            sdmDitherLsb = modulatorFacts == null ? Double.NaN : modulatorFacts.optDouble("sdmDitherLsb", Double.NaN);
            requestedBackend = "dsd".equals(mode) && !streamingDsd ? "cpu" : service.processing.effects.optString("pcmBackend", "cpu");
            targetRate = state.targetRate;
            engineBits = state.engineBits;
            engineValidBits = state.engineValidBits;
            monitorRate = state.monitorRate;
            monitorBits = floatPlaybackSource && audioTrackEncoding == AudioFormat.ENCODING_PCM_16BIT ? 16
                    : floatPlaybackSource && audioTrackEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED ? 24
                    : state.monitorBits;
            audioBufferFrames=service.pcm==null?0:service.pcm.bufferFrames();
            audioTrackRate = service.pcm == null ? 0 : service.pcm.configuredTrackRate();
            androidRouteType = service.pcm == null ? service.systemRoute.type : service.pcm.route().type;
            usbExclusive = service.usbExclusiveRequested();
            usbNativeDsdRequested = service.usbNativeDsdRequested();
            usbNativeDsdRate = service.pcm == null ? 0 : service.pcm.usbDsdRate();
            usbNativeDsdActive = usbNativeDsdRate > 0;
            usbDop = usbNativeDsdActive && service.pcm.isDopOutput();
            usbSessionActive = service.usbSessionActive();
            usbRate = service.pcm == null ? 0 : service.pcm.usbRate();
            usbBits = service.pcm == null ? 0 : service.pcm.usbBits();
            usbCompletedFrames = service.pcm == null ? 0 : service.pcm.usbCompletedFrames();
            usbUnderruns = service.pcm == null ? 0 : service.pcm.usbUnderruns();
            usbSessionStarts = service.pcm == null ? 0 : service.pcm.usbSessionStarts();
            renderedOutputFrames = stream == null ? 0 : stream.frames;
            usbFirstWriteMs = service.pcm == null ? -1 : service.pcm.usbFirstWriteMs();
            requestedUsbPcmRate = stream == null ? 0 : stream.requestedUsbPcmRate();
            requestedUsbPcmBits = stream == null ? 0 : stream.requestedUsbPcmBits();
            usbStats = service.pcm == null ? "" : service.pcm.usbStats();
            usbGain = service.usbExclusiveVolume();
            usbVolumeMode = service.usbVolumeMode();
            usbModifiedPcmFrames = service.pcm == null ? 0 : service.pcm.usbModifiedPcmFrames();
            usbPcmSourceDirect = usbCompletedFrames > 0 && !usbNativeDsdActive && !platform
                    && ("WAV".equalsIgnoreCase(sourceFormat) || "FLAC".equalsIgnoreCase(sourceFormat))
                    && inputSampleFormat.startsWith("pcm_int") && sourceRate == usbRate && usbBits >= sourceBits
                    && "bit_perfect".equals(service.processing.effects.optString("playbackMode"))
                    && !service.processing.requiresDsp();
            usbPcmDigitalUnity = usbPcmSourceDirect && usbModifiedPcmFrames == 0 && usbGain == 1f;
            usbPcm16In32 = usbCompletedFrames > 0 && service.pcm != null && service.pcm.widenedUsbPcm();
            sourceRenderElapsedMs = service.sourceRenderElapsedMs;
            routeAdvertisedRates = service.pcm == null ? new int[0] : service.pcm.route().advertisedRates.clone();
            outputDevice = state.outputDevice;
            monitorEncoding = service.sinkEncoding;
            peakPolicy = facts != null ? facts.optString("gainPolicy") : "dsd".equals(mode) && !LocalAudio.isDsd64Source(state.track) ? LocalAudio.DSD_MONITOR_GAIN_POLICY : "";
            peakGainDb = conversion != null ? conversion.optDouble("headroomDb", Double.NaN)
                    : facts == null ? Double.NaN : facts.optDouble("dsdMonitorGainDb", Double.NaN);
            peakExtraAttenuationDb = facts == null ? Double.NaN : facts.optDouble("dsdMonitorExtraAttenuationDb", Double.NaN);
            peakProtectedBlocks = facts == null ? 0 : facts.optLong("dsdMonitorProtectedBlocks");
            peakTriggeredBlocks = facts == null ? 0 : facts.optLong("dsdMonitorTriggeredBlocks");
            preparationMode = stream != null ? stream.preparationMode() : android ? "system" : "pending";
            preparationReason = stream == null ? "pending" : stream.preparationReason();
            productionRealtimeX = stream == null ? 0 : stream.observedRealtimeX();
            recentRealtimeX = stream == null ? 0 : stream.recentRealtimeX();
            conservativeRealtimeX = stream == null ? 0 : stream.conservativeRealtimeX();
            startupConservativeX = stream == null ? 0 : stream.startupConservativeX();
            rawDsdStartupMeasuredX = stream == null ? 0 : stream.rawDsdStartupMeasuredX;
            rawDsdStartupMeasuredMs = stream == null ? 0 : stream.rawDsdStartupMeasuredMs;
            rawDsdStartupBufferedFrames = stream == null ? 0 : stream.rawDsdStartupBufferedFrames;
            rawDsdStartupRequiredFrames = stream == null ? 0 : stream.rawDsdStartupRequiredFrames;
            rawDsdStartupDecision = stream == null ? "" : stream.rawDsdStartupDecision;
            gpuDispatchBlocks = facts == null ? 0 : facts.optInt("gpuDispatchBlocks");
            gpuFilterStageMask = facts == null ? 0 : facts.optInt("gpuStageMask");
            usedGpu = facts != null && facts.optBoolean("usedGpu") && gpuDispatchBlocks > 0;
            gpuDevice = usedGpu ? facts.optString("gpuDevice") : "";
            JSONArray reported = facts == null || conversion != null ? null : facts.optJSONArray("stages");
            ArrayList<FilterStage> actual = new ArrayList<>();
            if (conversion != null && conversion.optInt("interpolationTapsPerPhase") > 0) {
                actual.add(new FilterStage(sourcePcmRate, targetRate,
                        conversion.optInt("interpolationTapsPerPhase"), false));
            }
            if (reported != null) for (int index = 0; index < reported.length(); index++) {
                JSONObject stage = reported.optJSONObject(index);
                if (stage != null) actual.add(new FilterStage(stage));
            }
            stages = Collections.unmodifiableList(actual);
            appliedPreset = conversion != null ? conversion.optString("filter")
                    : streamingDsd && facts != null ? facts.optString("filter")
                    : stages.isEmpty() ? "" : facts.optString("preset", state.preset);
        }
    }

    public static final class State {
        public final MusicLibrary.Track track;
        public final List<MusicLibrary.Track> queue;
        public final int index, repeat, targetRate, multiplier, monitorRate, dsdMultiple, engineBits, engineValidBits, monitorBits;
        public final long positionMs, durationMs;
        public final long renderedFrames, renderedMs, writtenFrames, presentedFrames, scanFrames, scanTotalFrames, scanMs,
                monitorCacheBytes;
        public final boolean playing, paused, preparing, shuffle, buffering, renderComplete, scanning;
        public final String message, error, preset, processingEvidence, outputDevice, routeNotice;

        public final ProcessingFacts processingFacts, lastStreamFacts;
        public final SharedOutputClock.Snapshot sharedOutputClock;
        public final String sharedClockRecovery;
        public final String adaptiveTransition;

        private State(PlaybackService service) {
            track = service.current();
            lastStreamFacts = service.lastStreamFacts;
            queue = service.queue;
            index = service.index;
            repeat = service.repeat;
            targetRate = service.activeRate;
            multiplier = service.processing.multiplier;
            monitorRate = service.activeMonitorRate;
            dsdMultiple = service.activeDsd;
            GrowingPcm stream = service.stream;
            JSONObject facts = stream == null ? null : stream.reportedFacts();
            engineBits = stream == null ? 0 : facts == null ? stream.engineBits : facts.optInt("engineBits", stream.engineBits);
            engineValidBits = stream == null ? 0 : facts == null ? stream.engineValidBits
                    : facts.optInt("engineValidBits", stream.engineValidBits);
            monitorBits = stream == null ? 0 : stream.wave.bits;
            sharedOutputClock = service.pcm == null || !service.playing ? null
                    : service.pcm.sharedOutputClock(monitorRate);
            sharedClockRecovery = service.sharedRecoveryDetail;
            adaptiveTransition = service.adaptiveIncomingMs == 0 || service.pcm != null && service.pcm.fadeInWritten()
                    ? service.adaptiveTransition : "";
            renderedFrames = stream == null ? 0 : stream.frames;
            monitorCacheBytes = stream == null ? 0 : stream.streamingDsd
                    ? stream.file.length() : renderedFrames * stream.wave.frameBytes + 44;
            renderedMs = monitorRate == 0 ? 0 : 1000 * renderedFrames / monitorRate;
            scanning = stream != null && stream.scanning();
            scanFrames = stream == null ? 0 : stream.scannedFrames;
            scanTotalFrames = scanFrames == 0 ? 0 : stream.sourceFrames;
            scanMs = stream == null ? 0 : 1000 * scanFrames / stream.sourceRate;
            writtenFrames = service.pcm == null ? 0 : service.pcm.writtenFrames();
            presentedFrames = service.pcm == null ? 0 : service.pcm.presentedFrames();
            renderComplete = stream != null && stream.done;
            buffering = service.waiting || (service.preparing && stream != null);
            positionMs = service.position();
            durationMs = service.duration;
            playing = service.playing;
            preparing = service.preparing;
            paused = service.isPaused();
            shuffle = service.shuffle;
            message = UiStrings.t(service.message);
            error = UsbExclusiveNotice.diagnostic(service.error);
            preset = service.activePreset;
            processingEvidence = service.evidence;
            outputDevice = service.route();
            routeNotice = service.routeFallbackNotice;
            processingFacts = new ProcessingFacts(service, this, stream, facts);
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private RemoteModeController phoneCastController;
    private MobileRtaNet.State phoneCastState;
    private boolean phoneCastOwnsForeground;
    private final ExecutorService prepareWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService edgeWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService coverWorker = Executors.newSingleThreadExecutor();
    private final Runnable libraryChanged = this::refreshLibraryMetadata;
    private long metadataRevision, coverGeneration;
    private Uri sessionCoverUri;
    private Bitmap sessionCover;
    private Future<?> coverJob;
    private final List<Integer> shuffled = new ArrayList<>();
    private List<MusicLibrary.Track> queue = Collections.emptyList();
    private Processing processing = new Processing("", 1, 0, new JSONObject());
    private Processing beforeEqPreview;
    private String eqPreviewTrack;
    private int index = -1, repeat, activeRate, previousDeviceId = -1;
    private long ticket, duration, stagedPosition;

    record Region(String track, long start, long end) {}
    private Region region;
    private boolean checkingRegion;
    private long lastLoopSeek;
    Region region() { return region; }

    boolean loop(String track, long start, long end) {
        if (current()==null || !current().id.equals(track) || start < 0 || end > duration
                || end < start || end-start < 500) return false;
        region=new Region(track,start,end);
        clearAlbumSuccessor();
        clearAdaptiveBoundary();
        lastLoopSeek=SystemClock.elapsedRealtime();
        seekTo(start);
        scheduleLoop();
        return true;
    }

    void clearLoop() {
        region=null;
        refreshAlbumSuccessor();
        publish();
    }

    private void scheduleLoop() {
        if (destroyed || region==null || !playing || checkingRegion) return;
        checkingRegion=true;
        long delay=Math.max(15,Math.min(150,region.end()-position()));
        main.postDelayed(() -> {
            checkingRegion=false;
            if (destroyed || !playing || region==null || current()==null || !region.track().equals(current().id)) return;
            long now=SystemClock.elapsedRealtime();
            if (position()>=region.end() && now-lastLoopSeek>=250) {
                lastLoopSeek=now;
                seekTo(region.start());
            }
            scheduleLoop();
        },delay);
    }
    private AdaptiveBoundary adaptiveBoundary;
    private MusicLibrary.Track adaptiveTarget;
    private Future<?> edgeJob;
    private String adaptiveTransition = "";
    private int adaptiveIncomingMs;
    private int sharedRecoveryRoute = -1, sharedRecoveryFrom, sharedRecoveryRate;
    private String sharedRecoveryDetail = "";
    private boolean diagnosticSlowSharedClock;
    private VerifiedOutputFormats.Format diagnosticCompletedFormat;
    private volatile long handoffRevision;
    private boolean shuffle, ready, playing, preparing, wantPlayback, focused, resumeOnFocus, foreground, destroyed;
    private boolean recorded, tickScheduled, restoredPause;
    private long lastCheckpoint, pendingSystemSeek = -1;
    private volatile boolean serviceStopped;
    private String activePreset = "", message = "", error = "", evidence = "";
    private RoutedAudioDevice systemRoute = RoutedAudioDevice.UNKNOWN;
    private AudioDeviceInfo rememberedSharedOutput;
    private Future<?> job;
    private volatile PcmTrackOutput pcm;
    private CueTimeline cueTimeline;
    private List<CueTimeline.Entry> cueSequence = Collections.emptyList();
    private long processedCueDurationMs = -1;
    private GrowingPcm stream;
    private String activePlatformSource = "";
    private String activePlatformEncoding = "", activeDecodePreference = "", activeCompressedDecoder = "";
    private boolean diagnosticPreferFloat;
    private QueueTransitionPolicy.Mode diagnosticQueueTransition;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener queueTransitionChanged = (prefs, key) -> {
        if (QueueTransitionPolicy.KEY.equals(key) && !this.diagnosticQueue) refreshAlbumSuccessor();
        if (QueueTransitionPolicy.ADAPTIVE.equals(key)) {
            refreshAdaptiveBoundary();
            if (playing) scheduleAdaptiveBoundary();
        }
    };
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener floatPreferenceChanged = (prefs, key) -> {
        if (FloatDecodePolicy.affectsPlayback(key) && !this.diagnosticQueue) refreshAlbumSuccessor();
    };
    private int activeMonitorRate, activeDsd;
    private long sourceRenderStartedAt, sourceRenderElapsedMs;
    private boolean diagnosticUsbPayload, diagnosticCaptureCompletion, diagnosticForcePcm16Endpoint;
    private int diagnosticUsbLeftHz, diagnosticUsbRightHz;
    private Integer diagnosticDsdPrerollOverride;
    private boolean diagnosticDspHintsDisabled;

    void forceDiagnosticUsbPcm16Endpoint() {
        if (!diagnosticQueue || !diagnosticUsbPayload) throw new IllegalStateException("PCM16 endpoint override is for payload QA only");
        diagnosticForcePcm16Endpoint = true;
    }
    void setDiagnosticDsdPreroll(int milliseconds) {
        if (!diagnosticQueue) throw new IllegalStateException("DSD preroll A/B requires a diagnostic queue");
        diagnosticDsdPrerollOverride = milliseconds;
    }

    void disableDiagnosticDspHints() {
        if (!diagnosticQueue) throw new IllegalStateException("ADPF override requires a diagnostic queue");
        diagnosticDspHintsDisabled = true;
    }

    void enableDiagnosticCaptureCompletion() {
        if (!diagnosticQueue) throw new IllegalStateException("Audio capture facts require a diagnostic queue");
        diagnosticCaptureCompletion = true;
    }
    void enableDiagnosticUsbPayload() {
        if (!diagnosticQueue) throw new IllegalStateException("USB payload audit is restricted to a diagnostic queue");
        diagnosticUsbPayload = true;
    }
    void enableDiagnosticSparseUsbPayload(int leftHz, int rightHz) {
        if (!diagnosticQueue || leftHz <= 0 || rightHz <= 0)
            throw new IllegalArgumentException("Sparse USB payload audit requires a diagnostic queue and tones");
        diagnosticUsbLeftHz = leftHz;
        diagnosticUsbRightHz = rightHz;
    }
    private ProcessingFacts lastStreamFacts;
    private boolean waiting;
    private boolean diagnosticQueue, skipTeardownCheckpoint;
    private String sinkEncoding = "";
    private MediaPlayer system;
    private MusicLibrary.Track albumSuccessor;
    private MediaPlayer albumNext;
    private boolean albumLinked;
    private int albumGeneration;
    private AudioManager audio;
    private UsbManager usbManager;
    private SharedPreferences usbPreferences;
    private volatile UsbRoute usbSelection;
    private UsbRoute diagnosticUsbSelection;
    private float diagnosticUsbGain, diagnosticUsbDigitalGain;
    private String diagnosticUsbVolumeMode;
    private float usbGain = USB_DEFAULT_GAIN;
    private float usbDigitalGain = USB_DEFAULT_GAIN;
    private String usbVolumeMode = "digital";
    private boolean usbVolumeBusy;
    private final ExecutorService usbVolumeWorker = Executors.newSingleThreadExecutor();

    private static final class UsbRoute {
        final String name, label, serial;
        final int vendor, product;

        UsbRoute(String name, String label, String serial, int vendor, int product) {
            this.name = name;
            this.label = UsbExclusive.cleanDisplayName(label, "USB 音频设备");
            this.serial = serial;
            this.vendor = vendor;
            this.product = product;
        }

        UsbRoute(UsbDevice device, String serial) {
            this(device.getDeviceName(), device.getProductName(),
                    serial, device.getVendorId(), device.getProductId());
        }

        boolean model(UsbDevice device) {
            return device != null && device.getVendorId() == vendor && device.getProductId() == product;
        }
    }
    private AudioFocusRequest focusRequest;
    private MediaSession mediaSession;
    private NotificationManager notifications;
    private PowerManager.WakeLock playbackWakeLock;
    private boolean keepCpuForOutput;
    private PlaybackLyrics playbackLyrics;
    private String mediaLyricId, mediaLyricLine = "";
    private String routeFallbackNotice = "";
    private boolean diagnosticMediaLyrics, publishingPlayback;
    private MusicLibrary library;
    private LocalAudio local;
    private File renderDir;

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent event) {
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(event.getAction())) {
                UsbExclusive.clearLastFormats();
                UsbDevice detached = Build.VERSION.SDK_INT >= 33
                        ? event.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
                        : event.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (usbDop != null && (detached == null || usbDop.matches(detached))) {
                    stopDetachedUsb();
                    return;
                }
                if (usbExclusiveRequested() && usbSelection != null && (usbSelection.model(detached) || usbExclusiveDevice() == null)) {
                    UsbDevice current = usbExclusiveDevice();
                    if (current == null || detached == null || current.getDeviceName().equals(detached.getDeviceName()))
                        stopDetachedUsb();
                }
            } else if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(event.getAction()) && !usbExclusiveRequested()) {
                if (BatteryAndControls.isUnplugPauseEnabled(PlaybackService.this)) routeLost();
            }
        }
    };
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            if (!usbExclusiveRequested() && !diagnosticQueue) refreshAlbumSuccessor();
        }

        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            if (usbExclusiveRequested()) return;
            for (AudioDeviceInfo device : removed) {
                if ((device.getId() == previousDeviceId || (pcm != null && device.getId() == pcm.route().id))
                        && device.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    routeLost();
                    break;
                }
            }
            if (!diagnosticQueue) refreshAlbumSuccessor();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        library = MusicLibrary.get(this);
        renderDir = new File(getCacheDir(), "playback-renders");
        if (renderDir.isDirectory() || renderDir.mkdirs()) {
            local = new LocalAudio(this, renderDir);
        }
        audio = getSystemService(AudioManager.class);
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null) {
            playbackWakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RLPlayer:local-audio-output");
            playbackWakeLock.setReferenceCounted(false);
        }
        notifications = getSystemService(NotificationManager.class);
        updatePlaybackNotificationLanguage();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(ATTRIBUTES)
                .setWillPauseWhenDucked(true).setOnAudioFocusChangeListener(this::focusChanged, main).build();
        mediaSession = new MediaSession(this, "RLPlayer");
        mediaSession.setSessionActivity(openApp());
        playbackLyrics = new PlaybackLyrics(this, openApp(), this::updateMediaLyrics);
        UiStrings.addListener(playbackLanguageChanged);
        FloatDecodePolicy.preferences(this).registerOnSharedPreferenceChangeListener(floatPreferenceChanged);
        QueueTransitionPolicy.preferences(this).registerOnSharedPreferenceChangeListener(queueTransitionChanged);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                if (!BatteryAndControls.isWireControlEnabled(PlaybackService.this)) return true;
                return super.onMediaButtonEvent(mediaButtonIntent);
            }
            @Override public void onPlay() { if (BatteryAndControls.isWireControlEnabled(PlaybackService.this)) systemPlay(true); }
            @Override public void onPause() { if (BatteryAndControls.isWireControlEnabled(PlaybackService.this)) systemPlay(false); }
            @Override public void onStop() { if (BatteryAndControls.isWireControlEnabled(PlaybackService.this)) systemStop(); }
            @Override public void onSkipToPrevious() { if (BatteryAndControls.isWireControlEnabled(PlaybackService.this)) systemStep(-1); }
            @Override public void onSkipToNext() { if (BatteryAndControls.isWireControlEnabled(PlaybackService.this)) systemStep(1); }
            @Override public void onSeekTo(long position) {
                if (phoneCastController != null) phoneCastController.seekPhoneCast(position);
                else seekTo(position);
            }
            @Override public void onSkipToQueueItem(long item) {
                if (item >= 0 && item < queue.size()) {
                    if (phoneCastController != null) phoneCastController.selectPhoneCast((int) item);
                    else begin((int) item);
                }
            }
        }, main);
        usbManager = getSystemService(UsbManager.class);
        usbPreferences = getSharedPreferences(USB_PREFS, MODE_PRIVATE);
        restoreUsbSelection();
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, Context.RECEIVER_EXPORTED);
        else registerReceiver(noisy, filter);
        audio.registerAudioDeviceCallback(devices, main);
        metadataRevision = library.metadataRevision();
        library.addListener(libraryChanged);
        restore();
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action != null) {
            switch (action) {
                case ACTION + "PREVIOUS": systemStep(-1); break;
                case ACTION + "NEXT": systemStep(1); break;
                case ACTION + "TOGGLE": playPause(); break;
                case ACTION + "STOP": systemStop(); break;
            }
        }
        if (serviceStopped && !foreground) stopSelfResult(startId);
        return START_NOT_STICKY;
    }

    private void restoreUsbSelection() {
        UsbRoute saved = usbPreferences.getBoolean("exclusive", false)
                ? new UsbRoute(usbPreferences.getString("name", ""), usbPreferences.getString("label", "USB 音频设备"),
                        usbPreferences.getString("serial", ""), usbPreferences.getInt("vendor", -1),
                        usbPreferences.getInt("product", -1))
                : null;
        UsbDevice attached = resolveUsbDevice(saved);
        if (saved != null && (attached == null || usbManager == null || !usbManager.hasPermission(attached))) {
            saved = null;
            if (!diagnosticQueue) persistUsbSelection(null);
        }
        usbSelection = saved;
        loadUsbProfile(true);
        usbGain = Math.min(usbGain, USB_DEFAULT_GAIN);
    }

    private void persistUsbSelection(UsbRoute selection) {
        if (diagnosticQueue || usbPreferences == null) return;
        SharedPreferences.Editor state = usbPreferences.edit().putBoolean("exclusive", selection != null);
        if (selection != null) {
            state.putString("name", selection.name).putString("label", selection.label)
                    .putString("serial", selection.serial).putInt("vendor", selection.vendor)
                    .putInt("product", selection.product);
        } else {
            state.remove("name").remove("label").remove("serial").remove("vendor").remove("product");
        }
        state.apply();
    }

    private UsbDevice resolveUsbDevice(UsbRoute selection) {
        if (selection == null || usbManager == null) return null;
        java.util.HashMap<String, UsbDevice> attached = usbManager.getDeviceList();
        UsbDevice exact = attached.get(selection.name);
        if (selection.model(exact) && (selection.serial.isEmpty() || selection.serial.equals(usbSerial(exact)))) return exact;
        if (!selection.serial.isEmpty()) for (UsbDevice device : attached.values()) {
            if (selection.model(device) && selection.serial.equals(usbSerial(device))) return device;
        }
        return null;
    }

    private String usbProfile() {
        UsbRoute route = usbSelection;
        if (route == null) return "";
        return "dac." + route.vendor + "." + route.product + "." +
                (route.serial.isEmpty() ? "model" : route.serial) + ".";
    }

    private void loadUsbProfile(boolean migrate) {
        String profile = usbProfile();
        usbVolumeMode = "digital"; // Hardware and unity require deliberate arming for a new attachment.
        usbDigitalGain = USB_DEFAULT_GAIN;
        if (!profile.isEmpty() && !diagnosticQueue) {
            boolean known = usbPreferences.contains(profile + "gain");
            boolean legacy = migrate && !usbPreferences.getBoolean("gain_profile_migrated", false);
            float previous = usbPreferences.getFloat(profile + "gain",
                    legacy ? usbPreferences.getFloat("gain", USB_DEFAULT_GAIN) : USB_DEFAULT_GAIN);
            if (Float.isFinite(previous) && previous >= 0 && previous <= 1) usbDigitalGain = previous;
            if (!known || legacy) usbPreferences.edit().putFloat(profile + "gain", usbDigitalGain)
                    .putBoolean("gain_profile_migrated", true).apply();
        }
        usbGain = usbDigitalGain;
    }

    String usbVolumeMode() { return usbVolumeMode; }
    String savedUsbVolumeMode() {
        return usbSelection == null ? "digital" : usbPreferences.getString(usbProfile() + "mode", "digital");
    }

    void inspectUsbHardwareVolume(UsbDevice dev, java.util.function.BiConsumer<UsbExclusive.VolumeInfo, String> done) {
        usbVolumeWorker.execute(() -> {
            try {
                UsbExclusive.VolumeInfo info = UsbExclusive.probeVolume(usbManager, dev);
                main.post(() -> { if (!destroyed) done.accept(info, ""); });
            } catch (Exception unavailable) {
                main.post(() -> { if (!destroyed) done.accept(null, reason(unavailable)); });
            }
        });
    }

    void changeUsbVolumeMode(UsbDevice dev, String mode, Integer hardwareValue,
                             java.util.function.Consumer<String> done) {
        if (pcm != null && pcm.rawDsdOutput()) {
            done.accept(pcm.isDopOutput() ? UiStrings.t("当前为 DoP。请使用 DAC 实体音量。") : "当前为原生 DSD。请使用 DAC 实体音量。");
            return;
        }
        if (dev == null || !dev.equals(usbExclusiveDevice()) || diagnosticQueue || usbVolumeBusy) {
            done.accept("请确认当前已选择此 DAC，并稍后重试。");
            return;
        }
        if (playing || preparing) {
            done.accept("请先暂停，待 USB 输出停止后调整音量方式。");
            return;
        }
        if ("fixed".equals(mode) && usbGain == 0f) {
            done.accept("当前已数字静音。请先选择安全数字衰减，再根据 DAC 实体音量确认固定 0 dB。");
            return;
        }
        if ("digital".equals(mode) || "fixed".equals(mode)) {
            applyUsbVolumeMode(mode);
            done.accept("");
            return;
        }
        usbVolumeBusy = true;
        UsbRoute selected = usbSelection;
        Float transferGain = "hardware".equals(usbVolumeMode) ? null : usbGain;
        usbVolumeWorker.execute(() -> {
            String failure = "";
            try {
                if (!UsbPlaybackTarget.LANE.tryLock())
                    throw new IOException(UiStrings.t("USB 音频仍在停止，请稍后重试"));
                try {
                    if (!dev.equals(usbExclusiveDevice())) throw new IOException(UiStrings.t("原 DAC 已离开"));
                    UsbExclusive.volumeOnDevice(usbManager, dev, transferGain,
                            transferGain == null ? hardwareValue : null);
                } finally { UsbPlaybackTarget.LANE.unlock(); }
            } catch (Exception unavailable) { failure = reason(unavailable); }
            String result = failure;
            main.post(() -> {
                usbVolumeBusy = false;
                if (destroyed || usbSelection != selected || !dev.equals(usbExclusiveDevice())) return;
                if (result.isEmpty()) applyUsbVolumeMode("hardware");
                done.accept(result);
            });
        });
    }

    private void applyUsbVolumeMode(String mode) {
        usbVolumeMode = mode;
        usbGain = "digital".equals(mode) ? usbDigitalGain : 1f;
        if (pcm != null) pcm.usbGain(usbGain);
        if (!diagnosticQueue && usbSelection != null)
            usbPreferences.edit().putString(usbProfile() + "mode", mode).apply();
        publish();
    }

    private boolean usbNativeDsd, diagnosticUsbNativeDsd;
    private DopWire.Connection usbDop;

    boolean usbSessionActive() {
        PcmTrackOutput output = pcm;
        return output != null && output.usbOpen();
    }

    boolean dopRequested() {
        return usbDop != null && usbDop.matches(usbExclusiveDevice());
    }

    void setDop(UsbDevice expected, Set<Integer> carriers, int maximum) {
        if (expected == null || usbVolumeBusy || destroyed) throw new IllegalStateException(UiStrings.t("当前 USB 设备不可用"));
        DopWire.Connection consent = new DopWire.Connection(expected.getDeviceName(), expected.getDeviceId(),
                expected.getVendorId(), expected.getProductId(), carriers, maximum);
        UsbDevice current = usbExclusiveDevice();
        if (!consent.matches(current) || !usbManager.hasPermission(current))
            throw new IllegalStateException(UiStrings.t("所选 USB 连接已变化"));
        changeDop(consent, UiStrings.f("当前 USB 连接已启用 DoP，最高 DSD%1$s。请在 DAC 上确认 DSD 模式。", maximum));
    }

    void clearDop() {
        if (usbDop != null) changeDop(null, UiStrings.t("已关闭 DoP"));
    }

    private void changeDop(DopWire.Connection consent, String notice) {
        long at = position();
        clearOutput();
        abandonFocus();
        endForeground();
        stagedPosition = at;
        restoredPause = current() != null;
        usbNativeDsd = false;
        usbDop = consent;
        message = notice;
        publish();
    }

    public boolean usbNativeDsdRequested() { return usbNativeDsd; }

    public boolean usbNativeDsdAvailable() {
        UsbDevice device = usbExclusiveDevice();
        return device != null && usbManager.hasPermission(device)
                && new UsbPlaybackTarget(usbManager, device).supportsNativeDsd();
    }

    public void setUsbNativeDsd(boolean enabled) {
        if (enabled && (!usbNativeDsdAvailable() || usbVolumeBusy))
            throw new IllegalStateException(UiStrings.t("请先连接并授权支持原生 DSD 的 USB DAC，等 USB 音量操作结束"));
        if (usbNativeDsd == enabled) return;
        long at = position();
        usbDop = null;
        usbNativeDsd = enabled;
        if (current() != null && (playing || ready || preparing)) {
            clearOutput();
            abandonFocus();
            stagedPosition = at;
            restoredPause = true;
        }
        message = enabled ? "已为当前连接启用原生 DSD。播放前请确认 DAC 实体音量。"
                : "已关闭原生 DSD。USB 独占使用 PCM。";
        publish();
    }

    static boolean silentTest() {
        return BuildConfig.DEBUG && BuildConfig.APPLICATION_ID.endsWith(".qa")
                && Boolean.getBoolean("rlplayer.test.silent");
    }

    public boolean usbExclusiveRequested() {
        String k=processing.effects.optString("boundRoute");
        return k.isEmpty()?usbSelection!=null:k.startsWith("usb:");
    }

    String selectedUsbKey(){
        UsbRoute s=usbSelection;
        if(s==null||resolveUsbDevice(s)==null)return "";
        return "usb:"+OutputPolicy.digest(s.vendor+"/"+s.product+"/"+(s.serial.isEmpty()?s.name:s.serial));
    }

    public String usbExclusiveLabel() {
        UsbRoute selection = usbSelection;
        return selection == null ? "" : selection.label;
    }

    public float usbExclusiveVolume() { return usbGain; }

    public UsbDevice usbExclusiveDevice() {
        String k=processing.effects.optString("boundRoute");
        return k.isEmpty()||k.equals(selectedUsbKey())?resolveUsbDevice(usbSelection):null;
    }

    private String usbSerial(UsbDevice device) {
        if (usbManager == null || !usbManager.hasPermission(device)) return "";
        try {
            String value = device.getSerialNumber();
            return value == null ? "" : value;
        } catch (SecurityException unavailable) {
            return "";
        }
    }

    public void setUsbExclusive(UsbDevice device) {
        if (usbVolumeBusy) return;
        float previousUsbGain = usbGain;
        long at = position();
        boolean restart = current() != null && (ready || preparing || playing);
        boolean play = playing || (preparing && wantPlayback);
        if (device != null && usbSelection != null && device.equals(usbExclusiveDevice())) return;
        if (device == null && usbSelection == null) return;
        usbSelection = device == null ? null : new UsbRoute(device, usbSerial(device));
        usbDop = null;
        usbNativeDsd = false;
        routeFallbackNotice = "";
        loadUsbProfile(false);
        usbGain = Math.min(usbGain, Math.min(previousUsbGain, USB_DEFAULT_GAIN));
        persistUsbSelection(usbSelection);
        if (restart) begin(index, play, at);
        else {
            error = "";
            message = usbSelection != null ? "已选择 USB 独占设备。" : "已选择 Android 系统输出。";
            publish();
        }
    }

    public void setUsbExclusiveVolume(float linear) {
        if (!Float.isFinite(linear) || linear < 0 || linear > 1) throw new IllegalArgumentException(UiStrings.t("USB 增益超出范围"));
        if (pcm != null && pcm.rawDsdOutput()) return;
        usbVolumeMode = "digital";
        usbDigitalGain = usbGain = linear;
        if (!diagnosticQueue && usbSelection != null) {
            usbPreferences.edit().putFloat(usbProfile() + "gain", linear)
                    .putString(usbProfile() + "mode", "digital").apply();
        }
        if (pcm != null) pcm.usbGain(linear);
        publish();
    }

    private void resetUsbSelectionToSystem() {
        usbSelection = null;
        usbDop = null;
        usbNativeDsd = false;
        loadUsbProfile(false);
        usbGain = Math.min(usbGain, USB_DEFAULT_GAIN);
        persistUsbSelection(null);
    }

    private void stopDetachedUsb() {
        boolean wasActive = playing || preparing || ready || pcm != null;
        long at = position();
        resetUsbSelectionToSystem();
        if (wasActive) {
            clearOutput();
            abandonFocus();
            stagedPosition = at;
            restoredPause = current() != null;
            checkpoint(false, at);
            endForeground();
            message = "USB DAC 已断开，已停止播放并切回本机输出";
            routeFallbackNotice = UiStrings.t("USB DAC 已断开，已停止播放并切回本机输出");
        } else {
            message = "USB DAC 已断开，已自动切回本机输出";
            routeFallbackNotice = UiStrings.t("USB DAC 已断开，已自动切回本机输出");
        }
        if(processing.effects.optString("boundRoute").startsWith("usb:"))
            message=routeFallbackNotice="绑定的 USB 设备已断开，已停止播放。";
        error = "";
        publish();
    }

    public State state() { return new State(this); }

    long handoffRevision() { return handoffRevision; }
    long playbackTicket() { return ticket; }
    boolean wantsPlayback() { return wantPlayback; }

    PhoneCastAudio.Request phoneCastRequest() {
        updateCueEntry();
        if (albumLinked && system != null) advanceLinkedAlbum(system);
        return phoneCastRequest(current(), position());
    }

    PhoneCastAudio.Request phoneCastRequest(MusicLibrary.Track track, long positionMs) {
        if (destroyed || track == null) return null;
        return new PhoneCastAudio.Request(getApplicationContext(), track, positionMs,
                beforeEqPreview == null ? processing : beforeEqPreview);
    }

    void updatePhoneCast(RemoteModeController controller, MobileRtaNet.State cast) {
        if (destroyed) return;
        phoneCastController = controller;
        phoneCastState = cast;
        if (cast != null && !foreground) {
            prepareForeground();
            phoneCastOwnsForeground = foreground;
        } else if (cast == null && phoneCastOwnsForeground) {
            phoneCastOwnsForeground = false;
            if (!playing && !preparing) endForeground();
        }
        publishMediaState();
    }

    private void systemPlay(boolean play) {
        if (phoneCastController != null) phoneCastController.setPhoneCastPaused(!play);
        else if (play) resume();
        else pause();
    }

    private void systemStep(int direction) {
        if (phoneCastController != null) phoneCastController.stepPhoneCast(direction);
        else if (direction < 0) previous();
        else next();
    }

    private void systemStop() {
        if (phoneCastController != null) phoneCastController.stopPhoneCast();
        else stop();
    }

    boolean pauseForHandoff(long revision) {
        updateCueEntry();
        if (albumLinked && system != null) advanceLinkedAlbum(system);
        if (destroyed || !playing || handoffRevision != revision) return false;
        pause();
        return true;
    }
    public void addListener(Runnable listener) { listeners.add(listener); }
    public void removeListener(Runnable listener) { listeners.remove(listener); }

    void refreshLibraryMetadata() {
        long revision = library.metadataRevision();
        if (destroyed || metadataRevision == revision) return;
        metadataRevision = revision;
        if (queue.isEmpty()) return;
        queue = Collections.unmodifiableList(library.refreshQueueMetadata(queue));
        publish();
    }

    void coverUpdated(Uri changed) {
        MusicLibrary.Track track = current();
        if (track == null || !changed.equals(MetadataRepository.get(this).cover(track))) return;
        sessionCoverUri = null;
        publish();
    }

    void coverChoiceChanged() { publish(); }

    public void setQueue(List<MusicLibrary.Track> tracks, int selected, String preset, int outputRate) {
        setProcessing(preset, outputRate);
        applyQueue(tracks, selected);
    }

    public void setQueue(List<MusicLibrary.Track> tracks, int selected, String preset, int multiplier, JSONObject effects) {
        setProcessing(preset, multiplier, effects);
        applyQueue(tracks, selected);
    }

    void playQueueItem(int index, String preset, int multiplier, JSONObject effects) {
        if (index < 0 || index >= queue.size()) throw new IllegalArgumentException(UiStrings.t("队列索引无效"));
        setProcessing(preset, multiplier, effects);
        begin(index);
    }

    private void applyQueue(List<MusicLibrary.Track> tracks, int selected) {
        applyQueue(tracks, selected, 0);
    }

    void playPcLibraryTrack(MusicLibrary.Track track, long positionMs, StudioBank settings) {
        setProcessing(settings.preset, settings.multiplier, settings.playbackEffects());
        applyQueue(List.of(track), 0, positionMs);
    }

    private void applyQueue(List<MusicLibrary.Track> tracks, int selected, long positionMs) {
        if (tracks == null || tracks.isEmpty()) {
            queue = Collections.emptyList();
            index = -1;
            shuffled.clear();
            stop();
            checkpoint(true);
            return;
        }
        if (selected < 0 || selected >= tracks.size()) throw new IllegalArgumentException(UiStrings.t("队列索引无效"));
        queue = Collections.unmodifiableList(new ArrayList<>(tracks));
        index = selected;
        rebuildShuffle();
        checkpoint(true, positionMs);
        begin(selected, true, positionMs);
    }

    void stagePhoneCastQueue(List<MusicLibrary.Track> tracks, int selected, long positionMs) {
        if (destroyed || tracks == null || selected < 0 || selected >= tracks.size()) return;
        discardEqPreview();
        boolean changed = !queue.equals(tracks);
        if (changed) queue = Collections.unmodifiableList(new ArrayList<>(tracks));
        index = selected;
        if (changed) rebuildShuffle();
        clearOutput();
        abandonFocus();
        stagedPosition = Math.max(0, duration > 0 ? Math.min(duration, positionMs) : positionMs);
        restoredPause = true;
        message = "已暂停";
        checkpoint(true, stagedPosition);
        publish();
    }

    public void playNext(MusicLibrary.Track track) { insertQueueItem(track, true); }
    public void enqueue(MusicLibrary.Track track) { insertQueueItem(track, false); }
    void clearQueue() { applyQueue(Collections.emptyList(), -1); }

    private void insertQueueItem(MusicLibrary.Track track, boolean immediate) {
        if (track == null) return;
        updateCueEntry();
        int slot = immediate && index >= 0 ? index + 1 : queue.size();
        boolean replanCue = immediate && cuePlanNeedsUpdate();
        long cuePosition = replanCue ? position() : 0;
        if (slot == index + 1) clearAlbumSuccessor();
        List<MusicLibrary.Track> updated = new ArrayList<>(queue);
        updated.add(slot, track);
        queue = Collections.unmodifiableList(updated);
        if (index < 0) {
            index = 0;
            duration = track.durationMs;
            restoredPause = true;
            message = "已加入播放队列";
            if (shuffle) shuffled.add(0);
        } else if (shuffle) {
            for (int i = 0; i < shuffled.size(); i++) {
                int previous = shuffled.get(i);
                if (previous >= slot) shuffled.set(i, previous + 1);
            }
            int where = immediate ? shuffled.indexOf(index) + 1 : shuffled.size();
            shuffled.add(where, slot);
        }
        if (replanCue) { checkpoint(true, cuePosition); replanCue(cuePosition); return; }
        checkpoint(true);
        publish();
    }

    public void moveQueueItem(int from, int to) {
        if (from < 0 || from >= queue.size() || to < 0 || to >= queue.size() || from == to) return;
        updateCueEntry();
        boolean replanCue = !cueSequence.isEmpty();
        long cuePosition = replanCue ? position() : 0;
        clearAlbumSuccessor();
        List<MusicLibrary.Track> updated = new ArrayList<>(queue);
        updated.add(to, updated.remove(from));
        queue = Collections.unmodifiableList(updated);
        index = movedIndex(index, from, to);
        if (shuffle) {
            for (int position = 0; position < shuffled.size(); position++) {
                shuffled.set(position, movedIndex(shuffled.get(position), from, to));
            }
        }
        if (replanCue) { checkpoint(true, cuePosition); replanCue(cuePosition); return; }
        checkpoint(true);
        publish();
    }

    private static int movedIndex(int index, int from, int to) {
        if (index == from) return to;
        if (from < to && index > from && index <= to) return index - 1;
        if (to < from && index >= to && index < from) return index + 1;
        return index;
    }

    public void removeQueueItem(int removed) {
        if (removed < 0 || removed >= queue.size()) return;
        updateCueEntry();
        boolean replanCue = !cueSequence.isEmpty();
        long cuePosition = replanCue ? position() : 0;
        if (removed == index || removed == index + 1) clearAlbumSuccessor();
        boolean current = index == removed;
        boolean needsOutput = ready || preparing || playing;
        boolean autoPlay = playing || preparing && wantPlayback;
        int replacement = Math.min(removed, queue.size() - 2);
        if (shuffle) {
            int order = shuffled.indexOf(removed);
            shuffled.remove(order);
            for (int i = 0; i < shuffled.size(); i++) {
                int previous = shuffled.get(i);
                if (previous > removed) shuffled.set(i, previous - 1);
            }
            if (!shuffled.isEmpty()) replacement = shuffled.get(Math.min(order, shuffled.size() - 1));
        }
        List<MusicLibrary.Track> updated = new ArrayList<>(queue);
        updated.remove(removed);
        queue = Collections.unmodifiableList(updated);
        if (queue.isEmpty()) {
            index = -1;
            stop();
            checkpoint(true);
            return;
        }
        if (!current) {
            if (index > removed) index--;
            if (replanCue) { checkpoint(true, cuePosition); replanCue(cuePosition); return; }
            checkpoint(true);
            publish();
            return;
        }
        index = replacement;
        checkpoint(true, 0);
        if (needsOutput) {
            begin(index, autoPlay, 0);
        } else {
            clearOutput();
            restoredPause = true;
            duration = current().durationMs;
            message = "已选择下一首";
            publish();
        }
    }

    public void setProcessing(String preset, int outputRate) {
        discardEqPreview();
        clearAlbumSuccessor();
        processing = new Processing(preset, 1, Math.max(0, outputRate), new JSONObject());
    }

    public void setProcessing(String preset, int multiplier, JSONObject effects) {
        if (!StudioBank.isSupportedFactor(multiplier)) {
            throw new IllegalArgumentException(UiStrings.t("当前版本不支持此 PCM 升频倍率。"));
        }
        discardEqPreview();
        clearAlbumSuccessor();
        processing = new Processing(preset, multiplier, 0, applyDvcIfEligible(effects));
    }

    void reapplyDvc() {
        applyProcessing(processing.preset, processing.multiplier, processing.effects);
    }

    private JSONObject applyDvcIfEligible(JSONObject sourceEffects) {
        try {
            JSONObject out = sourceEffects == null ? new JSONObject() : new JSONObject(sourceEffects.toString());
            if (usbExclusiveRequested() || ListeningMode.current(this) == ListeningMode.CUSTOM) {
                return out;
            }
            FloatDecodePolicy.Route route = sharedDecodeRoute(true);
            boolean bt = route != null && route.profile != null && FloatDecodePolicy.BLUETOOTH.equals(route.profile.category);
            if (!DeviceScreen.isDvcEnabled(this, bt)) {
                return out;
            }
            double db = DeviceScreen.getDvcDb(this, bt);
            out.put("volumeDb", db);
            out.put("dvcActive", true);
            return out;
        } catch (JSONException ignored) {
            return sourceEffects;
        }
    }

    void auditionEq(String trackId, JSONObject draft) {
        if (current() == null || !current().id.equals(trackId) || !playing)
            throw new IllegalStateException(UiStrings.t("请先播放需要试听的曲目"));
        long startAt = position();
        if (beforeEqPreview == null) beforeEqPreview = processing;
        eqPreviewTrack = trackId;
        JSONObject preview = new JSONObject();
        try {
            for (String key : new String[]{"volumeDb", "headroomDb", "boundRoute","boundName"})
                if (beforeEqPreview.effects.has(key)) preview.put(key, beforeEqPreview.effects.get(key));
            for (String key : new String[]{"eq", "eqPreampDb", "headphoneEq"})
                if (draft.has(key)) preview.put(key, draft.get(key));
        } catch (JSONException invalid) {
            discardEqPreview();
            throw new IllegalArgumentException(UiStrings.t("均衡参数无效"), invalid);
        }
        processing = new Processing("", 1, 0, preview);
        begin(index, true, startAt);
    }

    private void discardEqPreview() {
        if (beforeEqPreview != null) processing = beforeEqPreview;
        beforeEqPreview = null;
        eqPreviewTrack = null;
    }

    void endEqPreview() {
        if (beforeEqPreview == null) return;
        boolean keepPlaying = playing || (preparing && wantPlayback);
        long at = position();
        discardEqPreview();
        if (current() != null && (ready || preparing)) begin(index, keepPlaying, at);
    }

    public void applyProcessing(String preset, int multiplier, JSONObject effects) {
        Processing previous = processing;
        setProcessing(preset, multiplier, effects);
        if (phoneCastController != null && phoneCastState != null && phoneCastState.isActive()) {
            if (!processing.preset.equals(previous.preset) || processing.multiplier != previous.multiplier
                    || processing.absolute != previous.absolute || !processing.effects.toString().equals(previous.effects.toString()))
                phoneCastController.applyPhoneCastProcessing();
            checkpoint(false);
            publish();
        } else if (ready || preparing) begin(index, playing || (preparing && wantPlayback), position());
        else {
            checkpoint(false);
            publish();
        }
    }

    private List<CueTimeline.Entry> cueSequence(MusicLibrary.Track first) {
        if (!first.isCueTrack()) return Collections.emptyList();
        List<CueTimeline.Entry> entries = new ArrayList<>();
        for (int next = index; next < queue.size(); next++) {
            MusicLibrary.Track candidate = queue.get(next);
            if (!candidate.isCueTrack() || !candidate.uri.equals(first.uri)) break;
            if (!entries.isEmpty() && entries.get(entries.size() - 1).cueEnd75() != candidate.cueStart75) break;
            entries.add(new CueTimeline.Entry(next, candidate.cueStart75, candidate.cueEnd75));
            if (shuffle || repeat == REPEAT_ONE || candidate.cueEnd75 < 0) break;
        }
        return entries;
    }

    private boolean canKeepCueUsbFormat(MusicLibrary.Track track, UsbPlaybackTarget usb) throws IOException {
        if (local == null) return false;
        LocalAudio.PcmSource input = ContainerAudio.cue(track)?ContainerAudio.format(this,track.uri):local.sourcePcm(track.uri);
        if (input == null || input.floating) return false;
        try {
            return usb.chooseSourcePcm(input.rate, input.channels, input.bits, input.rate, 0)[1] == input.bits;
        } catch (java.io.InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private void updateCueEntry() {
        if (cueTimeline == null || pcm == null || !ready || region!=null) return;
        int target = cueTimeline.entryAt(pcm.monitorFrame());
        if (target <= index || target >= queue.size()) return;
        handoffRevision++;
        // Very short entries can share one playback-head update. Account for
        // their presented audio too, but publish only the current entry.
        while (index < target) {
            rememberPlayed();
            index++;
            recorded = false;
            duration = cueTimeline.duration(index);
        }
        evidence = stream != null && stream.rawDsdWire ? "CUE · 同源分轨连续播放 · " + rawDsdEvidence(stream, "")
                : "CUE · 同源分轨连续播放 · 原率 PCM";
        checkpoint(true);
        publish();
    }

    private boolean cuePlanNeedsUpdate() { return cueSequence.size() > 1; }

    private void replanCue(long positionMs) {
        begin(index, playing || preparing && wantPlayback, positionMs);
    }

    private void begin(int selected) {
        begin(selected, true, 0);
    }

    private void begin(int selected, boolean autoPlay, long initialPosition) {
        begin(selected, autoPlay, initialPosition, -1, 0, 0);
    }

    private void begin(int selected, boolean autoPlay, long initialPosition, int recoveryRoute, int previousRate, int recoveryRate) {
        begin(selected, autoPlay, initialPosition, recoveryRoute, previousRate, recoveryRate, null);
    }

    private void begin(int selected, boolean autoPlay, long initialPosition, int recoveryRoute, int previousRate, int recoveryRate,
                       AdaptiveBoundary incoming) {
        if (destroyed || usbVolumeBusy || selected < 0 || selected >= queue.size()) return;
        if (region!=null && !region.track().equals(queue.get(selected).id)) region=null;
        if (beforeEqPreview != null && !queue.get(selected).id.equals(eqPreviewTrack)) discardEqPreview();
        FloatDecodePolicy.Route nextRoute = FloatDecodePolicy.Route.UNKNOWN;
        if (!diagnosticQueue && !usbExclusiveRequested() && FloatDecodePolicy.supports(queue.get(selected)))
            nextRoute = sharedDecodeRoute(true);
        clearOutput();
        sharedRecoveryRoute = recoveryRoute;
        sharedRecoveryFrom = previousRate;
        sharedRecoveryRate = recoveryRate;
        if (sharedRecoveryRate > 0)
            sharedRecoveryDetail = "检测到 Android 共享音轨慢放，正在切换共享监听规格";
        lastStreamFacts = null;
        index = selected;
        MusicLibrary.Track track = current();
        Processing options = processing.forDsdSource(track.sourceDsdLevel);
        long currentTicket = ticket;
        activePreset = options.requestedPreset();
        activeRate = options.destination(track.sampleRate);
        activeDsd = options.dsd;
        if (activeDsd != 0 && track.sampleRate > 0) {
            activeRate = (track.sampleRate % 48000 == 0 ? 48000 : 44100) * activeDsd;
        }
        duration = track.durationMs;
        stagedPosition = initialPosition;
        if (NetworkMusicSource.owns(this,track.uri)
                && OfflineMusic.cacheOnly(this,NetworkMusicSource.location(track.uri).id())
                && OfflineMusic.saved(this,track.uri)==null) {
            fail(UiStrings.t("此目录只播放离线缓存。请先缓存歌曲或允许在线播放。"));
            return;
        }
        String binding=options.effects.optString("boundRoute");
        if(!binding.isEmpty() && (!binding.startsWith("usb:") ? OutputPolicy.find(audio,binding)==null
                : !binding.equals(selectedUsbKey()) || usbExclusiveDevice()==null || !usbManager.hasPermission(usbExclusiveDevice()))){
            fail("本组绑定的输出不可用，播放已停止。请连接设备，或在音乐台解除绑定。");
            return;
        }
        UsbDevice selectedUsb = usbExclusiveDevice();
        if (usbDop != null && (!usbDop.matches(selectedUsb) || !usbManager.hasPermission(selectedUsb))) {
            usbDop = null;
            fail(UiStrings.t("原 DoP 连接已断开。请重新选择输出设备。"));
            return;
        }
        if (usbExclusiveRequested() && (selectedUsb == null || usbManager == null || !usbManager.hasPermission(selectedUsb))) {
            if(!binding.isEmpty()){fail("本组 USB 输出已断开");return;}
            resetUsbSelectionToSystem();
            selectedUsb = null;
            if (!diagnosticQueue && FloatDecodePolicy.supports(track)) nextRoute = sharedDecodeRoute(true);
            routeFallbackNotice = UiStrings.t("未连接已授权的 USB DAC，已自动切回本机输出");
        } else {
            routeFallbackNotice = "";
        }
        UsbPlaybackTarget usb = selectedUsb == null ? null : new UsbPlaybackTarget(usbManager, selectedUsb, usbDop);
        prepareForeground();
        if (!foreground) return;
        preparing = true;
        wantPlayback = autoPlay;
        keepCpuForOutput = usb != null || options.requiresDsp();
        message = LocalAudio.supportsDsd64Conversion(options.dsd) && LocalAudio.isDsd64Source(track)
                ? "DSD64 → DSD" + options.dsd + " · 正在生成首批试听 PCM · 可取消"
                : options.dsd > 0 ? "DSD" + options.dsd + " · 正在打开音源并评估缓冲…"
                : "正在准备 " + track.title + "…";
        checkpoint(false, stagedPosition);
        publish();
        sourceRenderStartedAt = SystemClock.elapsedRealtime();
        boolean rawRequested = usbNativeDsd || usbDop != null;
        boolean useDspHints = !diagnosticDspHintsDisabled;
        boolean preferFloat = usb == null && preferFloat(track, nextRoute);
        boolean rawPcmCue = options.dsd > 0 && rawRequested && usb != null && usb.supportsNativeDsd();
        List<CueTimeline.Entry> plannedCue = cueSequence = !options.requiresDsp() || rawPcmCue
                ? cueSequence(track) : Collections.emptyList();
        job = prepareWorker.submit(() -> prepare(currentTicket, track, options, initialPosition, usb, rawRequested,
                preferFloat, plannedCue, recoveryRate, incoming, useDspHints, autoPlay));
        if (initialPosition == 0) scheduleAdaptiveBoundary();
    }

    private void prepare(long currentTicket, MusicLibrary.Track track, Processing options, long startPosition,
                         UsbPlaybackTarget usb, boolean rawRequested, boolean preferFloat,
                         List<CueTimeline.Entry> plannedCue, int recoveryRate, AdaptiveBoundary incoming,
                         boolean useDspHints, boolean playWhenReady) {
        File decoded = null, cueClip = null;
        try {
            if (options.dsd > 0 && track.sourceDsdLevel >= 1024)
                throw new IOException(UiStrings.t("当前音源已达到 DSD1024，无法继续升频。"));
            if (options.dsd == 0 && !plannedCue.isEmpty() && (usb == null || canKeepCueUsbFormat(track, usb))) {
                if (local == null) throw new IOException(UiStrings.t("无法创建 CUE 播放缓存"));
                Uri cueUri=track.uri;
                String codec="";
                if(ContainerAudio.cue(track)){
                    decoded=File.createTempFile("cue-container-", ".wav",renderDir);
                    codec=ContainerAudio.decode(this,track.uri,decoded,0).decoder;
                    cueUri=Uri.fromFile(decoded);
                }
                final String cueCodec=codec;
                LocalAudio.Rendered rendered = local.renderCue(cueUri, plannedCue, startPosition, (timeline, plan) ->
                        main.post(() -> {
                            if (!valid(currentTicket)) { plan.file.delete(); return; }
                            cueTimeline = timeline;
                            duration = timeline.duration(index);
                            if(!cueCodec.isEmpty())plan.sourceFormat=cueCodec;
                            startPcm(currentTicket, plan, "", "", usb);
                        }));
                main.post(() -> finishPcm(currentTicket, rendered, "", ""));
                return;
            }
            boolean nativePcm = track.isCueTrack() || nativeFormat(track);
            if (nativePcm || ContainerAudio.supports(track) || usb != null || options.requiresDsp() || OutputPolicy.needsPcm(options.effects) || preferFloat) {
                if (local == null) throw new IOException(UiStrings.t("无法创建本机音频缓存"));
                Uri source = track.uri;
                if (rawRequested && usb != null && usb.supportsNativeDsd() && !options.requiresDsp()
                        && (track.sourceName.toLowerCase(Locale.ROOT).endsWith(".dsf")
                            || "audio/dsf".equalsIgnoreCase(track.mimeType))) {
                    android.os.ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(source, "r");
                    if (fd == null) throw new IOException(UiStrings.t("无法打开 DSF 音源"));
                    UsbDsfSource dsd = new UsbDsfSource(new android.os.ParcelFileDescriptor.AutoCloseInputStream(fd));
                    if (!usb.dsdRate(dsd.dsdRate)) {
                        dsd.close();
                        throw new IOException(usb.dop ? UiStrings.t("当前 USB 连接未启用音源所需的 DoP 载波")
                                : UiStrings.t("当前 DAC 的原生 DSD 档位不支持此位率。请关闭原生模式后用 PCM 监听此音源。"));
                    }
                    if (!main.post(() -> startNativeDsd(currentTicket, dsd, usb))) dsd.close();
                    return;
                }
                if(rawRequested&&usb!=null&&!options.requiresDsp()&&!track.isCueTrack()
                        && AudioMetadata.dsdName(track.sourceName,track.mimeType)){
                    var signal=local.sourceDsd(source);
                    if(signal==null||signal.channels!=2||!usb.dsdRate(signal.dsdRate))throw new IOException("不支持此 DSD 直送档");
                    local.streamRlNetDsdSource(source,signal,startPosition,
                            plan->main.post(()->startPcm(currentTicket,plan,"","",usb)));
                    return;
                }
                if (options.dsd > 0 && LocalAudio.isDsd64Source(track)
                        && !LocalAudio.incompatibleDsdConversionEffects(options.effects)) {
                    if (!LocalAudio.supportsDsd64Conversion(options.dsd))
                        throw new IOException(UiStrings.t("DSD64 音源请选择 DSD128、256、512 或 1024 转换。"));
                    String preset = "";
                    String backend = options.effects.optString("pcmBackend", "cpu");
                    boolean builtInSpeaker = usb == null && ("cpu".equals(backend) || "auto".equals(backend))
                            && predictsBuiltInSpeaker();
                    LocalAudio.Rendered rendered = local.streamDsd64(source, options.dsd, options.effects,
                            plan -> main.post(() -> startPcm(currentTicket, plan, "", preset, usb)),
                            startPosition, usb == null ? null : usb::choose, builtInSpeaker,
                            rawRequested && usb != null && usb.supportsNativeDsd() ? usb : null, useDspHints, playWhenReady);
                    main.post(() -> finishPcm(currentTicket, rendered, "", preset));
                    return;
                }
                if (options.dsd == 0 && RemoteLibraryAudio.owns(source)
                        && AudioMetadata.dsdName(track.sourceName, track.mimeType)) {
                    LocalAudio.SinkFormat outputFormat = usb == null
                            ? recoveryRate == 0 ? null : (preferred, channels, bits, sourceRate, dsd) ->
                                LocalAudio.systemPcm(recoveryRate, channels, bits)
                            : usb::choose;
                    JSONObject effects = ReplayGain.playback(this, track, options.effects, 0);
                    LocalAudio.Rendered rendered = local.renderPcDsd(source, options, effects,
                            plan -> main.post(() -> startPcm(currentTicket, plan, "", options.requestedPreset(), usb, incoming)),
                            startPosition, outputFormat);
                    main.post(() -> finishPcm(currentTicket, rendered, "", rendered.facts.optString("preset")));
                    return;
                }
                boolean rawPcmDsd = options.dsd > 0 && rawRequested && usb != null;
                if (rawPcmDsd && !usb.supportsNativeDsd())
                    throw new IOException(usb.dop ? UiStrings.t("当前 USB 连接未启用音源所需的 DoP 载波")
                            : UiStrings.t("当前 USB DAC 不支持原生 DSD 传输"));
                if (rawPcmDsd && nativePcm) {
                    if (track.sourceDsdLevel > 0 || AudioMetadata.dsdName(track.sourceName, track.mimeType)) {
                        decoded = File.createTempFile("play-dsd-source-", ".wav", renderDir);
                        local.decodeDsd(source, decoded, true);
                        source = Uri.fromFile(decoded);
                    }
                    LocalAudio.Rendered rendered = local.streamPcmDsdUsb(source, track, options.dsd, options.effects,
                            (timeline, plan) -> main.post(() -> {
                                if (!valid(currentTicket)) { plan.file.delete(); return; }
                                cueTimeline = timeline;
                                if (timeline != null) duration = timeline.duration(index);
                                startPcm(currentTicket, plan, "", "", usb);
                            }), startPosition, usb, plannedCue);
                    main.post(() -> finishPcm(currentTicket, rendered, "", ""));
                    return;
                }
                int sourceRate;
                long cueDuration = -1;
                boolean cueIsFlac = false;
                String platformSource = "", platformEncoding = "", compressedDecoder = "";
                if (track.isCueTrack()) {
                    LocalAudio.Rendered slice = CueTrackSource.render(this, local, track, options.dsd > 0);
                    cueClip = slice.wav;
                    source = Uri.fromFile(cueClip);
                    sourceRate = slice.facts.getInt("inputRate");
                    cueDuration = slice.facts.getLong("outputFrames") * 1000 / sourceRate;
                    cueIsFlac = slice.flacBits > 0;
                } else if (nativePcm) {
                    sourceRate = track.sampleRate > 0 ? track.sampleRate : local.sourceRate(source);
                } else {
                    decoded = File.createTempFile("platform-", ".wav", renderDir);
                    PlatformPcmDecoder.Decoded platform;
                    try { platform = ContainerAudio.supports(track)? ContainerAudio.decode(this,source,decoded,0)
                            : PlatformPcmDecoder.decode(this, source, decoded); }
                    catch (IOException unavailable) {
                        if (ContainerAudio.supports(track) || !preferFloat || options.requiresDsp() || OutputPolicy.needsPcm(options.effects) || Thread.currentThread().isInterrupted()
                                || unavailable instanceof java.io.InterruptedIOException) throw unavailable;
                        openSystem(currentTicket, track, "preferred_system_fallback");
                        return;
                    }
                    platformEncoding = platform.encoding;
                    compressedDecoder = platform.decoder;
                    source = Uri.fromFile(decoded);
                    sourceRate = platform.rate;
                    platformSource = platform.decoder + " 解码 · " + platform.encoding;
                }
                if (rawPcmDsd) {
                    String decoderLabel = platformSource, decoder = compressedDecoder, encoding = platformEncoding;
                    LocalAudio.Rendered rendered = local.streamPcmDsdUsb(source, track, options.dsd, options.effects,
                            (timeline, plan) -> main.post(() -> {
                                if (!valid(currentTicket)) { plan.file.delete(); return; }
                                activePlatformSource = decoderLabel;
                                activePlatformEncoding = encoding;
                                activeCompressedDecoder = decoder;
                                startPcm(currentTicket, plan, decoderLabel, "", usb);
                            }), startPosition, usb, Collections.emptyList());
                    main.post(() -> finishPcm(currentTicket, rendered, decoderLabel, ""));
                    return;
                }
                int targetRate = options.destination(sourceRate);
                if (options.dsd == 0 && options.multiplier != 1 && targetRate <= 0) throw new IOException(UiStrings.t("无法识别源采样率，无法计算升频"));
                if (options.dsd == 0 && targetRate > MAX_NATIVE_RATE) throw new IOException(UiStrings.t("目标采样率超出当前音频引擎范围"));
                String selectedPreset = options.dsd == 0 ? options.pcmPreset(sourceRate, targetRate) : options.requestedPreset();
                int engineRate = options.dsd != 0 || targetRate == sourceRate ? 0 : targetRate;
                String label = platformSource;
                String decodedEncoding = platformEncoding;
                String decodedBy = compressedDecoder;
                String acceptedPreset = selectedPreset;
                long segmentDuration = cueDuration;
                boolean segmentFlac = cueIsFlac;
                LocalAudio.SinkFormat outputFormat = usb == null
                        ? recoveryRate == 0 ? null : (preferred, channels, bits, sourceRateHz, dsd) -> {
                            if (dsd != 0 || preferred % recoveryRate != 0)
                                throw new IOException(UiStrings.t("共享监听不能转换到恢复规格"));
                            return LocalAudio.systemPcm(recoveryRate, channels, bits);
                        }
                        : "bit_perfect".equals(options.effects.optString("playbackMode")) && !options.requiresDsp()
                            && nativePcm && !LocalAudio.isDsd64Source(track) ? usb::chooseSourcePcm : usb::choose;
                JSONObject effectiveEffects = ReplayGain.playback(this, track, options.effects, options.dsd);
                LocalAudio.Rendered rendered = local.renderStreaming(source, engineRate, selectedPreset,
                        effectiveEffects, options.dsd,
                        plan -> main.post(() -> {
                            if (!valid(currentTicket)) { plan.file.delete(); return; }
                            activePlatformEncoding = decodedEncoding;
                            activeCompressedDecoder = decodedBy;
                            activeDecodePreference = preferFloat ? "preferred" : "";
                            processedCueDurationMs = segmentDuration;
                            if (segmentDuration >= 0) {
                                duration = segmentDuration;
                                if (segmentFlac) plan.sourceFormat = "FLAC";
                            }
                            startPcm(currentTicket, plan, label, acceptedPreset, usb, incoming);
                        }),
                        startPosition, outputFormat);
                LocalAudio.Rendered reporting = rendered;
                if (effectiveEffects.has("replayGainAppliedDb")) {
                    JSONObject details = new JSONObject(rendered.facts.toString())
                            .put("replayGainAppliedDb", effectiveEffects.getDouble("replayGainAppliedDb"))
                            .put("replayGainPeak", effectiveEffects.optString("replayGainPeak"));
                    reporting = new LocalAudio.Rendered(rendered.wav, details, rendered.flacBits);
                }
                LocalAudio.Rendered snapshot = reporting;
                main.post(() -> finishPcm(currentTicket, snapshot, label, acceptedPreset));
            } else {
                openSystem(currentTicket, track, "");
            }
        } catch (Exception failure) {
            main.post(() -> {
                if (!valid(currentTicket)) return;
                if (usb != null && usbExclusiveRequested() && usbExclusiveDevice() == null) {
                    stopDetachedUsb();
                } else if (recoveryRate > 0)
                    pauseAfterSharedRecovery(startPosition, "无法打开基础共享监听规格，已暂停并保留位置。" + reason(failure));
                else fail(UiStrings.f("无法准备音频。%1$s", reason(failure)));
            });
        } finally {
            if (decoded != null) decoded.delete();
            if (cueClip != null) cueClip.delete();
        }
    }

    private void startNativeDsd(long currentTicket, UsbDsfSource source, UsbPlaybackTarget usb) {
        if (!valid(currentTicket)) {
            try { source.close(); } catch (IOException ignored) {}
            return;
        }
        activeRate = source.dsdRate;
        pcm = PcmTrackOutput.nativeDsd(source, new PcmTrackOutput.Listener() {
            @Override public void ready(long length, String format) {
                main.post(() -> {
                    if (valid(currentTicket)) {
                        sinkEncoding = format;
                        prepared(length, usb.dop ? UiStrings.t("双声道 DSF · USB DoP · DAC 实体音量")
                                : "双声道 DSF · 原生 USB DSD · DAC 实体音量");
                    }
                });
            }
            @Override public void completed() {
                main.post(() -> { if (valid(currentTicket)) complete(); });
            }
            @Override public void failed(String problem) {
                main.post(() -> { if (valid(currentTicket)) fail(problem); });
            }
        }, usb);
        if (usb.dop && diagnosticUsbPayload) pcm.enableUsbPayloadAudit();
        pcm.start();
        publish();
    }

    private void openSystem(long currentTicket, MusicLibrary.Track track, String policy) throws IOException {
        MediaPlayer player = new MediaPlayer();
        try {
            player.setAudioAttributes(ATTRIBUTES);
            player.setDataSource(this, track.uri);
        } catch (IOException | RuntimeException failure) {
            player.release();
            throw failure;
        }
        if (!main.post(() -> {
            if (valid(currentTicket)) activeDecodePreference = policy;
            startSystem(currentTicket, player);
        })) player.release();
    }

    FloatDecodePolicy.Route sharedDecodeRoute() { return sharedDecodeRoute(false); }

    private boolean predictsBuiltInSpeaker() {
        if (Build.VERSION.SDK_INT < 33 || audio == null) return false;
        try {
            List<AudioDeviceInfo> outputs = audio.getAudioDevicesForAttributes(ATTRIBUTES);
            return outputs.size() == 1 && outputs.get(0).getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private FloatDecodePolicy.Route sharedDecodeRoute(boolean upcoming) {
        if (usbExclusiveRequested() || diagnosticQueue) return FloatDecodePolicy.Route.UNKNOWN;
        AudioDeviceInfo reported = null;
        if (playing) {
            if (pcm != null) reported = pcm.route().device;
            else if (system != null && Build.VERSION.SDK_INT >= 28) {
                try { reported = system.getRoutedDevice(); }
                catch (IllegalStateException unavailable) { /* Use system prediction or the global default. */ }
            }
        }
        return FloatDecodePolicy.route(this, audio, ATTRIBUTES, reported, upcoming);
    }

    private boolean preferFloat(MusicLibrary.Track track, FloatDecodePolicy.Route route) {
        boolean selected = diagnosticQueue ? diagnosticPreferFloat
                : FloatDecodePolicy.resolvedMode(this, route.profile) == FloatDecodePolicy.Mode.PREFER_FLOAT;
        return selected && FloatDecodePolicy.supports(track);
    }

    void setDiagnosticPreferFloat(boolean enabled) {
        if (!diagnosticQueue) throw new IllegalStateException(UiStrings.t("诊断播放未启用"));
        diagnosticPreferFloat = enabled;
    }

    private void startPcm(long currentTicket, GrowingPcm plan, String platformSource, String selectedPreset, UsbPlaybackTarget usb) {
        startPcm(currentTicket, plan, platformSource, selectedPreset, usb, null);
    }

    private void startPcm(long currentTicket, GrowingPcm plan, String platformSource, String selectedPreset, UsbPlaybackTarget usb,
                          AdaptiveBoundary incoming) {
        if (!valid(currentTicket)) {
            plan.file.delete();
            return;
        }
        stream = plan;
        MusicLibrary.Track sourceTrack = current();
        plan.remotePcm = sourceTrack != null && NetworkMusicSource.cloud(this,sourceTrack.uri) != null
                && OfflineMusic.saved(this,sourceTrack.uri) == null;
        plan.setHintPlaying(wantPlayback);
        String processingSource = sourceEvidence(platformSource, plan.wave.floating);
        activePlatformSource = processingSource;
        activeRate = plan.engineRate;
        activeMonitorRate = plan.wave.rate;
        activeDsd = plan.dsdMultiple;
        activePreset = selectedPreset;
        waiting = true;
        message = plan.wave.floating ? "正在准备浮点监听"
                : plan.dsdMultiple != 0 ? dsdPreparationMessage(plan) : "正在计算监听 PCM";
        if (duration == 0) duration = plan.fullDurationMs();
        java.util.concurrent.atomic.AtomicBoolean cueUpdateQueued = new java.util.concurrent.atomic.AtomicBoolean();
        pcm = new PcmTrackOutput(plan, ATTRIBUTES, new PcmTrackOutput.Listener() {
            @Override public void ready(long length, String format) {
                main.post(() -> {
                    if (valid(currentTicket)) {
                        waiting = false;
                        sinkEncoding = format;
                        if (cueTimeline != null) {
                            prepared(cueTimeline.duration(index), plan.rawDsdWire
                                    ? "CUE · " + rawDsdEvidence(plan, processingSource)
                                    : "CUE · 源采样范围 · 原率 PCM · " + format);
                            return;
                        }
                        if (plan.rawDsdWire) {
                            prepared(length, rawDsdEvidence(plan, processingSource));
                            return;
                        }
                        if (plan.wave.floating) {
                            prepared(length, floatPlaybackEvidence(plan.wave.rate, plan.inputBits, processingSource,
                                    pcm.configuredTrackEncoding()));
                            return;
                        }
                        String detail = evidence.isEmpty() ? monitorEvidence(plan, processingSource, usb != null) : evidence;
                        if (usb != null && usbNativeDsd) detail += " · 当前曲目使用 USB PCM";
                        if (processedCueDurationMs >= 0) {
                            detail = "CUE 分轨 · " + detail;
                        }
                        prepared(processedCueDurationMs >= 0 ? processedCueDurationMs : length,
                                detail + " · " + format);
                    }
                });
            }
            @Override public void completed() {
                main.post(() -> {
                    if (valid(currentTicket)) {
                        updateCueEntry();
                        complete();
                    }
                });
            }
            @Override public void cueBoundary() {
                if (cueUpdateQueued.compareAndSet(false, true)) main.postDelayed(() -> {
                    cueUpdateQueued.set(false);
                    if (valid(currentTicket)) updateCueEntry();
                }, 40);
            }
            @Override public void failed(String problem) {
                main.post(() -> {
                    if (!valid(currentTicket)) return;
                    if (sharedRecoveryRate > 0)
                        pauseAfterSharedRecovery(position(), "共享监听恢复失败，已暂停并保留位置。" + problem);
                    else fail(problem);
                });
            }
            @Override public void streamingSeekMiss(long position) {
                main.post(() -> {
                    if (valid(currentTicket)) begin(index, playing || preparing && wantPlayback, position);
                });
            }
            @Override public void buffering(boolean pending) {
                main.post(() -> {
                    if (!valid(currentTicket) || waiting == pending) return;
                    waiting = pending;
                    if (playing) message = waiting ? "计算监听音频，正在缓冲" : "正在播放";
                    publish();
                });
            }
        }, usb);
        if (adaptivePcmSink()) {
            int in = incoming != null && sameAdaptiveTrack(incoming.right, current()) ? incoming.inMs : 0;
            pcm.adaptiveFades(plan.wave.rate, in, adaptiveBoundary == null ? 0 : adaptiveBoundary.outMs);
            adaptiveIncomingMs = in;
            if (incoming != null && sameAdaptiveTrack(incoming.right, current()))
                adaptiveTransition = incoming.transitionLabel() + " · 淡出 " + incoming.outMs + " ms · 淡入 " + in + " ms";
        }
        String key=processing.effects.optString("boundRoute");
        AudioDeviceInfo chosen=key.isEmpty()||usb!=null?null:OutputPolicy.find(audio,key);
        if(usb==null&&!key.isEmpty()&&chosen==null){fail("所绑定的设备已断开");return;}
        pcm.configure(processing.effects,chosen);
        pcm.usbGain(usbGain);
        pcm.setCueTimeline(cueTimeline);
        if (usb != null) {
            ProcessedDsdStartup startup = ProcessedDsdStartup.select(plan.rawDsdWire, plan.inputBits, plan.dsdMultiple,
                    ListeningMode.current(this) == ListeningMode.CUSTOM, diagnosticQueue, diagnosticDsdPrerollOverride);
            if (startup != ProcessedDsdStartup.EXISTING)
                pcm.enableProcessedDsdStartup(startup.prerollMs);
        }
        if (diagnosticUsbPayload && usb != null) pcm.enableUsbPayloadAudit();
        else if (usb != null && diagnosticUsbLeftHz > 0)
            pcm.enableSparseUsbPayloadAudit(diagnosticUsbLeftHz, diagnosticUsbRightHz);
        if (usb != null && !diagnosticForcePcm16Endpoint && !processing.requiresDsp()
                && processingSource.isEmpty() && plan.wave.rate == plan.inputRate && plan.wave.bits == 16
                && !plan.wave.floating && ("WAV".equals(plan.sourceFormat) || "FLAC".equals(plan.sourceFormat)))
            pcm.enableSourcePcmUsbCompatibility();
        pcm.start();
        publish();
    }

    private String rawDsdEvidence(GrowingPcm plan, String processingSource) {
        String source = plan.inputBits == 1 ? "DSD64 重调制" : "PCM 转 DSD";
        String output = usbDop != null ? UiStrings.t("USB DoP · DAC 实体音量") : "原生 USB DSD · DAC 实体音量";
        return (processingSource.isEmpty() ? "" : processingSource + " · ") + source + " · " + output;
    }

    private void finishPcm(long currentTicket, LocalAudio.Rendered rendered, String platformSource, String selectedPreset) {
        if (!valid(currentTicket) || stream == null) return;
        sourceRenderElapsedMs = Math.max(1, SystemClock.elapsedRealtime() - sourceRenderStartedAt);
        if (cueTimeline != null) {
            duration = cueTimeline.duration(index);
            publish();
            return;
        }
        duration = processedCueDurationMs >= 0 ? processedCueDurationMs
                : 1000 * stream.renderedUntilFrame() / stream.wave.rate;
        if (stream.wave.floating) {
            evidence = floatPlaybackEvidence(stream.wave.rate, stream.inputBits, platformSource,
                    pcm == null ? 0 : pcm.configuredTrackEncoding());
            publish();
            return;
        }
        if (stream.rawDsdWire) {
            evidence = rawDsdEvidence(stream, platformSource);
            publish();
            return;
        }
        boolean exclusive = usbExclusiveRequested();
        String processingSource = sourceEvidence(platformSource, false);
        String stages = monitorEvidence(stream, processingSource, exclusive);
        if (activeDsd == 0) stages = renderEvidence(rendered, processingSource, selectedPreset)
                + " · " + monitorEvidence(stream, "", exclusive);
        if (rendered.facts.has("replayGainAppliedDb")) stages += String.format(java.util.Locale.ROOT,
                " · ReplayGain %+.2f dB", rendered.facts.optDouble("replayGainAppliedDb"));
        if (processedCueDurationMs >= 0) stages = "CUE 分轨 · " + stages;
        evidence = stages + (sinkEncoding.isEmpty() ? "" : " · " + sinkEncoding);
        publish();
    }

    private String dsdPreparationMessage(GrowingPcm plan) {
        long seconds = plan.frames / plan.wave.rate;
        long total = (plan.wave.frames + plan.wave.rate - 1) / plan.wave.rate;
        double speed = plan.observedRealtimeX();
        String progress = seconds + " / " + total + " 秒";
        if (plan.streamingDsd) {
            if (plan.waitingForDsdSeek()) {
                return "正在定位到 " + MainActivity.time(plan.dsdSeekTargetMs()) + " · 已计算到 "
                        + MainActivity.time(1000 * plan.renderedUntilFrame() / plan.wave.rate) + " · 可取消";
            }
            if ("short_raw_pcm_prebuffer".equals(plan.preparationReason()))
                return (usbDop != null ? UiStrings.t("正在预生成 USB DoP · DSD") : "正在预生成原生 USB DSD") + plan.dsdMultiple + " · " + progress
                        + " · 完成后连续播放 · 可取消";
            String destination = !plan.rawDsdWire ? "分块计算监听 PCM "
                    : usbDop != null ? UiStrings.t("分块生成 USB DoP") + " " : "分块生成原生 USB DSD ";
            String source = plan.inputBits == 1 ? "DSD64" : "PCM";
            String throughput = speed > 0 ? String.format(Locale.ROOT, " · %.2f× 实时", speed) : "";
            return source + " → DSD" + plan.dsdMultiple + " · " + destination + progress + throughput
                    + " · 已缓冲 " + plan.bufferedFrames() / plan.wave.rate + " 秒 · 可取消";
        }
        if ("pre_generate".equals(plan.preparationMode())) {
            String estimate = speed <= 0 ? "" : String.format(Locale.ROOT,
                    " · %.2f× 实时 · 约剩 %d 秒", speed, (long) Math.ceil(Math.max(0, total - seconds) / speed));
            String label = "underrun_wait_for_completion".equals(plan.preparationReason())
                    ? "等待整曲生成" : "正在预生成监听缓存";
            return "DSD" + plan.dsdMultiple + " · " + label + " · " + progress + estimate + " · 可取消";
        }
        return "正在生成 DSD" + plan.dsdMultiple + " 监听 PCM · " + progress;
    }

    private static String monitorEvidence(GrowingPcm plan, String source, boolean exclusive) {
        String prefix = source.isEmpty() ? "" : source + " · ";
        String destination = " · PCM " + plan.wave.rate + " Hz / " + plan.wave.bits + " bit" + (exclusive ? " · USB 独占交付格式" : " 交给 Android");
        if (plan.dsdMultiple != 0) {
            return prefix + "真实 DSD" + plan.dsdMultiple + " "
                    + String.format(Locale.ROOT, "%.4f MHz", plan.engineRate / 1_000_000.0)
                    + " → 安全 PCM 监听" + destination;
        }
        return prefix + "引擎 " + plan.engineRate + " Hz / " + plan.engineBits + " bit"
                + (plan.engineRate == plan.wave.rate ? " · 原率送出" : " → 抗混叠转换") + destination;
    }

    private static String sourceEvidence(String decoder, boolean floating) {
        return decoder.isEmpty() || floating ? decoder : decoder + " · RLPlayer DSP";
    }

    static String floatPlaybackEvidence(int rate, int inputBits, String decoder, int encoding) {
        String source = decoder.isEmpty() ? "WAV IEEE float" + inputBits + " PCM" : decoder;
        String prefix = source + " · " + rate + " Hz";
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT)
            return prefix + " 原率浮点旁路 · Float32 交给 Android";
        int bits = switch (encoding) {
            case AudioFormat.ENCODING_PCM_16BIT -> 16;
            case AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24;
            case AudioFormat.ENCODING_PCM_32BIT -> 32;
            default -> 0;
        };
        return prefix + (bits > 0 ? " · Android 输出回退，交付 " + bits + " 位整数 PCM" : " · 等待 Android 音轨确认");
    }

    private void startSystem(long currentTicket, MediaPlayer player) {
        if (!valid(currentTicket)) {
            player.release();
            return;
        }
        system = player;
        configureSystemCallbacks(currentTicket, player);
        try {
            player.prepareAsync();
        } catch (IllegalStateException failure) {
            fail(reason(failure));
        }
    }

    private void configureSystemCallbacks(long currentTicket, MediaPlayer player) {
        if(silentTest())player.setVolume(0,0);
        player.setOnPreparedListener(active -> {
            if (valid(currentTicket)) prepared(active.getDuration(), "Android 系统解码直通 · DSP 关闭");
        });
        player.setOnCompletionListener(active -> {
            if (valid(currentTicket) && playing && wantPlayback && !advanceLinkedAlbum(active)) complete();
        });
        player.setOnSeekCompleteListener(active -> {
            if (valid(currentTicket)) {
                pendingSystemSeek = -1;
                checkpoint(false);
                publish();
            }
        });
        player.setOnErrorListener((active, what, extra) -> {
            if (valid(currentTicket)) fail(UiStrings.f("Android 系统播放器拒绝该格式或读取失败（%1$s/%2$s）", what, extra));
            return true;
        });
        if (Build.VERSION.SDK_INT >= 28) {
            player.addOnRoutingChangedListener(router -> {
                if (valid(currentTicket) && system == player && !diagnosticQueue) refreshAlbumSuccessor();
            }, main);
        }
    }

    private MusicLibrary.Track eligibleAlbumSuccessor() {
        if (region!=null) return null;
        MusicLibrary.Track current = current();
        if (system == null || !ready || current == null || index + 1 >= queue.size() || index < 0) return null;
        MusicLibrary.Track next = queue.get(index + 1);
        boolean alternateDecoder = current.isCueTrack() || next.isCueTrack() || nativeFormat(current)
                || nativeFormat(next) || !activeDecodePreference.isEmpty();
        QueueTransitionPolicy.Mode mode = diagnosticQueue ? diagnosticQueueTransition : QueueTransitionPolicy.mode(this);
        if (mode == null) mode = QueueTransitionPolicy.Mode.SAME_ALBUM;
        if (!QueueTransitionPolicy.allow(mode, transitionAlbum(current), transitionAlbum(next), true,
                !usbExclusiveRequested(), alternateDecoder, processing.requiresDsp() || beforeEqPreview != null,
                shuffle, repeat == REPEAT_ONE, pendingSystemSeek >= 0)) return null;
        FloatDecodePolicy.Route route = sharedDecodeRoute(true);
        return preferFloat(current, route) || preferFloat(next, route) ? null : next;
    }

    private static String transitionAlbum(MusicLibrary.Track track) {
        return track == null || !QueueTransitionPolicy.hasAlbumTag(track.album) ? "" : track.albumKey();
    }

    private boolean adaptiveEnabled() {
        return QueueTransitionPolicy.adaptive(this);
    }

    private MusicLibrary.Track adaptiveSuccessor() {
        if (!adaptiveEnabled() || shuffle || repeat == REPEAT_ONE || usbExclusiveRequested() || beforeEqPreview != null
                || processing.requiresDsp() || "bit_perfect".equals(processing.effects.optString("playbackMode"))
                || index < 0 || index + 1 >= queue.size()) return null;
        MusicLibrary.Track left = current(), right = queue.get(index + 1);
        if (!adaptivePcm(left) || !adaptivePcm(right) || left.uri.equals(right.uri)
                || QueueTransitionPolicy.sameAlbum(transitionAlbum(left), transitionAlbum(right))) return null;
        return right;
    }

    private static boolean adaptivePcm(MusicLibrary.Track track) {
        if (track == null || track.isCueTrack() || track.sourceDsdRate != 0) return false;
        String name = track.sourceName.toLowerCase(Locale.ROOT);
        return name.endsWith(".wav") || name.endsWith(".flac")
                || "audio/wav".equalsIgnoreCase(track.mimeType) || "audio/flac".equalsIgnoreCase(track.mimeType);
    }

    private static boolean sameAdaptiveTrack(MusicLibrary.Track left, MusicLibrary.Track right) {
        return left != null && right != null && left.id.equals(right.id) && left.uri.equals(right.uri);
    }

    private void refreshAdaptiveBoundary() {
        if (!adaptiveEnabled() || adaptiveTarget != null && !sameAdaptiveTrack(adaptiveTarget, adaptiveSuccessor()))
            clearAdaptiveBoundary();
    }

    private void scheduleAdaptiveBoundary() {
        if (adaptiveTarget != null || local == null || destroyed) return;
        MusicLibrary.Track track = current(), successor = adaptiveSuccessor();
        if (successor == null) return;
        long currentTicket = ticket;
        adaptiveTarget = successor;
        edgeJob = edgeWorker.submit(() -> {
            AdaptiveBoundary boundary = AdaptiveBoundary.inspect(this, local, track, successor);
            if (boundary == null || Thread.currentThread().isInterrupted()) return;
            main.post(() -> {
                if (!valid(currentTicket) || !sameAdaptiveTrack(current(), boundary.left)
                        || !sameAdaptiveTrack(adaptiveTarget, boundary.right)
                        || !sameAdaptiveTrack(adaptiveSuccessor(), boundary.right)) return;
                adaptiveBoundary = boundary;
                if (adaptivePcmSink()) pcm.adaptiveFadeOut(stream.wave.rate, boundary.outMs);
            });
        });
    }

    private boolean adaptivePcmSink() {
        return adaptiveEnabled() && pcm != null && stream != null && !usbExclusiveRequested()
                && !processing.requiresDsp() && !"bit_perfect".equals(processing.effects.optString("playbackMode"))
                && adaptivePcm(current()) && stream.wave.rate == stream.sourceRate && !stream.wave.floating
                && (stream.wave.bits == 16 || stream.wave.bits == 24) && stream.wave.frames == stream.sourceFrames;
    }

    private void clearAdaptiveBoundary() {
        if (edgeJob != null) edgeJob.cancel(true);
        edgeJob = null;
        adaptiveTarget = null;
        adaptiveBoundary = null;
        adaptiveTransition = "";
        adaptiveIncomingMs = 0;
        if (pcm != null) pcm.clearAdaptiveFades();
    }


    void setDiagnosticQueueTransition(QueueTransitionPolicy.Mode mode) {
        if (!diagnosticQueue) throw new IllegalStateException(UiStrings.t("诊断播放未启用"));
        diagnosticQueueTransition = mode;
        refreshAlbumSuccessor();
    }

    private boolean sameAlbumTrack(MusicLibrary.Track next) {
        return next != null && albumSuccessor != null && next.id.equals(albumSuccessor.id)
                && next.uri.equals(albumSuccessor.uri);
    }

    private void refreshAlbumSuccessor() {
        MusicLibrary.Track target = eligibleAlbumSuccessor();
        if (sameAlbumTrack(target)) return;
        if (albumSuccessor != null) clearAlbumSuccessor();
        if (target == null || !playing) return;

        albumSuccessor = target;
        int generation = ++albumGeneration;
        prepareWorker.submit(() -> {
            MediaPlayer player = new MediaPlayer();
            try {
                player.setAudioAttributes(ATTRIBUTES);
                player.setDataSource(this, target.uri);
            } catch (Exception unavailable) {
                player.release();
                return;
            }
            main.post(() -> {
                if (destroyed || generation != albumGeneration) { player.release(); return; }
                albumNext = player;
                player.setOnErrorListener((failed, what, extra) -> {
                    if (failed == albumNext) discardAlbumPlayer();
                    return true;
                });
                player.setOnPreparedListener(prepared -> {
                    if (prepared != albumNext || !sameAlbumTrack(eligibleAlbumSuccessor())) return;
                    try {
                        system.setNextMediaPlayer(prepared);
                        albumLinked = true;
                    } catch (RuntimeException cannotLink) {
                        discardAlbumPlayer();
                    }
                });
                try { player.prepareAsync(); }
                catch (RuntimeException badSource) { discardAlbumPlayer(); }
            });
        });
    }

    private boolean advanceLinkedAlbum(MediaPlayer previous) {
        if (previous != system || !playing || !wantPlayback || !albumLinked || albumNext == null
                || !sameAlbumTrack(eligibleAlbumSuccessor())) return false;
        MediaPlayer successor = albumNext;
        try {
            if (!successor.isPlaying()) return false;
        } catch (IllegalStateException unavailable) { return false; }
        boolean withinAlbum = QueueTransitionPolicy.sameAlbum(transitionAlbum(current()), transitionAlbum(albumSuccessor));
        handoffRevision++;
        rememberPlayed();
        albumNext = null;
        albumSuccessor = null;
        albumLinked = false;
        albumGeneration++;
        system = successor;
        configureSystemCallbacks(++ticket, successor);
        previous.release();
        index++;
        MusicLibrary.Track selected = current();
        activePreset = processing.requestedPreset();
        activeRate = processing.destination(selected.sampleRate);
        duration = successor.getDuration();
        stagedPosition = 0;
        pendingSystemSeek = -1;
        activeDecodePreference = "";
        recorded = false;
        systemRoute = RoutedAudioDevice.UNKNOWN;
        evidence = withinAlbum ? "Android 系统解码直通 · 连续专辑自动衔接"
                : "Android 系统解码直通 · 顺序播放自动衔接";
        message = "正在播放";
        checkpoint(false);
        publish();
        return true;
    }

    private void discardAlbumPlayer() {
        if (albumNext == null) return;
        if (albumLinked && system != null) {
            try { system.setNextMediaPlayer(null); }
            catch (IllegalStateException ignored) {}
        }
        albumLinked = false;
        albumNext.release();
        albumNext = null;
    }

    private void clearAlbumSuccessor() {
        albumGeneration++;
        albumSuccessor = null;
        discardAlbumPlayer();
    }

    private void prepared(long length, String facts) {
        ready = true;
        preparing = false;
        if (length > 0) duration = length;
        evidence = "preferred_system_fallback".equals(activeDecodePreference)
                ? "优先浮点请求未获可用输出 · 已回退 Android 系统播放器" : facts;
        if (stagedPosition > 0) {
            if (pcm != null && cueTimeline != null) pcm.seekCueFrame(cueTimeline.frameForPosition(index, stagedPosition));
            else if (pcm != null) pcm.seekTo(stagedPosition);
            else seekTo(stagedPosition);
        }
        if (wantPlayback) resume();
        else {
            message = "已准备，可继续播放";
            publish();
        }
    }

    public void playPause() {
        if (phoneCastController != null) phoneCastController.setPhoneCastPaused(phoneCastState.phase != MobileRtaNet.Phase.PAUSED);
        else if (playing || (preparing && wantPlayback)) pause();
        else resume();
    }

    private void resume() {
        if (current() == null || destroyed || playing || usbVolumeBusy) return;
        handoffRevision++;
        if (!ready && !preparing) {
            begin(index, true, stagedPosition);
            return;
        }
        wantPlayback = true;
        if (preparing) {
            if (stream != null) stream.setHintPlaying(true);
            message = stream != null && stream.dsdMultiple != 0 ? dsdPreparationMessage(stream)
                    : processing.dsd != 0 ? "DSD" + processing.dsd + " 正在打开音源 · 可取消"
                    : "正在准备 " + current().title + "…";
            publish();
            return;
        }
        if (!focused) focused = audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!focused) {
            wantPlayback = false;
            message = "等待音频焦点";
            error = "系统当前未授予音频焦点。";
            publish();
            return;
        }
        try {
            if (pcm != null) pcm.setPlaying(true);
            if (system != null) system.start();
            playing = true;
            resumeOnFocus = false;
            message = "正在播放";
            error = "";
            publish();
        } catch (IllegalStateException failure) {
            fail(reason(failure));
        }
    }

    private void pause() {
        resumeOnFocus = false;
        pauseOutput("已暂停");
        abandonFocus();
    }

    private void pauseOutput(String reason) {
        if (current() == null || (!playing && !preparing)) return;
        handoffRevision++;
        if (albumLinked && system != null) advanceLinkedAlbum(system);
        clearAlbumSuccessor();
        wantPlayback = false;
        if (stream != null) stream.setHintPlaying(false);
        try {
            if (playing && pcm != null) pcm.setPlaying(false);
            if (playing && system != null) system.pause();
        } catch (IllegalStateException ignored) {
            // A completion or routing error may have reached Android before this control.
        }
        playing = false;
        message = reason;
        checkpoint(false);
        publish();
    }

    public void previous() {
        updateCueEntry();
        if (position() > 3000) seekTo(0);
        else advance(-1, false);
    }

    public void next() {
        updateCueEntry();
        advance(1, false);
    }

    public void seekTo(long position) {
        clearAdaptiveBoundary();
        if (current() == null) return;
        handoffRevision++;
        updateCueEntry();
        long chosen = Math.max(0, duration > 0 ? Math.min(duration, position) : position);
        if (region!=null) chosen=Math.max(region.start(),Math.min(region.end()-1,chosen));
        if (cueTimeline != null && stream != null) {
            long frame = cueTimeline.frameForPosition(index, chosen);
            if (frame < stream.startFrame() || (stream.streamingDsd ? stream.alreadyReclaimed(frame)
                    : frame >= stream.renderedUntilFrame())) {
                replanCue(chosen);
                return;
            }
            stagedPosition = chosen;
            if (pcm != null) pcm.seekCueFrame(frame);
            checkpoint(false, chosen);
            publish();
            return;
        }
        if (stream != null) {
            long frame = chosen * stream.wave.rate / 1000;
            if (stream.streamingDsd) {
                // Only reclaimed frames require replaying the stateful modulator from the source.
                // A forward seek advances the consumer so this producer can reach the new position.
                if (stream.alreadyReclaimed(frame) || stream.networkDsdPcm && frame > stream.renderedUntilFrame()) {
                    begin(index, playing || (preparing && wantPlayback), chosen);
                    return;
                }
            } else {
                boolean outside = frame < stream.startFrame() || frame > stream.renderedUntilFrame();
                boolean fast = stream.fastSeekEligible()
                        || (stream.frames == 0 && LocalAudio.canSeekWithoutHistory(processing.effects, processing.dsd));
                if (outside && (frame < stream.startFrame() || fast) && (ready || preparing)) {
                    begin(index, playing || (preparing && wantPlayback), chosen);
                    return;
                }
            }
        }
        stagedPosition = chosen;
        if (pcm != null && ready) pcm.seekTo(chosen);
        if (system != null && ready) {
            try {
                clearAlbumSuccessor();
                pendingSystemSeek = chosen;
                system.seekTo(chosen, MediaPlayer.SEEK_CLOSEST);
            } catch (IllegalStateException failure) {
                fail(reason(failure));
                return;
            }
        }
        checkpoint(false, chosen);
        publish();
    }

    public void stop() {
        discardEqPreview();
        clearOutput();
        abandonFocus();
        message = current() == null ? "" : "已停止";
        endForeground();
        checkpoint(false);
        publish();
    }

    public void setShuffle(boolean enabled) {
        if (shuffle == enabled) return;
        updateCueEntry();
        if (enabled) clearAlbumSuccessor();
        shuffle = enabled;
        rebuildShuffle();
        if (enabled && cuePlanNeedsUpdate()) {
            long at = position();
            checkpoint(true, at);
            replanCue(at);
            return;
        }
        checkpoint(true);
        publish();
    }

    public void setRepeat(int mode) {
        if (mode < REPEAT_OFF || mode > REPEAT_ONE) throw new IllegalArgumentException(UiStrings.t("无效的循环模式"));
        updateCueEntry();
        if (mode == REPEAT_ONE) clearAlbumSuccessor();
        repeat = mode;
        if (mode == REPEAT_ONE && cuePlanNeedsUpdate()) { replanCue(position()); return; }
        checkpoint(false);
        publish();
    }

    private void rebuildShuffle() {
        shuffled.clear();
        if (!shuffle || index < 0) return;
        for (int i = 0; i < queue.size(); i++) if (i != index) shuffled.add(i);
        Collections.shuffle(shuffled);
        shuffled.add(0, index);
    }

    private void complete() {
        if (region!=null && current()!=null && region.track().equals(current().id) && region.start()<duration) {
            begin(index,playing || wantPlayback,region.start());
            return;
        }
        rememberCompletedOutput();
        if ((stream != null && stream.streamingDsd)
                || ((diagnosticUsbPayload || diagnosticCaptureCompletion) && (stream != null || pcm != null))) {
            lastStreamFacts = state().processingFacts;
        }
        discardEqPreview();
        rememberPlayed();
        advance(1, true);
    }

    private void rememberCompletedOutput() {
        if (pcm == null) return;
        if (usbExclusiveRequested()) {
            try {
                VerifiedOutputFormats.Format format = VerifiedOutputFormats.usb(new JSONObject(pcm.usbStats()), pcm.usbUnderruns());
                if (diagnosticQueue) diagnosticCompletedFormat = format;
                else if (format != null)
                    VerifiedOutputFormats.remember(this, FloatDecodePolicy.usbProfile(this, usbExclusiveDevice()), format);
            } catch (JSONException unavailable) { /* No complete endpoint evidence. */ }
            return;
        }
        VerifiedOutputFormats.Format format = pcm.completedSharedFormat();
        if (diagnosticQueue) diagnosticCompletedFormat = format;
        else if (format != null)
            VerifiedOutputFormats.remember(this, FloatDecodePolicy.output(this, pcm.route().device), format);
    }

    VerifiedOutputFormats.Format diagnosticCompletedFormat() {
        if (!diagnosticQueue) throw new IllegalStateException(UiStrings.t("诊断播放未启用"));
        return diagnosticCompletedFormat;
    }

    int phoneCastNextIndex(int direction, boolean natural) {
        if (index < 0 || queue.isEmpty()) return -1;
        if (natural && repeat == REPEAT_ONE) return index;
        int at = shuffle ? shuffled.indexOf(index) : index;
        int candidate = at + direction;
        if (candidate < 0 || candidate >= queue.size()) {
            if (repeat != REPEAT_ALL) return -1;
            candidate = Math.floorMod(candidate, queue.size());
        }
        return shuffle ? shuffled.get(candidate) : candidate;
    }

    private void advance(int direction, boolean natural) {
        if (index < 0 || queue.isEmpty()) return;
        int selected = phoneCastNextIndex(direction, natural);
        if (selected < 0) {
            if (natural) stop();
            else if (direction < 0) seekTo(0);
            return;
        }
        if (natural && repeat == REPEAT_ONE) {
            begin(selected);
            return;
        }
        AdaptiveBoundary boundary = adaptiveBoundary;
        if (natural && boundary != null && (boundary.outMs > 0 || boundary.inMs > 0)
                && sameAdaptiveTrack(boundary.right, adaptiveSuccessor())
                && sameAdaptiveTrack(boundary.right, queue.get(selected))
                && (boundary.outMs == 0 || pcm != null && pcm.fadeOutWritten()))
            begin(selected, true, 0, -1, 0, 0, boundary);
        else begin(selected);
    }

    private boolean isPaused() {
        return current() != null && !playing && (restoredPause || ready && (!preparing || !wantPlayback));
    }

    private MusicLibrary.Track current() {
        return index < 0 || index >= queue.size() ? null : queue.get(index);
    }

    private boolean valid(long currentTicket) { return !destroyed && ticket == currentTicket; }

    private void clearOutput() {
        handoffRevision++;
        keepCpuForOutput = false;
        updatePlaybackWakeLock();
        clearAlbumSuccessor();
        ++ticket;
        if (job != null) job.cancel(true);
        job = null;
        if (pcm != null) pcm.close();
        clearAdaptiveBoundary();
        pcm = null;
        stream = null;
        cueTimeline = null;
        cueSequence = Collections.emptyList();
        processedCueDurationMs = -1;
        activePlatformSource = "";
        activePlatformEncoding = "";
        activeCompressedDecoder = "";
        activeDecodePreference = "";
        activeMonitorRate = activeDsd = 0;
        sharedRecoveryRoute = -1;
        sharedRecoveryFrom = sharedRecoveryRate = 0;
        sharedRecoveryDetail = "";
        sourceRenderStartedAt = sourceRenderElapsedMs = 0;
        waiting = false;
        sinkEncoding = "";
        if (system != null) system.release();
        system = null;
        ready = playing = preparing = wantPlayback = recorded = resumeOnFocus = restoredPause = false;
        pendingSystemSeek = -1;
        stagedPosition = 0;
        duration = current() == null ? 0 : current().durationMs;
        error = evidence = "";
        systemRoute = RoutedAudioDevice.UNKNOWN;
        activePreset = "";
        activeRate = 0;
        previousDeviceId = -1;
    }

    private void fail(String problem) {
        if (stream != null && stream.extendedRawDsdStartup()) lastStreamFacts = state().processingFacts;
        clearOutput();
        abandonFocus();
        error = problem;
        message = "播放失败";
        endForeground();
        publish();
    }

    private void routeLost() {
        if (!playing && !preparing && !resumeOnFocus) return;
        resumeOnFocus = false;
        String detached = "耳机或外接音频设备已断开，播放已暂停。";
        if (playing || preparing) pauseOutput(detached);
        else {
            message = detached;
            publish();
        }
        abandonFocus();
    }

    private void focusChanged(int change) {
        if (destroyed) return;
        switch (change) {
            case AudioManager.AUDIOFOCUS_GAIN:
                focused = true;
                if (resumeOnFocus) resume();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                // A duckable system sound can use Android output without
                // restarting a verified, digitally unchanged exclusive session.
                if (playing && pcm != null && pcm.usbOpen()
                        && (pcm.usbDsdRate() > 0 || state().processingFacts.usbPcmDigitalUnity)) break;
                // Shared audio still follows the requested pause-when-ducked policy.
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                focused = false;
                resumeOnFocus = playing;
                pauseOutput("其他应用正在使用音频");
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                resumeOnFocus = false;
                pauseOutput("已失去音频焦点");
                abandonFocus();
                break;
        }
    }

    private void abandonFocus() {
        focused = false;
        audio.abandonAudioFocusRequest(focusRequest);
    }

    long position() {
        if (pcm != null && ready) return cueTimeline == null ?
                (processedCueDurationMs >= 0 ? Math.min(pcm.positionMs(), processedCueDurationMs) : pcm.positionMs())
                : cueTimeline.relativeMs(index, pcm.monitorFrame());
        if (system != null && ready) {
            if (pendingSystemSeek >= 0) return pendingSystemSeek;
            try {
                return system.getCurrentPosition();
            } catch (IllegalStateException ignored) {
                return stagedPosition;
            }
        }
        return stagedPosition;
    }

    private void restore() {
        try {
            restoreFrom(library.restoration());
        } catch (RuntimeException | JSONException failure) {
            Log.w("RLPlayer", "Unable to restore playback", failure);
        }
    }

    void restoreFrom(MusicLibrary.PlaybackCheckpoint saved) throws JSONException {
        if (saved == null) return;
        JSONObject effects = new JSONObject(saved.effects);
        int level = effects.optInt("dsdMultiple");
        Processing options = new Processing(saved.preset, saved.multiplier, saved.absoluteRate,
                level == 0 ? effects : StudioBank.compatibleDsdEffects(effects, level));
        queue = Collections.unmodifiableList(saved.tracks);
        index = saved.selected;
        repeat = saved.repeat;
        shuffle = saved.shuffle;
        shuffled.clear();
        shuffled.addAll(saved.order);
        processing = options;
        MusicLibrary.Track track = current();
        if (track == null) {
            duration = 0;
            stagedPosition = 0;
            restoredPause = false;
            activeRate = activeDsd = 0;
            activePreset = message = "";
            publish();
            return;
        }
        duration = track.durationMs;
        stagedPosition = Math.max(0, saved.position);
        activePreset = processing.requestedPreset();
        activeRate = processing.destination(track.sampleRate);
        activeDsd = processing.dsd;
        if (activeDsd != 0 && track.sampleRate > 0) {
            activeRate = (track.sampleRate % 48000 == 0 ? 48000 : 44100) * activeDsd;
        }
        restoredPause = true;
        message = "已恢复上次播放位置";
        publish();
    }

    MusicLibrary.PlaybackCheckpoint beforeReceive() {
        endEqPreview();
        checkpoint(true);
        var saved=new MusicLibrary.PlaybackCheckpoint(queue,new ArrayList<>(shuffled),index,position(),repeat,shuffle,
                processing.multiplier,processing.absolute,processing.preset,processing.effects.toString());
        repeat=REPEAT_OFF;shuffle=false;
        return saved;
    }

    void beginDiagnosticQueue() {
        if (diagnosticQueue) return;
        diagnosticUsbSelection = usbSelection;
        diagnosticUsbGain = usbGain;
        diagnosticUsbDigitalGain = usbDigitalGain;
        diagnosticUsbVolumeMode = usbVolumeMode;
        diagnosticUsbNativeDsd = usbNativeDsd;
        diagnosticQueue = true;
        skipTeardownCheckpoint = true;
        usbSelection = null;
        usbDigitalGain = usbGain = USB_DEFAULT_GAIN;
        usbVolumeMode = "digital";
        usbDop = null;
        usbNativeDsd = false;
    }

    void finishDiagnosticQueue(MusicLibrary.PlaybackCheckpoint original) {
        diagnosticUsbPayload = false;
        diagnosticUsbLeftHz = diagnosticUsbRightHz = 0;
        diagnosticDsdPrerollOverride = null;
        diagnosticDspHintsDisabled = false;
        diagnosticForcePcm16Endpoint = false;
        diagnosticCaptureCompletion = false;
        try {
            stop();
            restoreFrom(original);
        } catch (JSONException malformed) {
            throw new IllegalArgumentException("Invalid saved playback snapshot", malformed);
        } finally {
            usbSelection = diagnosticUsbSelection;
            usbGain = diagnosticUsbGain;
            usbDigitalGain = diagnosticUsbDigitalGain;
            usbVolumeMode = diagnosticUsbVolumeMode;
            usbNativeDsd = diagnosticUsbNativeDsd && usbNativeDsdAvailable();
            diagnosticUsbSelection = null;
            diagnosticPreferFloat = false;
            diagnosticSlowSharedClock = false;
            diagnosticCompletedFormat = null;
            diagnosticQueueTransition = null;
            diagnosticMediaLyrics = false;
            playbackLyrics.setDiagnosticCard(null);
            diagnosticQueue = false;
            publish();
        }
    }

    private void checkpoint(boolean structure) { checkpoint(structure, position()); }

    private void checkpoint(boolean structure, long position) {
        if (library == null || diagnosticQueue) return;
        // PC library tracks are transient and do not exist in the local catalog.
        if (queue.stream().anyMatch(track -> RemoteLibraryAudio.owns(track.uri) || track.id.startsWith("lan:"))) return;
        skipTeardownCheckpoint = false;
        lastCheckpoint = SystemClock.elapsedRealtime();
        try {
            Processing saved = beforeEqPreview == null ? processing : beforeEqPreview;
            library.savePlayback(new MusicLibrary.PlaybackCheckpoint(queue, shuffled, index, position, repeat, shuffle,
                    saved.multiplier, saved.absolute, saved.preset, saved.effects.toString()), structure);
        } catch (RuntimeException failure) {
            Log.w("RLPlayer", "Unable to save playback", failure);
        }
    }

    private void rememberPlayed() {
        if (!diagnosticQueue && !recorded && current() != null && !current().id.startsWith("lan:") && !RemoteLibraryAudio.owns(current().uri)
                && position() > 0) {
            recorded = true;
            try {
                library.recordPlayback(current().id);
            } catch (RuntimeException failure) {
                Log.w("RLPlayer", "Unable to save recent track", failure);
            }
        }
    }

    private String route() {
        RoutedAudioDevice routed = RoutedAudioDevice.UNKNOWN;
        if (pcm != null) {
            if (!pcm.usbRoute().isEmpty()) return pcm.usbRoute();
            routed = pcm.route();
        } else if (system != null && ready && Build.VERSION.SDK_INT >= 28) {
            try {
                routed = RoutedAudioDevice.update(systemRoute, system.getRoutedDevice());
            } catch (IllegalStateException ignored) {
                // MediaPlayer may report its route slightly after playback begins.
            }
            systemRoute = routed;
        }
        if (routed.id >= 0) previousDeviceId = routed.id;
        return routed.label();
    }

    private void prepareForeground() {
        if (foreground) return;
        try {
            serviceStopped = false;
            startForegroundService(intent(this));
            mediaSession.setActive(true);
            startForeground(NOTIFICATION, notification());
            foreground = true;
        } catch (RuntimeException failure) {
            fail(UiStrings.f("无法启动后台播放。%1$s", reason(failure)));
        }
    }

    private void endForeground() {
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
        updatePlaybackWakeLock();
        serviceStopped = true;
        mediaSession.setActive(false);
        stopSelf();
    }

    private PendingIntent openApp() {
        Intent intent = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent control(String action, int id) {
        return PendingIntent.getService(this, id, intent(this).setAction(ACTION + action),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private final Runnable playbackLanguageChanged = () -> main.post(this::updatePlaybackNotificationLanguage);

    private void updatePlaybackNotificationLanguage() {
        if (destroyed || notifications == null) return;
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL,
                UiStrings.t("RLPlayer 播放控制"), NotificationManager.IMPORTANCE_LOW));
        if (foreground && mediaSession != null) notifications.notify(NOTIFICATION, notification());
        if (playbackLyrics != null) playbackLyrics.languageChanged();
    }

    private Notification notification() {
        MusicLibrary.Track track = current();
        MobileRtaNet.State cast = phoneCastState;
        if (cast != null && cast.track != null) track = cast.track;
        boolean active = cast == null ? playing || (preparing && wantPlayback) : cast.phase != MobileRtaNet.Phase.PAUSED;
        android.os.Bundle identity = new android.os.Bundle();
        if (track != null) identity.putString(NOTIFICATION_TRACK_ID, track.id);
        String lyric = mediaLyric(track);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
                .addExtras(identity)
                .setContentTitle(track == null ? "RLPlayer" : track.title)
                .setContentText(cast != null ? "RLNet" : !lyric.isEmpty() ? lyric : track == null || track.displayArtist().isEmpty()
                        ? UiStrings.t(message) : track.displayArtist())
                .setLargeIcon(sessionCover)
                .setContentIntent(openApp()).setOnlyAlertOnce(true).setOngoing(active)
                .setStyle(new Notification.MediaStyle().setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_previous, UiStrings.t("上一首"), control("PREVIOUS", 1)).build())
                .addAction(new Notification.Action.Builder(active ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        active ? UiStrings.t("暂停") : UiStrings.t("继续"), control("TOGGLE", 2)).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_next, UiStrings.t("下一首"), control("NEXT", 3)).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, UiStrings.t("停止"), control("STOP", 4)).build())
                .setDeleteIntent(control("STOP", 4)).build();
    }

    boolean holdsPlaybackWakeLock() {
        return playbackWakeLock != null && playbackWakeLock.isHeld();
    }

    void refreshWakeLock() {
        updatePlaybackWakeLock();
    }

    @android.annotation.SuppressLint("WakelockTimeout")
    private void updatePlaybackWakeLock() {
        if (playbackWakeLock == null) return;
        boolean forceKeep = BatteryAndControls.isKeepAliveWakeLock(this);
        boolean needed = !destroyed && foreground && (keepCpuForOutput || forceKeep) && current() != null
                && (playing || preparing && wantPlayback);
        if (needed && !playbackWakeLock.isHeld()) playbackWakeLock.acquire();
        else if (!needed && playbackWakeLock.isHeld()) playbackWakeLock.release();
    }

    private void publish() {
        if (region!=null && (current()==null || !region.track().equals(current().id))) region=null;
        scheduleLoop();
        updatePlaybackWakeLock();
        if (destroyed) return;
        refreshAdaptiveBoundary();
        refreshAlbumSuccessor();
        publishingPlayback = true;
        try { updatePlaybackLyrics(); }
        finally { publishingPlayback = false; }
        MusicLibrary.Track track = current();
        updateSessionCover(track);
        List<MediaSession.QueueItem> window = new ArrayList<>();
        for (int i = Math.max(0, index - 8); i < Math.min(queue.size(), index + 9); i++) {
            MusicLibrary.Track item = queue.get(i);
            MediaDescription description = new MediaDescription.Builder().setMediaId(item.id)
                    .setTitle(item.title).setSubtitle(item.artist).build();
            window.add(new MediaSession.QueueItem(description, i));
        }
        mediaSession.setQueue(window);
        publishMediaState();
        updateListeners();
    }

    private void publishMediaState() {
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_STOP | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM;
        int state = !error.isEmpty() ? PlaybackState.STATE_ERROR : playing && waiting ? PlaybackState.STATE_BUFFERING
                : playing ? PlaybackState.STATE_PLAYING
                : isPaused() ? PlaybackState.STATE_PAUSED
                : preparing && wantPlayback ? PlaybackState.STATE_BUFFERING
                : PlaybackState.STATE_STOPPED;
        MobileRtaNet.State cast = phoneCastState;
        if (cast != null) {
            if (cast.phase == MobileRtaNet.Phase.PAUSED) state = PlaybackState.STATE_PAUSED;
            else if (cast.phase == MobileRtaNet.Phase.STARTING) state = PlaybackState.STATE_BUFFERING;
            else state = PlaybackState.STATE_PLAYING;
        }
        float speed = cast == null ? playing && !waiting ? 1 : 0 : state == PlaybackState.STATE_PLAYING ? 1 : 0;
        PlaybackState.Builder stateBuilder = new PlaybackState.Builder().setActions(actions)
                .setState(state, cast == null ? position() : cast.positionMs(), speed).setActiveQueueItemId(index < 0 ? -1 : index);
        if (cast == null && !error.isEmpty()) stateBuilder.setErrorMessage(error);
        mediaSession.setPlaybackState(stateBuilder.build());
        if (foreground) startForeground(NOTIFICATION, notification());
        scheduleTick();
    }

    private void updateSessionCover(MusicLibrary.Track track) {
        Uri uri = track == null ? null : MetadataRepository.get(this).cover(track);
        if (!java.util.Objects.equals(sessionCoverUri, uri)) {
            long revision = ++coverGeneration;
            if (coverJob != null) coverJob.cancel(true);
            sessionCoverUri = uri;
            sessionCover = null;
            if (uri != null) {
                coverJob = coverWorker.submit(() -> {
                    Bitmap image = CoverBitmap.read(getContentResolver(), uri, 512);
                    main.post(() -> {
                        if (destroyed || revision != coverGeneration) return;
                        sessionCover = image;
                        publishSessionMetadata(current());
                        if (foreground) notifications.notify(NOTIFICATION, notification());
                    });
                });
            }
        }
        publishSessionMetadata(track);
    }

    private String mediaLyric(MusicLibrary.Track track) {
        return track != null && track.id.equals(mediaLyricId) ? mediaLyricLine : "";
    }

    private void updateMediaLyrics(String trackId, String line) {
        mediaLyricId = trackId;
        mediaLyricLine = line;
        if (!foreground || destroyed || publishingPlayback) return;
        publishSessionMetadata(current());
        notifications.notify(NOTIFICATION, notification());
    }

    void setDiagnosticMediaLyrics(boolean enabled) {
        if (!diagnosticQueue) throw new IllegalStateException(UiStrings.t("诊断播放未启用"));
        diagnosticMediaLyrics = enabled;
        playbackLyrics.setDiagnosticCard(enabled);
        updateListeners();
    }

    private void publishSessionMetadata(MusicLibrary.Track track) {
        if (track == null) {
            mediaSession.setMetadata(null);
            return;
        }
        MediaMetadata.Builder metadata = new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_MEDIA_ID, track.id)
                .putString(MediaMetadata.METADATA_KEY_TITLE, track.title).putString(MediaMetadata.METADATA_KEY_ARTIST, track.displayArtist())
                .putString(MediaMetadata.METADATA_KEY_ALBUM, track.displayAlbum()).putLong(MediaMetadata.METADATA_KEY_DURATION, duration);
        String lyric = mediaLyric(track);
        if (!lyric.isEmpty()) {
            metadata.putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, track.title);
            metadata.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, lyric);
        }
        if (sessionCover != null) metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, sessionCover);
        mediaSession.setMetadata(metadata.build());
    }

    private void rememberActiveSharedOutput() {
        AudioDeviceInfo device = null;
        if (playing && !diagnosticQueue && !usbExclusiveRequested()) {
            device = pcm == null ? systemRoute.device : pcm.route().device;
        }
        if (device == rememberedSharedOutput) return;
        rememberedSharedOutput = device;
        if (device != null) FloatDecodePolicy.rememberReported(this, device);
    }

    private void scheduleTick() {
        if (tickScheduled || (!playing && !preparing && (stream == null || stream.done))) return;
        tickScheduled = true;
        main.postDelayed(() -> {
            tickScheduled = false;
            if (!playing && !preparing && (stream == null || stream.done)) return;
            if (preparing && stream != null && stream.dsdMultiple != 0 && wantPlayback) {
                message = dsdPreparationMessage(stream);
            }
            route();
            if (checkSharedClockRecovery()) return;
            rememberActiveSharedOutput();
            if (playing) {
                rememberPlayed();
                if (SystemClock.elapsedRealtime() - lastCheckpoint >= 1000) checkpoint(false);
            }
            updateListeners();
            scheduleTick();
        }, 350);
    }

    private boolean checkSharedClockRecovery() {
        if (!playing || waiting || pcm == null || stream == null || activeDsd != 0 || usbExclusiveRequested()
                || cueTimeline != null || !processing.requiresDsp()) return false;
        RoutedAudioDevice route = pcm.route();
        if (route.device == null) return false;
        if (sharedRecoveryRate != 0 && route.id != sharedRecoveryRoute) {
            begin(index, true, position());
            return true;
        }
        boolean injected = diagnosticQueue && diagnosticSlowSharedClock;
        if (!injected && sharedRecoveryRate == 0
                && !FloatDecodePolicy.USB.equals(FloatDecodePolicy.category(route.device.getType()))) return false;
        SharedOutputClock.Snapshot clock = pcm.sharedOutputClock(activeMonitorRate);
        if (injected && sharedRecoveryRate == 0 && position() >= 700) {
            diagnosticSlowSharedClock = false;
            clock = new SharedOutputClock.Snapshot(SharedOutputClock.Status.SLOW, activeMonitorRate, route.id, 0,
                    activeMonitorRate * .425, activeMonitorRate * .425, activeMonitorRate / 10,
                    SystemClock.elapsedRealtime());
        }
        if (sharedRecoveryRate != 0 && clock != null && clock.status == SharedOutputClock.Status.NORMAL) {
            sharedRecoveryDetail = "Android 共享监听已从 " + MainActivity.rate(sharedRecoveryFrom) + " 切到 "
                    + MainActivity.rate(activeMonitorRate) + "，播放时钟已恢复，DSP 采样率不变";
            return false;
        }
        if (!SharedClockRecovery.verified(clock, route.id)) return false;
        long at = position();
        if (sharedRecoveryRate != 0) {
            pauseAfterSharedRecovery(at, "Android 共享监听切换后仍然慢放，已暂停并保留位置");
            return true;
        }
        int fallback = SharedClockRecovery.baseRate(stream.sourceRate, activeMonitorRate);
        if (fallback == 0 || activeRate < activeMonitorRate || activeRate % fallback != 0) return false;
        boolean alreadyRecorded = recorded;
        begin(index, true, at, route.id, activeMonitorRate, fallback);
        recorded = alreadyRecorded;
        return true;
    }

    private void pauseAfterSharedRecovery(long at, String detail) {
        clearOutput();
        abandonFocus();
        stagedPosition = at;
        restoredPause = current() != null;
        sharedRecoveryDetail = detail;
        message = detail;
        checkpoint(false, at);
        endForeground();
        publish();
    }

    void setDiagnosticSlowSharedClock() {
        if (!diagnosticQueue) throw new IllegalStateException(UiStrings.t("诊断播放未启用"));
        diagnosticSlowSharedClock = true;
    }

    void refreshLyricStyle() { if (playbackLyrics != null) playbackLyrics.languageChanged(); }

    void reloadPlaybackLyrics(String trackId) {
        if (playbackLyrics != null) playbackLyrics.reload(trackId);
    }

    private void updatePlaybackLyrics() {
        if (playbackLyrics != null) {
            boolean active = foreground && (!diagnosticQueue || diagnosticMediaLyrics);
            playbackLyrics.update(active ? current() : null, position(), active && playing && !waiting,
                    active && isPaused());
        }
    }

    private void updateListeners() {
        updatePlaybackLyrics();
        for (Runnable listener : listeners) listener.run();
    }

    @Override public void onDestroy() {
        if (!skipTeardownCheckpoint) checkpoint(false);
        destroyed = true;
        usbDop = null;
        if (phoneCastController != null) phoneCastController.stopPhoneCast();
        UiStrings.removeListener(playbackLanguageChanged);
        if (playbackLyrics != null) playbackLyrics.close();
        FloatDecodePolicy.preferences(this).unregisterOnSharedPreferenceChangeListener(floatPreferenceChanged);
        QueueTransitionPolicy.preferences(this).unregisterOnSharedPreferenceChangeListener(queueTransitionChanged);
        library.removeListener(libraryChanged);
        coverWorker.shutdownNow();
        clearOutput();
        abandonFocus();
        audio.unregisterAudioDeviceCallback(devices);
        unregisterReceiver(noisy);
        mediaSession.release();
        usbVolumeWorker.shutdownNow();
        prepareWorker.shutdownNow();
        edgeWorker.shutdownNow();
        super.onDestroy();
    }

    static boolean nativeFormat(MusicLibrary.Track track) {
        String mime = track.mimeType.toLowerCase(Locale.ROOT);
        String file = track.uri.toString().toLowerCase(Locale.ROOT);
        return track.sourceDsdRate > 0 || AudioMetadata.dsdName(file, mime)
                || mime.contains("flac") || mime.contains("wav") || mime.contains("wave")
                || file.endsWith(".wav") || file.endsWith(".wave") || file.endsWith(".flac");
    }

    private static String renderEvidence(LocalAudio.Rendered result, String platformSource, String preset) {
        int source = result.facts.optInt("inputRate", 0);
        int output = result.facts.optInt("targetRate", result.facts.optInt("outputRate", 0));
        int bits = result.facts.optInt("engineBits", result.facts.optInt("bits", 0));
        String rendered = !platformSource.isEmpty() ? platformSource
                : result.flacBits > 0 ? "FLAC " + result.flacBits + "-bit 无损解码" : "WAV PCM";
        int dsdRate = result.facts.optInt("sourceDsdRate", 0);
        if (dsdRate > 0) {
            int level = result.facts.optInt("sourceDsdLevel", 0);
            rendered = result.facts.optString("sourceFormat", "DSD").toUpperCase(Locale.ROOT)
                    + (level > 0 ? " DSD" + level : "")
                    + String.format(Locale.ROOT, " %.4f MHz 解码为 PCM", dsdRate / 1_000_000.0);
        }
        if (source > 0 && output > 0) rendered += " · " + source + " → " + output + " Hz";
        else if (output > 0) rendered += " · " + output + " Hz";
        if (bits > 0) rendered += " / " + bits + "-bit";
        if (source != output && !preset.isEmpty()) rendered += " · " + preset;
        int valid = result.facts.optInt("engineValidBits", result.facts.optInt("validBits", bits));
        if (valid > 0 && valid != bits) rendered += " · 有效 " + valid + " bit";
        double volume = result.facts.optDouble("appliedVolumeDb", 0);
        if (volume != 0) rendered += " · 增益 " + level(volume) + " dB";
        int eq = result.facts.optInt("eqBands", 0);
        if (eq > 0) rendered += " · PEQ " + eq + " 段";
        String crossfeed = result.facts.optString("crossfeed", "off");
        if (!"off".equals(crossfeed)) rendered += " · 交叉馈送 " + (result.facts.has("crossHz")
                ? result.facts.optDouble("crossHz") + " Hz / " + result.facts.optDouble("crossDb") + " dB" : crossfeed);
        if (result.facts.optDouble("loudBass", 0) > 0)
            rendered += " · 低频补偿 +" + result.facts.optDouble("loudBass") + " dB";
        if (result.facts.optInt("irTaps") > 0) rendered += " · 耳机响应 " + result.facts.optInt("irTaps") + " 点";
        if (result.facts.optLong("ispFrames") > 0)
            rendered += String.format(java.util.Locale.ROOT, " · 插值峰值 %.3f（%s）%+.1f dB",
                    result.facts.optDouble("ispPeak"), "full".equals(result.facts.optString("ispScan")) ? "全曲" : "前 10 秒",
                    result.facts.optDouble("ispTrim"));
        if (result.facts.optInt("cleanup") != 0)
            rendered += "insufficient".equals(result.facts.optString("cleanupState")) ? " · 降噪证据不足"
                    : result.facts.has("cleanupMaxDb") ? String.format(java.util.Locale.ROOT, " · 最大降噪 %.2f dB",
                            result.facts.optDouble("cleanupMaxDb")) : " · 降噪分析中";
        if (!result.facts.isNull("phaseMix")) rendered += " · 相位 " + level(result.facts.optDouble("phaseMix", 0));
        String shaper = result.facts.optString("shaper", "none");
        if (!"none".equals(shaper)) rendered += " · 整形 " + shaper;
        if (result.facts.optBoolean("clippingMeasured")) {
            rendered += " · 削波样本 " + result.facts.optLong("clippedSamples");
        }
        String filter = FilterFacts.describe(result.facts);
        if (!filter.isEmpty()) rendered += "\n" + filter;
        String backend = FilterFacts.backend(result.facts);
        if (!backend.isEmpty()) rendered += "\n" + backend;
        return rendered;
    }

    private static String level(double number) { return String.format(Locale.ROOT, "%.1f", number); }

    private static String reason(Exception failure) {
        String message = UiStrings.nativeError(failure.getMessage());
        return message == null || message.isEmpty() ? failure.getClass().getSimpleName()
                : message.substring(0, Math.min(message.length(), 240));
    }

    static final class Processing {
        final String preset;
        final int multiplier, absolute, dsd;
        final JSONObject effects;

        Processing(String preset, int multiplier, int absolute, JSONObject effects) {
            this.preset = preset == null ? "" : preset;
            this.multiplier = multiplier;
            this.absolute = absolute;
            try {
                this.effects = effects == null ? new JSONObject() : new JSONObject(effects.toString());
                new OutputPolicy(this.effects);
                dsd = this.effects.optInt("dsdMultiple", 0);
                if (dsd != 0 && (dsd < 64 || dsd > 1024 || (dsd & (dsd - 1)) != 0)) {
                    throw new IllegalArgumentException(UiStrings.t("DSD 试听倍率无效"));
                }
            } catch (JSONException failure) {
                throw new IllegalArgumentException(UiStrings.t("DSP 设置无效"), failure);
            }
        }

        int destination(int source) {
            if (absolute > 0) return absolute;
            int policy=OutputPolicy.target(effects,source);
            if(policy!=0)return policy<0?Integer.MAX_VALUE:policy;
            if (source < 1) return 0;
            return source > MAX_NATIVE_RATE / multiplier ? Integer.MAX_VALUE : source * multiplier;
        }

        Processing forDsdSource(int sourceLevel) {
            if (dsd == 0) return this;
            int target = LocalAudio.higherDsdLevel(sourceLevel, dsd);
            if (target == 0 || target == dsd) return this;
            try {
                JSONObject adjusted = new JSONObject(StudioBank.compatibleDsdEffects(effects, target).toString());
                return new Processing(preset, multiplier, absolute, adjusted.put("dsdMultiple", target));
            } catch (JSONException failure) {
                throw new IllegalStateException(failure);
            }
        }

        String requestedPreset() {
            return dsd == 0 ? preset : StudioBank.dsdPreset(effects);
        }

        String pcmPreset(int sourceRate, int targetRate) throws IOException {
            if(effects.has("clockRate"))return "";
            if (targetRate <= 0 || targetRate == sourceRate || !preset.isEmpty()) return preset;
            List<String> available = java.util.Arrays.asList(NativeDsp.supportedPresetNamesForRates(sourceRate, targetRate));
            if (available.isEmpty()) throw new IOException(UiStrings.t("该源采样率和升频倍率没有可用的滤波器"));
            return available.contains("poly-sinc-short-lp") ? "poly-sinc-short-lp" : available.get(0);
        }

        boolean requiresDsp() {
            return multiplier != 1 || absolute > 0 || dsd != 0 || StudioBank.requiresDsp(effects);
        }
    }
}

