package org.rlplayer.android;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.function.LongConsumer;

/** Bounded RIFF input and neutral float delivery; no integer staging. */
final class FloatPlayback {
    static final int HEADER_BYTES = 44;
    private static final int CHUNK_FRAMES = 4096;

    record Source(int rate, int channels, int bits, long dataOffset, long frames) {}
    record Result(long frames, long clampedSamples, long nonFiniteSamples) {}

    static boolean eligible(boolean floating, int channels, int rate, int target,
                            boolean otherRoute, boolean processing) {
        return floating && channels >= 1 && channels <= 2 && (target == 0 || rate == target)
                && !otherRoute && !processing;
    }

    static Source inspect(FileChannel file) throws IOException {
        ByteBuffer header = little(12);
        read(file, header, 0);
        long size = file.size();
        if (header.getInt() != 0x46464952) throw new IOException(UiStrings.t("浮点音源不是 RIFF/WAVE"));
        long end = Integer.toUnsignedLong(header.getInt()) + 8;
        if (header.getInt() != 0x45564157 || end < 44 || end > size)
            throw new IOException(UiStrings.t("浮点 WAV 容器长度无效"));
        ByteBuffer chunk = little(8);
        int rate = 0, channels = 0, bits = 0, stride = 0;
        long audio = 0, offset = 12, audioBytes = 0;
        for (int count = 0; offset + 8 <= end; count++) {
            if (count >= 65536) throw new IOException(UiStrings.t("浮点 WAV 包含过多区块"));
            chunk.clear();
            read(file, chunk, offset);
            int tag = chunk.getInt();
            long length = Integer.toUnsignedLong(chunk.getInt());
            long body = offset + 8;
            if (length > end - body) throw new IOException(UiStrings.t("浮点 WAV 区块不完整"));
            if (tag == 0x20746d66) {
                if (stride != 0 || length < 16) throw new IOException(UiStrings.t("浮点 WAV 格式块无效"));
                ByteBuffer format = little((int) Math.min(40, length));
                read(file, format, body);
                int code = Short.toUnsignedInt(format.getShort());
                channels = Short.toUnsignedInt(format.getShort());
                rate = format.getInt();
                long byteRate = Integer.toUnsignedLong(format.getInt());
                stride = Short.toUnsignedInt(format.getShort());
                bits = Short.toUnsignedInt(format.getShort());
                try (DataInputStream extension = new DataInputStream(new ByteArrayInputStream(
                        format.array(), 16, format.remaining()))) {
                    code = WaveSampleFormat.resolve(extension, code, length, bits);
                }
                if (code != 3 || (bits != 32 && bits != 64) || channels < 1 || channels > 2
                        || rate <= 0 || stride != channels * (bits / 8) || byteRate != (long) rate * stride)
                    throw new IOException(UiStrings.t("浮点 WAV 格式、位深或帧长度无效"));
            } else if (tag == 0x61746164) {
                if (audio != 0) throw new IOException(UiStrings.t("浮点 WAV 存在多个数据块"));
                audio = body;
                audioBytes = length;
            }
            offset = body + length + (length & 1);
        }
        if (offset < end || stride == 0 || audio == 0 || audioBytes == 0 || audioBytes % stride != 0)
            throw new IOException(UiStrings.t("浮点 WAV 找不到完整音频帧"));
        return new Source(rate, channels, bits, audio, audioBytes / stride);
    }

    static Result render(FileChannel input, Source source, FileChannel output, long startFrame,
                         LongConsumer published) throws IOException {
        if (startFrame < 0 || startFrame >= source.frames) throw new IOException(UiStrings.t("浮点监听起始帧无效"));
        int inStride = source.channels * (source.bits / 8);
        int outStride = source.channels * Float.BYTES;
        long frames = source.frames - startFrame;
        long bytes = frames * outStride;
        if (bytes > 0xffffffffL - 36) throw new IOException(UiStrings.t("浮点监听超过 RIFF 容量"));
        ByteBuffer header = little(HEADER_BYTES);
        header.putInt(0x46464952).putInt((int) (36 + bytes)).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short) 3).putShort((short) source.channels)
                .putInt(source.rate).putInt(source.rate * outStride).putShort((short) outStride)
                .putShort((short) 32).putInt(0x61746164).putInt((int) bytes).flip();
        output.truncate(0);
        write(output, header);
        ByteBuffer in = little(CHUNK_FRAMES * inStride), out = little(CHUNK_FRAMES * outStride);
        long clamped = 0, nonFinite = 0;
        for (long frame = 0; frame < frames;) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("已取消浮点监听"));
            int count = (int) Math.min(CHUNK_FRAMES, frames - frame);
            in.clear().limit(count * inStride);
            read(input, in, source.dataOffset + (frame + startFrame) * inStride);
            out.clear();
            while (in.hasRemaining()) {
                double value = source.bits == 32 ? in.getFloat() : in.getDouble();
                if (!Double.isFinite(value)) {
                    nonFinite++;
                    value = 0;
                } else if (value < -1 || value > 1) {
                    clamped++;
                    value = Math.copySign(1, value);
                }
                out.putFloat((float) value);
            }
            out.flip();
            write(output, out);
            frame += count;
            published.accept(frame);
        }
        return new Result(frames, clamped, nonFinite);
    }

    static void quantize(ByteBuffer floatSource, ByteBuffer destination, int bits) {
        double scale = 1L << (bits - 1);
        while (floatSource.hasRemaining()) {
            double value = floatSource.getFloat();
            int quantized = (int) Math.max(-scale, Math.min(scale - 1, Math.floor(value * scale + .5)));
            for (int i = 0; i < bits / 8; i++) destination.put((byte) (quantized >>> (8 * i)));
        }
    }

    private static ByteBuffer little(int bytes) { return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN); }

    private static void read(FileChannel file, ByteBuffer dst, long position) throws IOException {
        while (dst.hasRemaining()) {
            int count = file.read(dst, position);
            if (count <= 0) throw new IOException(UiStrings.t("浮点 WAV 读取不完整"));
            position += count;
        }
        dst.flip();
    }

    private static void write(FileChannel file, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) if (file.write(bytes) <= 0) throw new IOException(UiStrings.t("浮点缓存写入失败"));
    }

    private FloatPlayback() {}
}
