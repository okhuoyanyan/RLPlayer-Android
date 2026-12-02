package org.rlplayer.android;

import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

final class FlacPcm {
    private static final int FLAC_MAGIC = 0x664c6143;

    static { System.loadLibrary("rlplayer_dsp"); }

    private FlacPcm() {}

    static boolean isFlac(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            return input.length() >= 4 && input.readInt() == FLAC_MAGIC;
        }
    }

    static int decode(File flac, File wav) throws IOException {
        try (ParcelFileDescriptor input = ParcelFileDescriptor.open(flac, ParcelFileDescriptor.MODE_READ_ONLY);
             ParcelFileDescriptor output = ParcelFileDescriptor.open(wav, ParcelFileDescriptor.MODE_READ_WRITE)) {
            return decodeWav(input.getFd(), output.getFd());
        }
    }

    private static native int decodeWav(int inputFd, int outputFd) throws IOException;
}
