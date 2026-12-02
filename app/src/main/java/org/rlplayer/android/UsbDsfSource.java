package org.rlplayer.android;

import java.io.File;
import java.io.IOException;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;

/** Reads an uncompressed stereo DSF into native USB DSD_U32_BE sample frames. */
final class UsbDsfSource implements AutoCloseable {
    private static final int BLOCK = 4096, AUDIO = 92;
    private final FileInputStream input;
    private final FileChannel channel;
    private final byte[] left = new byte[BLOCK], right = new byte[BLOCK];
    final int dsdRate;
    final long samples, frames;
    private final boolean lsbFirst;
    private long currentFrame, loadedBlock = -1;

    UsbDsfSource(File path) throws IOException {
        this(new FileInputStream(path));
    }

    UsbDsfSource(FileInputStream input) throws IOException {
        this.input = input;
        channel = input.getChannel();
        try {
            long length = channel.size();
            ByteBuffer header = ByteBuffer.allocate(AUDIO);
            readFully(header, 0);
            header.flip();
            if (tag(header) != 0x44534420 || header.getLong() != 28 || header.getLong() != length)
                throw new IOException(UiStrings.t("原生 USB DSD 需要可定位的有效 DSF 文件"));
            long metadata = header.getLong();
            if (tag(header) != 0x666d7420 || header.getLong() != 52 || header.getInt() != 1 || header.getInt() != 0
                    || header.getInt() != 2 || header.getInt() != 2) throw new IOException(UiStrings.t("仅支持未压缩双声道 DSF"));
            dsdRate = header.getInt();
            int encoding = header.getInt();
            samples = header.getLong();
            if (encoding != 1 && encoding != 8 || samples <= 0 || samples > Long.MAX_VALUE - 32768
                    || header.getInt() != BLOCK || header.getInt() != 0 || tag(header) != 0x64617461)
                throw new IOException(UiStrings.t("DSF 位序、块大小或采样数无效"));
            lsbFirst = encoding == 1;
            frames = (samples + 31) / 32;
            long payload = ((samples + 32767) / 32768) * BLOCK * 2;
            if (header.getLong() != payload + 12 || payload > length - AUDIO
                    || (metadata != 0 && (metadata < AUDIO + payload || metadata >= length)))
                throw new IOException(UiStrings.t("DSF 音频长度无效"));
        } catch (IOException | RuntimeException failure) {
            input.close();
            throw failure;
        }
    }

    void seek(long frame) {
        if (frame < 0 || frame > frames) throw new IllegalArgumentException(UiStrings.t("DSF 原生输出定位超出范围"));
        currentFrame = frame;
    }

    int read(byte[] target, int offset, int byteCount) throws IOException {
        if (offset < 0 || byteCount < 0 || offset > target.length - byteCount)
            throw new IndexOutOfBoundsException(UiStrings.t("DSF 目标缓冲范围无效"));
        if ((byteCount & 7) != 0) throw new IllegalArgumentException(UiStrings.t("DSD_U32_BE 双声道每帧 8 字节"));
        int count = (int)Math.min(byteCount / 8, frames - currentFrame);
        for (int frame = 0; frame < count; ++frame, ++currentFrame) {
            long channelOffset = currentFrame * 4;
            long block = channelOffset / BLOCK;
            int within = (int)(channelOffset % BLOCK);
            if (loadedBlock != block) {
                long offsetInFile = AUDIO + 2L * BLOCK * block;
                readFully(ByteBuffer.wrap(left), offsetInFile);
                readFully(ByteBuffer.wrap(right), offsetInFile + BLOCK);
                loadedBlock = block;
            }
            for (int word = 0; word < 4; ++word) {
                int valid = (int)Math.min(8, Math.max(0, samples - (channelOffset + word) * 8));
                target[offset + word] = wire(left[within + word], valid, lsbFirst);
                target[offset + 4 + word] = wire(right[within + word], valid, lsbFirst);
            }
            offset += 8;
        }
        return count * 8;
    }

    static byte wire(byte bits, int valid, boolean lsbFirst) {
        int original = bits & 255;
        if (lsbFirst) original = Integer.reverse(original) >>> 24;
        int keep = valid == 0 ? 0 : (0xff << (8 - valid)) & 255;
        return (byte)((original & keep) | (0x69 & ~keep));
    }

    private static int tag(ByteBuffer header) {
        int value = header.order(ByteOrder.BIG_ENDIAN).getInt();
        header.order(ByteOrder.LITTLE_ENDIAN);
        return value;
    }

    private void readFully(ByteBuffer target, long position) throws IOException {
        while (target.hasRemaining()) {
            int count = channel.read(target, position);
            if (count <= 0) throw new IOException(UiStrings.t("DSF 数据不完整或 SAF 不支持随机读取"));
            position += count;
        }
    }
    @Override public void close() throws IOException { input.close(); }
}
