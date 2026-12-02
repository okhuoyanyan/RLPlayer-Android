package org.rlplayer.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

final class RlNetFrames {
    static final int HEADER = 40, FRAMES_PER_PACKET = 128;
    static final int BATCH = 16 * 1024, BATCH_MAX = 64 * 1024;
    static final int PCM = 0, SDM = 1;
    final int rate, bits, channels, frameBytes, dsdRate;

    RlNetFrames(int rate, int bits, int channels, int dsdRate) throws IOException {
        if (rate < 8000 || rate > 1_536_000 || channels < 1 || channels > 2
                || (bits != 16 && bits != 24 && bits != 32)
                || (dsdRate != 0 && (bits != 32 || channels != 2 || dsdRate != rate * 32)))
            throw new IOException("RLNet 音频格式超出传输范围");
        this.rate = rate;
        this.bits = bits;
        this.channels = channels;
        this.dsdRate = dsdRate;
        frameBytes = channels * (bits / 8);
    }

    byte[] marker(int id, int flags, int sequence, long timestamp) {
        ByteBuffer packet = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN);
        putHeader(packet, id, flags, sequence, timestamp, 0);
        return packet.array();
    }

    int batchCapacity(int advertised) throws IOException {
        int packetBytes = HEADER + FRAMES_PER_PACKET * frameBytes;
        if (advertised < packetBytes) throw new IOException("电脑的 RLNet 接收缓冲不足");
        int packets = Math.max(1, (rate * 2 / 5) / FRAMES_PER_PACKET);
        return Math.min(Math.min(advertised, BATCH_MAX), packets * packetBytes);
    }

    void putHeader(ByteBuffer packet, int id, int flags, int sequence, long timestamp, int frames) {
        packet.putInt(0x4e415452).putShort((short) 1).putShort((short) flags).putInt(sequence)
                .putLong(timestamp).putInt(rate).putShort((short) channels).putShort((short) bits)
                .putShort((short) frames).putShort((short) (frames * frameBytes)).putInt(id)
                .putInt(dsdRate == 0 ? PCM : SDM);
    }
}
