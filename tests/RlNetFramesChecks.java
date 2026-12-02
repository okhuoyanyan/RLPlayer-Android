package org.rlplayer.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public final class RlNetFramesChecks {
    public static void main(String[] args) throws Exception {
        verify(new RlNetFrames(1_411_200, 24, 2, 0), 0);
        verify(new RlNetFrames(1_536_000, 32, 2, 49_152_000), 1);
        verify(new RlNetFrames(22_050, 16, 1, 0), 0);
        try {
            new RlNetFrames(96_000, 24, 1, 3_072_000);
            throw new AssertionError("accepted inconsistent SDM");
        } catch (IOException expected) { }
        System.out.println("RLNET_FRAMES_PASS highPCM=true rawSDM=true mono=true");
    }

    private static void verify(RlNetFrames format, int encoding) throws Exception {
        int frames = 127;
        int bytes = frames * format.frameBytes;
        byte[] payload = new byte[bytes];
        for (int i = 0; i < bytes; ++i) payload[i] = (byte) (i * 37);
        ByteBuffer packet = ByteBuffer.allocate(RlNetFrames.HEADER + bytes).order(ByteOrder.LITTLE_ENDIAN);
        format.putHeader(packet, 42, 0, 13, 1664L, frames);
        packet.put(payload);
        ByteBuffer header = packet.flip();
        if (header.getInt() != 0x4e415452 || header.getShort() != 1 || header.getShort() != 0
                || header.getInt() != 13 || header.getLong() != 1664L || header.getInt() != format.rate
                || header.getShort() != format.channels || header.getShort() != format.bits
                || header.getShort() != frames || header.getShort() != bytes || header.getInt() != 42
                || header.getInt() != encoding || !Arrays.equals(payload, Arrays.copyOfRange(packet.array(), 40, packet.limit())))
            throw new AssertionError("changed RLNet header or payload");
        ByteBuffer end = ByteBuffer.wrap(format.marker(42, 2, 14, 1664L + frames)).order(ByteOrder.LITTLE_ENDIAN);
        if (end.getShort(6) != 2 || end.getLong(12) != 1664L + frames || end.getInt(36) != encoding)
            throw new AssertionError("wrong endpoint marker");
    }
}
