package org.rlplayer.android;

import java.io.IOException;

final class UsbExclusiveNative {
    static { System.loadLibrary("rlplayer_dsp"); }
    static native int speed(int fd) throws IOException;
    static native long claimClockControl(int fd, int control, int stream) throws IOException;
    static native long open(int fd, int[] descriptor, int rate) throws IOException;
    static native void write(long handle, byte[] bytes, int offset, int length) throws IOException;
    static native void finish(long handle) throws IOException;
    static native void enableDop(long handle) throws IOException;
    static native void enablePayloadAudit(long handle) throws IOException;
    static native void enableSparsePayloadAudit(long handle, int leftHz, int rightHz) throws IOException;
    static native void prepareProcessedDsdPreroll(long handle, int milliseconds) throws IOException;
    static native void progress(long handle, long[] frames);
    static native String stats(long handle);
    static native void cancel(long handle);
    static native void close(long handle);
}
