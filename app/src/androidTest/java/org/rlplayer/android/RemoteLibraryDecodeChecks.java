package org.rlplayer.android;

import android.content.Context;
import android.net.TrafficStats;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.Locale;

final class RemoteLibraryDecodeChecks {
    private static final int RING_FRAMES = 4096;
    private static final int UID = android.os.Process.myUid();

    private static final class ExcerptReady extends RuntimeException { }
    private record Decoded(String codec, int rate, long frames, long fileOffset, int bytes) { }

    static String run(Context context, MusicLibrary.Track track, long offsetMs) throws Exception {
        File temp = File.createTempFile("remote-library-excerpt-", ".bin", context.getCacheDir());
        long before = TrafficStats.getUidRxBytes(UID);
        try (var source = context.getContentResolver().openFileDescriptor(track.uri, "r");
             var output = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_WRITE)) {
            require(source != null, "远程文件没有提供可定位的描述符");
            long sourceBytes = android.system.Os.fstat(source.getFileDescriptor()).st_size;
            require(sourceBytes > 0, "真实远程音源大小无效");
            LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
            Decoded decoded = AudioMetadata.dsdName(track.sourceName, track.mimeType)
                    ? dsd(source, output, offsetMs) : pcm(audio, track, source, output, temp, offsetMs);
            byte[] payload = new byte[decoded.bytes()];
            try (var content = new RandomAccessFile(temp, "r")) {
                content.seek(decoded.fileOffset());
                content.readFully(payload);
            }
            int nonzero = 0;
            for (byte sample : payload) if (sample != 0) nonzero++;
            require(nonzero > 0, "已解码的片段没有非零数据");
            long after = TrafficStats.getUidRxBytes(UID);
            long transferred = before < 0 || after < before ? -1 : after - before;
            if (transferred >= 0 && sourceBytes > 16L * 1024 * 1024)
                require(transferred < 16L * 1024 * 1024, "节选解码使用了超过 16 MiB 的进程接收流量");
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(payload);
            StringBuilder hash = new StringBuilder();
            for (byte value : digest) hash.append(String.format(Locale.ROOT, "%02x", value & 255));
            return "REMOTE_LINK_OFFLINE_DECODE_PASS codec=" + decoded.codec() + " rate=" + decoded.rate()
                    + " frames=" + decoded.frames() + " bytes=" + decoded.bytes() + " sourceBytes=" + sourceBytes
                    + " receivedByAppBytes=" + transferred + " sourceOffsetMs=" + offsetMs
                    + " nonzeroBytes=" + nonzero + " sha256=" + hash;
        } finally {
            java.nio.file.Files.deleteIfExists(temp.toPath());
        }
    }

    private static Decoded pcm(LocalAudio audio, MusicLibrary.Track track, ParcelFileDescriptor source,
                               ParcelFileDescriptor output, File temp, long offsetMs) throws Exception {
        LocalAudio.PcmSource pcm = audio.sourcePcm(track.uri);
        require(pcm != null && pcm.rate > 0 && pcm.frames > 0, "无法解析远程 PCM/FLAC 音源");
        boolean flac = track.sourceName.toLowerCase(Locale.ROOT).endsWith(".flac");
        long first = Math.multiplyExact(offsetMs, pcm.rate) / 1000;
        long end = Math.min(pcm.frames, first + 4096);
        require(first < end, "解码起点超出真实 PCM/FLAC 长度");
        var facts = new JSONObject(NativeDsp.renderCuePcmBounded(source.getFd(), output.getFd(), first, end,
                pcm.rate, flac, frames -> { }));
        try (var data = new RandomAccessFile(temp, "r")) {
            PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.readInput(data);
            require(wave.frames == end - first && wave.frames == facts.getLong("outputFrames") && wave.rate == pcm.rate,
                    "离线 PCM 解码实际输出的帧数或采样率不符");
            return new Decoded(flac ? "FLAC" : "WAV", wave.rate, wave.frames, wave.offset,
                    Math.toIntExact(wave.frames * wave.frameBytes));
        }
    }

    private static Decoded dsd(ParcelFileDescriptor source, ParcelFileDescriptor output, long offsetMs) throws Exception {
        String header = NativeDsp.probeDsd(source.getFd());
        require(header != null && !header.isEmpty(), "无法解析远程 DSF/DFF 音源");
        LocalAudio.DsdSource dsd = new LocalAudio.DsdSource(new JSONObject(header));
        int wireRate = dsd.dsdRate / 32;
        long first = Math.multiplyExact(offsetMs, wireRate) / 1000;
        require(dsd.channels == 2 && first < (dsd.frames + 31) / 32, "需选双声道 DSD 且节选起点位于音源内");
        long[] completed = {first};
        try {
            NativeDsdStream.renderRing(source.getFd(), output.getFd(), 0, wireRate, 32, "", "", "raw-dsd-source",
                    first, RING_FRAMES, frames -> { }, frames -> {
                        completed[0] = frames;
                        throw new ExcerptReady();
                    }, null);
        } catch (ExcerptReady expected) { /* First decoded block is on disk, no sound device was opened. */ }
        long frames = completed[0] - first;
        require(frames > 0 && frames <= RING_FRAMES - first % RING_FRAMES, "DSD 字节块位置或长度无效");
        return new Decoded(dsd.format, dsd.dsdRate, frames * 32, 44 + first % RING_FRAMES * 8,
                Math.toIntExact(frames * 8));
    }

    private static void require(boolean valid, String detail) { if (!valid) throw new AssertionError(detail); }
}
