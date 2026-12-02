package org.rlplayer.android;

import java.io.IOException;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

final class NativeDsdStream {
    static { System.loadLibrary("rlplayer_dsp"); }

    static native String render(int inputFd, int outputFd, int multiple, int monitorRate, int monitorBits,
                                String modulator, String dither, String backend, LongConsumer progress,
                                Consumer<String> initialFacts) throws IOException;

    static native String renderWithSdm(int inputFd, int outputFd, int multiple, int monitorRate, int monitorBits,
                                       String modulator, String dither, String backend, String sdmExecution,
                                       LongConsumer progress, Consumer<String> initialFacts) throws IOException;

    static native String renderRing(int inputFd, int outputFd, int multiple, int monitorRate, int monitorBits,
                                    String modulator, String dither, String backend, String sdmExecution,
                                    long monitorStartFrame,
                                    int ringFrames, LongConsumer beforeWrite, LongConsumer progress,
                                    Consumer<String> initialFacts) throws IOException;

    static native String renderManagedRing(int inputFd, int outputFd, int multiple, int monitorRate, int monitorBits,
                                           String modulator, String dither, String backend, String sdmExecution,
                                           long monitorStartFrame, int ringFrames, LongConsumer beforeWrite,
                                           LongConsumer progress, Consumer<String> initialFacts,
                                           java.util.function.BooleanSupplier preferCpuInterpolation) throws IOException;

    static native String renderHintedRing(int inputFd, int outputFd, int multiple, int monitorRate, int monitorBits,
                                         String modulator, String dither, String backend, String sdmExecution,
                                         long monitorStartFrame, int ringFrames, LongConsumer beforeWrite, LongConsumer progress,
                                         Consumer<String> initialFacts, java.util.function.BooleanSupplier preferCpuInterpolation,
                                         DspHintSession hints) throws IOException;

    static String renderRing(int inputFd, int outputFd, int multiple, int monitorRate, int monitorBits,
                             String modulator, String dither, String backend, long monitorStartFrame,
                             int ringFrames, LongConsumer beforeWrite, LongConsumer progress,
                             Consumer<String> initialFacts) throws IOException {
        return renderRing(inputFd, outputFd, multiple, monitorRate, monitorBits, modulator, dither,
                backend, "reference", monitorStartFrame, ringFrames, beforeWrite, progress, initialFacts);
    }

    private NativeDsdStream() {}

    static native void configureCpuProbe(boolean enabled, int left, int right);
    static native void configureRingHistoryProbe(boolean enabled);
}
