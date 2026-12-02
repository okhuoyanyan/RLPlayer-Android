package org.rlplayer.android;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;

final class PlatformPcmDecoder {
    static final String SOFTWARE_MP3 = "dr_mp3";
    private static final long MAX_PCM_BYTES = 512L * 1024 * 1024;
    private static final long TIMEOUT_US = 10_000;

    static final class Decoded {
        final int rate, channels, bits;
        final String encoding;
        final String decoder;

        Decoded(int rate, int channels, int bits, String encoding) {
            this(rate, channels, bits, encoding, "Android MediaCodec");
        }

        Decoded(int rate, int channels, int bits, String encoding, String decoder) {
            this.rate = rate;
            this.channels = channels;
            this.bits = bits;
            this.encoding = encoding;
            this.decoder = decoder;
        }
    }

    static Decoded decode(Context context, Uri uri, File destination) throws IOException {
        return decode(context, uri, destination, 0);
    }

    static LocalAudio.PcmSource sourceFormat(Context context, Uri uri) {
        if(ContainerAudio.supports(uri.toString(),""))return ContainerAudio.format(context,uri);
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, Collections.emptyMap());
            MediaFormat format = selectTrack(extractor);
            return new LocalAudio.PcmSource(format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), 24, 0);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        } finally {
            extractor.release();
        }
    }

    static Decoded decodePrefix(Context context, Uri uri, File destination, int maxFrames) throws IOException {
        if (maxFrames < 1 || maxFrames > 65536) throw new IllegalArgumentException(UiStrings.t("前缀帧数超出范围"));
        return decode(context, uri, destination, maxFrames);
    }

    private static Decoded decode(Context context, Uri uri, File destination, int maxFrames) throws IOException {
        if(ContainerAudio.supports(uri.toString(),""))return ContainerAudio.decode(context,uri,destination,maxFrames);
        try{return systemDecode(context,uri,destination,maxFrames);}
        catch(IOException unavailable){
            if(unavailable instanceof java.io.InterruptedIOException||Thread.currentThread().isInterrupted()
                    ||destination.length()>0)throw unavailable;
            return ContainerAudio.decode(context,uri,destination,maxFrames);
        }
    }

    private static Decoded systemDecode(Context context, Uri uri, File destination, int maxFrames) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try (RandomAccessFile wav = new RandomAccessFile(destination, "rw")) {
            extractor.setDataSource(context, uri, Collections.emptyMap());
            MediaFormat input = selectTrack(extractor);
            String mime = input.getString(MediaFormat.KEY_MIME);
            if (mime == null) throw new IOException(UiStrings.t("无法确认音频解码格式"));
            if (maxFrames > 0 && mime.equals("audio/raw")) return rawPrefix(extractor, input, wav, maxFrames);
            if (MediaFormat.MIMETYPE_AUDIO_MPEG.equals(mime)) {
                Decoded software = decodeMp3(context, uri, destination, input, maxFrames);
                if (software != null) return software;
            }
            codec = MediaCodec.createDecoderByType(mime);
            try {
                if (!mime.equals("audio/raw")) input.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT);
                codec.configure(input, null, null, 0);
                codec.start();
            } catch (IllegalArgumentException | IllegalStateException unavailable) {
                codec.release();
                codec = null;
                if (mime.equals("audio/raw")) throw unavailable;
                input.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
                codec = MediaCodec.createDecoderByType(mime);
                codec.configure(input, null, null, 0);
                codec.start();
            }

            wav.setLength(0);
            wav.write(new byte[44]);
            byte[] chunk = new byte[64 * 1024];
            MediaCodec.BufferInfo result = new MediaCodec.BufferInfo();
            PcmFormat output = null;
            long bytes = 0;
            long lastProgress = SystemClock.elapsedRealtime();
            boolean inputEnded = false, outputEnded = false;
            while (!outputEnded) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("已取消音频解码"));
                if (SystemClock.elapsedRealtime() - lastProgress > 15_000) throw new IOException(UiStrings.t("安卓音频解码长时间没有进展"));
                if (!inputEnded) {
                    int index = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (index >= 0) {
                        ByteBuffer packet = codec.getInputBuffer(index);
                        if (packet == null) throw new IOException(UiStrings.t("安卓解码器未提供输入缓冲"));
                        packet.clear();
                        int count = extractor.readSampleData(packet, 0);
                        if (count < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                                throw new IOException(UiStrings.t("音频轨道含受保护数据"));
                            }
                            codec.queueInputBuffer(index, 0, count, Math.max(0, extractor.getSampleTime()), 0);
                            extractor.advance();
                        }
                        lastProgress = SystemClock.elapsedRealtime();
                    }
                }
                int index = codec.dequeueOutputBuffer(result, TIMEOUT_US);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    PcmFormat changed = PcmFormat.read(codec.getOutputFormat());
                    if (output != null && bytes != 0 && !output.same(changed)) throw new IOException(UiStrings.t("音频中途改变采样格式"));
                    output = changed;
                    lastProgress = SystemClock.elapsedRealtime();
                }
                if (index < 0) continue;
                try {
                    outputEnded = (result.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (result.size <= 0 || (result.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                    if (output == null) output = PcmFormat.read(codec.getOutputFormat(index));
                    ByteBuffer pcm = codec.getOutputBuffer(index);
                    if (pcm == null) throw new IOException(UiStrings.t("安卓解码器未提供 PCM 输出"));
                    pcm.position(result.offset);
                    pcm.limit(result.offset + result.size);
                    int frames = result.size / (output.channels * output.inputBytes);
                    if (frames * output.channels * output.inputBytes != result.size) throw new IOException(UiStrings.t("安卓解码器回传了不完整的 PCM 帧"));
                    if (maxFrames > 0) {
                        long left = maxFrames - bytes / (output.channels * output.outputBytes);
                        if (frames >= left) {
                            frames = Math.toIntExact(left);
                            pcm.limit(result.offset + frames * output.channels * output.inputBytes);
                            outputEnded = true;
                        }
                    }
                    long size = (long) frames * output.channels * output.outputBytes;
                    if (bytes + size > MAX_PCM_BYTES) throw new IOException(UiStrings.t("解码后的 PCM 超出单曲 512 MiB 上限"));
                    writeBytes(pcm, wav, chunk);
                    bytes += size;
                    lastProgress = SystemClock.elapsedRealtime();
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            }
            if (output == null || bytes == 0) throw new IOException(UiStrings.t("安卓解码器未生成音频样本"));
            writeHeader(wav, output, (int) bytes);
            String representation = output.floatInput ? "IEEE float32 PCM" : (8 * output.outputBytes) + "-bit 整数 PCM";
            return new Decoded(output.rate, output.channels, 8 * output.outputBytes, representation);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            throw new IOException(UiStrings.t("安卓解码器无法解出所选格式。"), failure);
        } finally {
            if (codec != null) codec.release();
            extractor.release();
        }
    }

    private static Decoded decodeMp3(Context context, Uri source, File destination, MediaFormat format, int maxFrames)
            throws InterruptedIOException {
        if (!format.containsKey(MediaFormat.KEY_SAMPLE_RATE) || !format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
            return null;
        int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        try (AssetFileDescriptor asset = context.getContentResolver().openAssetFileDescriptor(source, "r");
             ParcelFileDescriptor output = ParcelFileDescriptor.open(destination, ParcelFileDescriptor.MODE_READ_WRITE)) {
            if (asset == null) return null;
            long length = asset.getLength();
            if (length < 0) return null;
            long frames = NativeDsp.decodeMp3Float(asset.getParcelFileDescriptor().getFd(), asset.getStartOffset(),
                    length, output.getFd(), maxFrames, rate, channels, Thread.currentThread()::isInterrupted);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("已取消 MP3 解码"));
            return frames > 0 ? new Decoded(rate, channels, 32, "IEEE float32 PCM", SOFTWARE_MP3) : null;
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException | SecurityException unsupported) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("已取消 MP3 解码"));
            return null;
        }
    }

    private static Decoded rawPrefix(MediaExtractor extractor, MediaFormat format, RandomAccessFile wav, int maxFrames)
            throws IOException {
        PcmFormat output = PcmFormat.read(format);
        int stride = output.channels * output.inputBytes;
        int remaining = maxFrames;
        int bytes = 0;
        ByteBuffer input = ByteBuffer.allocate(Math.max(256 * 1024, stride * maxFrames)).order(ByteOrder.LITTLE_ENDIAN);
        byte[] chunk = new byte[65536];
        wav.setLength(0);
        wav.write(new byte[44]);
        while (remaining > 0) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("已取消音频解码"));
            input.clear();
            int available = extractor.readSampleData(input, 0);
            if (available <= 0) break;
            if (available > input.capacity() || available % stride != 0) throw new IOException(UiStrings.t("源文件的 PCM 帧无效"));
            int frames = Math.min(remaining, available / stride);
            input.position(0); input.limit(frames * stride);
            writeBytes(input, wav, chunk);
            remaining -= frames;
            bytes += frames * output.channels * output.outputBytes;
            if (remaining > 0 && !extractor.advance()) break;
        }
        if (bytes == 0) throw new IOException(UiStrings.t("安卓解码器未生成音频样本"));
        writeHeader(wav, output, bytes);
        return new Decoded(output.rate, output.channels, output.outputBytes * 8,
                output.floatInput ? "IEEE float32 PCM" : "Android PCM 整数 " + output.outputBytes * 8 + " 位");
    }

    private static MediaFormat selectTrack(MediaExtractor extractor) throws IOException {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                extractor.selectTrack(i);
                return format;
            }
        }
        throw new IOException(UiStrings.t("文件没有安卓可识别的音频轨道"));
    }

    private static void writeBytes(ByteBuffer pcm, RandomAccessFile wav, byte[] buffer) throws IOException {
        while (pcm.hasRemaining()) {
            int size = Math.min(pcm.remaining(), buffer.length);
            pcm.get(buffer, 0, size);
            wav.write(buffer, 0, size);
        }
    }

    private static void writeHeader(RandomAccessFile wav, PcmFormat format, int body) throws IOException {
        int padding = body & 1;
        if (padding != 0) wav.writeByte(0);
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R','I','F','F'}).putInt(36 + body + padding).put(new byte[]{'W','A','V','E'});
        header.put(new byte[]{'f','m','t',' '}).putInt(16).putShort((short) (format.floatInput ? 3 : 1)).putShort((short) format.channels);
        int align = format.channels * format.outputBytes;
        header.putInt(format.rate).putInt(format.rate * align).putShort((short) align).putShort((short) (format.outputBytes * 8));
        header.put(new byte[]{'d','a','t','a'}).putInt(body);
        wav.seek(0);
        wav.write(header.array());
    }

    private static final class PcmFormat {
        final int rate, channels, inputBytes, outputBytes;
        final boolean floatInput;

        PcmFormat(int rate, int channels, int bytes, int outputBytes, boolean floatInput) {
            this.rate = rate;
            this.channels = channels;
            inputBytes = bytes;
            this.outputBytes = outputBytes;
            this.floatInput = floatInput;
        }

        static PcmFormat read(MediaFormat format) throws IOException {
            int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            if (rate < 8000 || rate > 384_000 || channels < 1 || channels > 8) {
                throw new IOException(UiStrings.t("安卓解码输出的采样率或声道数超出范围"));
            }
            int encoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING) ?
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
            if (encoding == AudioFormat.ENCODING_PCM_16BIT) return new PcmFormat(rate, channels, 2, 2, false);
            if (encoding == AudioFormat.ENCODING_PCM_FLOAT) return new PcmFormat(rate, channels, 4, 4, true);
            if (Build.VERSION.SDK_INT >= 31 && encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
                return new PcmFormat(rate, channels, 3, 3, false);
            }
            if (Build.VERSION.SDK_INT >= 31 && encoding == AudioFormat.ENCODING_PCM_32BIT) {
                return new PcmFormat(rate, channels, 4, 4, false);
            }
            throw new IOException(UiStrings.t("安卓解码器输出不受支持的 PCM 格式"));
        }

        boolean same(PcmFormat other) {
            return rate == other.rate && channels == other.channels && inputBytes == other.inputBytes
                    && outputBytes == other.outputBytes && floatInput == other.floatInput;
        }
    }
}
