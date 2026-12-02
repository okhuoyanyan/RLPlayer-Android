package org.rlplayer.android;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

final class RtaNetWav {
    static final int HEADER = 40;
    static final int BATCH = 16 * 1024;
    static final int BATCH_MAX = 64 * 1024;
    private static final byte[] PCM_GUID = {1, 0, 0, 0, 0, 0, 16, 0, (byte) 0x80, 0, 0, (byte) 0xaa, 0, 0x38, (byte) 0x9b, 0x71};
    final int rate, bits, channels, frameBytes;
    final long totalFrames;
    private final InputStream input;
    private long remaining;

    private RtaNetWav(InputStream input, int rate, int bits, int channels, long bytes) {
        this.input = input;
        this.rate = rate;
        this.bits = bits;
        this.channels = channels;
        frameBytes = channels * (bits / 8);
        totalFrames = bytes / frameBytes;
        remaining = totalFrames;
    }

    static RtaNetWav read(InputStream input) throws IOException {
        byte[] file = new byte[12];
        readFully(input, file, 0, file.length);
        if (!tag(file, 0, "RIFF") || !tag(file, 8, "WAVE")) throw unsupported();
        long left = u32(file, 4) - 4;
        int rate = 0, bits = 0, channels = 0, alignment = 0;
        long headers = 0;
        while (left >= 8 && headers < 16L * 1024 * 1024) {
            byte[] chunk = new byte[8];
            readFully(input, chunk, 0, chunk.length);
            long length = u32(chunk, 4);
            long stored = length + (length & 1);
            if (stored > left - 8) throw new IOException("WAV 数据长度与文件头不一致");
            left -= 8 + stored;
            headers += 8 + stored;
            if (tag(chunk, 0, "data")) {
                if (alignment == 0 || length == 0 || length % alignment != 0) throw unsupported();
                return new RtaNetWav(input, rate, bits, channels, length);
            }
            if (!tag(chunk, 0, "fmt ")) {
                skip(input, stored);
                continue;
            }
            if (alignment != 0 || length < 16 || length > 4096) throw unsupported();
            byte[] f = new byte[(int) length];
            readFully(input, f, 0, f.length);
            if (stored != length) skip(input, 1);
            int format = u16(f, 0);
            channels = u16(f, 2);
            long sampleRate = u32(f, 4);
            alignment = u16(f, 12);
            bits = u16(f, 14);
            if (format == 65534) {
                if (length < 40 || u16(f, 16) < 22 || u16(f, 18) != bits
                        || !Arrays.equals(PCM_GUID, Arrays.copyOfRange(f, 24, 40))) throw unsupported();
            } else if (format != 1) throw unsupported();
            if (channels < 1 || channels > 2 || sampleRate < 8000 || sampleRate > 192000
                    || (bits != 16 && bits != 24 && bits != 32) || alignment != channels * (bits / 8)
                    || u32(f, 8) != sampleRate * alignment) throw unsupported();
            rate = (int) sampleRate;
        }
        throw unsupported();
    }

    long seek(double seconds) throws IOException {
        if (!Double.isFinite(seconds) || seconds < 0 || seconds * rate >= totalFrames)
            throw new IOException("起播位置超出 WAV 长度");
        long frame = (long) (seconds * rate);
        skip(input, frame * frameBytes);
        remaining -= frame;
        return frame;
    }

    byte[] marker(int id, int flags, int seq, long timestamp) {
        ByteBuffer result = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN);
        putHeader(result, id, flags, seq, timestamp, 0);
        return result.array();
    }

    int fill(ByteBuffer batch, int id, int seq, long timestamp) throws IOException {
        int frames = (int) Math.min(128, remaining);
        if (frames == 0 || batch.remaining() < HEADER + frames * frameBytes) return 0;
        putHeader(batch, id, 0, seq, timestamp, frames);
        int bytes = frames * frameBytes;
        readFully(input, batch.array(), batch.position(), bytes);
        batch.position(batch.position() + bytes);
        remaining -= frames;
        return frames;
    }

    long availableFrames() { return remaining; }

    void readFrames(byte[] output, int offset, int frames) throws IOException {
        if (frames < 1 || frames > remaining) throw new EOFException("WAV 数据提前结束");
        readFully(input, output, offset, frames * frameBytes);
        remaining -= frames;
    }

    int batchCapacity(int advertised) {
        int wireLimit = Math.max(HEADER + 128 * frameBytes, Math.min(advertised, BATCH_MAX));
        int packets = Math.max(1, (rate * 2 / 5) / 128);
        return Math.min(wireLimit, packets * (HEADER + 128 * frameBytes));
    }

    private void putHeader(ByteBuffer b, int id, int flags, int seq, long timestamp, int frames) {
        b.putInt(0x4e415452).putShort((short) 1).putShort((short) flags).putInt(seq)
                .putLong(timestamp).putInt(rate).putShort((short) channels).putShort((short) bits)
                .putShort((short) frames).putShort((short) (frames * frameBytes)).putInt(id).putInt(0);
    }

    private static IOException unsupported() {
        return new IOException("兼容版 RLNet 需要 8–192 kHz、单声道或立体声的 16/24/32 位整数 PCM WAV");
    }

    private static boolean tag(byte[] b, int at, String value) {
        for (int i = 0; i < 4; ++i) if (b[at + i] != (byte) value.charAt(i)) return false;
        return true;
    }

    private static int u16(byte[] b, int i) { return (b[i] & 255) | ((b[i + 1] & 255) << 8); }
    private static long u32(byte[] b, int i) { return u16(b, i) | ((long) u16(b, i + 2) << 16); }

    private static void readFully(InputStream in, byte[] b, int start, int length) throws IOException {
        int stop = start + length;
        while (start < stop) {
            int n = in.read(b, start, stop - start);
            if (n < 0) throw new EOFException("WAV 数据提前结束");
            if (n == 0) throw new IOException("WAV 来源没有返回数据");
            start += n;
        }
    }

    private static void skip(InputStream in, long bytes) throws IOException {
        while (bytes > 0) {
            long n = in.skip(bytes);
            if (n > 0) bytes -= n;
            else if (in.read() < 0) throw new EOFException("WAV 数据提前结束");
            else --bytes;
        }
    }
}
