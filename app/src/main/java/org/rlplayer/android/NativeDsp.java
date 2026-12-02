package org.rlplayer.android;

import java.io.IOException;

final class NativeDsp {
    static native String renderCuePcm(int input, int output, long first, long end, int rate, boolean flac,
                                      java.util.function.LongConsumer progress) throws java.io.IOException;

    static native String renderCuePcmBounded(int input, int output, long first, long end, int rate,
                                             boolean flac, java.util.function.LongConsumer progress) throws IOException;

    static { System.loadLibrary("rlplayer_dsp"); }

    static native long decodeMp3Float(int inputFd, long start, long length, int outputFd, int maxFrames,
                                      int rate, int channels, java.util.function.BooleanSupplier cancelled);

    private NativeDsp() {}

    static native String[] presetNames();
    static native String[] supportedPresetNames();
    static native String[] exactPresetNames();
    static native String[] supportedPresetNamesForRate(int outputRate);
    static native String[] exactPresetNamesForRate(int outputRate);
    static native String[] supportedPresetNamesForRates(int inputRate, int outputRate);
    static native String[] exactPresetNamesForRates(int inputRate, int outputRate);
    static native double[] supportedPhaseMixValues(int inputRate, int outputRate, String preset);
    static native String[] supportedPcmShapers(int validBits);
    static native String pcmFilterInfo(int inputRate, int outputRate, int channels, int inputBits, String preset, int taps)
            throws IOException;
    static native String renderWav(int inputFd, int outputFd, int outputRate, String preset)
            throws IOException;
    static native String renderWavAdvanced(int inputFd, int outputFd, int outputRate, String preset,
            double volumeDb, double headroomDb, String crossfeed, double[] bands, double phaseMix,
            int outputBits, int validBits, String shaper)
            throws IOException;
    static native String renderDsd64(int inputFd, int outputFd) throws IOException;
    static native String renderDsd(int inputFd, int outputFd, int multiple) throws IOException;
    static native String renderDsdWithPreset(int inputFd, int outputFd, int multiple, String preset) throws IOException;
    static native String transcodeDsd(int inputFd, int outputFd, int multiple, String modulator, String dither) throws IOException;
    static native String[] supportedSdmPresetNames();
    static native String[] supportedSdmPresetNamesForLevel(int multiple);
    static native String[] supportedSdmPresetNamesForSource(int rate, int multiple, int channels, int stages);
    static native String[] supportedSdmModulatorNames(int multiple);
    static native String sdmFilterInfo(int inputRate, int multiple, int channels, int bits, String preset) throws IOException;
    static native String sdmFilterInfoWithStages(int inputRate, int multiple, int channels, int bits,
            String preset, int twoStage) throws IOException;
    static native String measureFir(int in, int out, String preset, int taps, int stages,
            double mix, double atten, double transition) throws IOException;
    static native String pcmFilterInfoWithStages(int inputRate, int outputRate, int channels, int bits,
            String preset, int taps, int twoStage) throws IOException;
    static native int supportedDsdExportMask(int sourceRate, int channels);
    static native String openClProbe();
    static native String renderWavAdvancedWithTaps(int inputFd, int outputFd, int outputRate, String preset,
            double volumeDb, double headroomDb, String crossfeed, double[] bands, double phaseMix,
            int outputBits, int validBits, String shaper, int taps) throws IOException;
    static native String renderWavAdvancedWithBackend(int inputFd, int outputFd, int outputRate, String preset,
            double volumeDb, double headroomDb, String crossfeed, double[] bands, double phaseMix,
            int outputBits, int validBits, String shaper, int taps, String backend) throws IOException;
    static native String probeDsd(int inputFd) throws IOException;
    static native String renderMonitor(int inputFd, int outputFd, int targetRate, int monitorRate,
            int dsdMultiple, String preset, double volumeDb, double headroomDb, String crossfeed,
            double[] eq, double phaseMix, int outputBits, int validBits, String shaper, int taps,
            String backend, java.util.function.LongConsumer framesWritten) throws IOException;
    static native String renderMonitorWithScan(int inputFd, int outputFd, int targetRate, int monitorRate,
            int dsdMultiple, String preset, double volumeDb, double headroomDb, String crossfeed,
            double[] eq, double phaseMix, int outputBits, int validBits, String shaper, int taps,
            String backend, java.util.function.LongConsumer framesWritten,
            java.util.function.LongConsumer peakScanFrames) throws IOException;
    static native String renderMonitorWithSink(int inputFd, int outputFd, int targetRate, int monitorRate,
            int dsdMultiple, String preset, double volumeDb, double headroomDb, String crossfeed,
            double[] eq, double phaseMix, int outputBits, int validBits, String shaper, int taps,
            String backend, int monitorBits, java.util.function.LongConsumer framesWritten,
            java.util.function.LongConsumer peakScanFrames) throws IOException;
    static native String renderMonitorWithFacts(int inputFd, int outputFd, int targetRate, int monitorRate,
            int dsdMultiple, String preset, double volumeDb, double headroomDb, String crossfeed,
            double[] eq, double phaseMix, int outputBits, int validBits, String shaper, int taps,
            String backend, int monitorBits, java.util.function.LongConsumer framesWritten,
            java.util.function.LongConsumer peakScanFrames, java.util.function.Consumer<String> initialFacts)
            throws IOException;
    static native String decodeDsdPcm(int inputFd, int outputFd, boolean familyBaseRate) throws IOException;
    static native void multilevel(int in,int out,int bits,int multiple,int order) throws java.io.IOException;
    static native void prepareClockPcm(int input,int output,int rate,boolean canonical) throws IOException;
    static native void downmixStereoPcm(int inputFd, int outputFd, boolean flacLayout) throws IOException;
    static native String renderDsdCuePcm(int input, int output, long first, long end, int rate, boolean flac,
                                         java.util.function.LongConsumer progress) throws IOException;
    static String decodeDsdPcm(int inputFd, int outputFd) throws IOException {
        return decodeDsdPcm(inputFd, outputFd, false);
    }
    static native String renderWithTypedEq(int inputFd, int outputFd, int targetRate, int monitorRate,
            int dsdMultiple, String preset, double volumeDb, double headroomDb, String crossfeed,
            double[] eq, double phaseMix, int outputBits, int validBits, String shaper, int taps,
            String backend, int monitorBits, java.util.function.LongConsumer framesWritten,
            java.util.function.LongConsumer peakScanFrames, java.util.function.Consumer<String> initialFacts,
            int twoStage, double headphonePreampDb, double peqPreampBoostDb, String sdmModulator, String sdmDither,
            long startPositionMs, boolean streamingFlac, int rawRingFrames, long rawStartFrame,
            java.util.function.LongConsumer beforeWrite, long sourceFirst, long sourceEnd, String sdmExecution,
            boolean streamingDsd, double[] tuning, int irFd)
            throws IOException;
    static native long copyTags(int in,int out,int type,byte[][] changed) throws IOException;
    static native byte[] discAudio(int input, String track, int output, int scratch) throws IOException;
    static native byte[] containerAudio(int input, int output, long maxFrames) throws IOException;
    static native String analyzeFiles(int[] fds) throws IOException;
    static native String inspectHeadphoneIr(int fd) throws IOException;
}
