package org.rlplayer.android;

import java.io.DataInput;
import java.io.IOException;

final class WaveSampleFormat {
    private static final byte[] SUBTYPE_SUFFIX = {0, 0, 0, 0, 0, 0x10, 0,
            (byte) 0x80, 0, 0, (byte) 0xaa, 0, 0x38, (byte) 0x9b, 0x71};

    // Called after the common 16-byte fmt payload. The caller skips any remainder.
    static int resolve(DataInput input, int tag, long bytes, int bits) throws IOException {
        return resolve(input, tag, bytes, bits, null);
    }

    static int resolve(DataInput input, int tag, long bytes, int bits, java.util.function.IntConsumer channelMask) throws IOException {
        if (tag != 0xfffe) return tag;
        if (bytes < 40) throw new IOException("WAV 扩展格式不完整");
        int extension = Short.toUnsignedInt(Short.reverseBytes(input.readShort()));
        int valid = Short.toUnsignedInt(Short.reverseBytes(input.readShort()));
        int mask = Integer.reverseBytes(input.readInt());
        if (channelMask != null) channelMask.accept(mask);
        int subtype = input.readUnsignedByte();
        if (extension < 22 || extension + 18L > bytes || valid < 1 || valid > bits
                || (subtype == 3 && valid != bits)) throw new IOException("WAV 扩展位深无效");
        for (byte value : SUBTYPE_SUFFIX) {
            if (input.readByte() != value) throw new IOException("WAV 扩展格式 GUID 无效");
        }
        return subtype;
    }

    private WaveSampleFormat() {}
}
