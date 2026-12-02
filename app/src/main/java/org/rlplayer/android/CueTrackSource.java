package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.util.Collections;

/** Materializes a single immutable CUE time slice without opening an Android audio sink. */
public final class CueTrackSource {
    private CueTrackSource() {}

    public static int writeWave(Context context, MusicLibrary.Track track, File output) throws Exception {
        return writeWave(context, track, output, false);
    }

    static int writeWave(Context context, MusicLibrary.Track track, File output, boolean forDsd) throws Exception {
        LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        return write(context, audio, track, output, forDsd).facts.getInt("outputRate");
    }

    static LocalAudio.Rendered render(Context context, LocalAudio audio, MusicLibrary.Track track) throws Exception {
        return render(context, audio, track, false);
    }

    static LocalAudio.Rendered render(Context context, LocalAudio audio, MusicLibrary.Track track, boolean forDsd) throws Exception {
        checkTrack(track);
        checkInterrupted();
        File output = File.createTempFile("cue-segment-", ".wav", context.getCacheDir());
        try {
            return write(context, audio, track, output, forDsd);
        } catch (Exception | LinkageError failure) {
            output.delete();
            throw failure;
        }
    }

    private static LocalAudio.Rendered write(Context context, LocalAudio audio, MusicLibrary.Track track, File output, boolean forDsd)
            throws Exception {
        checkTrack(track);
        checkInterrupted();
        File safeOutput = output.getCanonicalFile();
        String cache = context.getCacheDir().getCanonicalPath() + File.separator;
        if (!safeOutput.getPath().startsWith(cache) || (safeOutput.exists()
                ? !safeOutput.isFile() || safeOutput.length() != 0 : !safeOutput.createNewFile()))
            throw new IOException(UiStrings.t("CUE 输出需要应用缓存内专用的空文件"));
        File staged = null;
        try {
            Uri src = track.uri;
            if(ContainerAudio.cue(track)){
                staged=File.createTempFile("cue-container-", ".wav", context.getCacheDir());
                ContainerAudio.decode(context,src,staged,0);
                src=Uri.fromFile(staged);
            }
            ParcelFileDescriptor seekable = staged==null ? seekable(context, src)
                    : ParcelFileDescriptor.open(staged,ParcelFileDescriptor.MODE_READ_ONLY);
            if (seekable == null) {
                staged = audio.stage(src, LocalAudio.MAX_RIFF_BYTES);
                src = Uri.fromFile(staged);
                seekable = ParcelFileDescriptor.open(staged, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            JSONObject facts;
            boolean flac;
            try (ParcelFileDescriptor in = seekable) {
                LocalAudio.PcmSource format = audio.sourcePcm(src);
                byte[] magic = new byte[4];
                int read = Os.pread(in.getFileDescriptor(), magic, 0, magic.length, 0);
                flac = read == 4 && magic[0] == 'f' && magic[1] == 'L' && magic[2] == 'a' && magic[3] == 'C';
                boolean wave = read == 4 && magic[0] == 'R' && magic[1] == 'I' && magic[2] == 'F' && magic[3] == 'F';
                boolean mix = forDsd && format != null && format.channels > 2 && LocalAudio.dsdInputFormat(format).channels == 2;
                if ((!flac && !wave) || format == null || format.floating || format.channels < 1
                        || (format.channels > 2 && !mix) || (format.bits != 16 && format.bits != 24 && format.bits != 32)
                        || (flac && format.bits == 32))
                    throw new IOException(UiStrings.t("CUE 导出支持单声道或双声道整数 WAV、16 或 24 位 FLAC"));
                if (track.sampleRate > 0 && track.sampleRate != format.rate)
                    throw new IOException(UiStrings.t("音源采样率与已扫描 CUE 不一致，请重扫目录"));
                CueTimeline timeline = new CueTimeline(Collections.singletonList(
                        new CueTimeline.Entry(0, track.cueStart75, track.cueEnd75)), format.rate, format.frames);
                long frames = timeline.totalFrames();
                int channels = mix ? 2 : format.channels, bits = mix ? 32 : format.bits;
                long dataBytes = Math.multiplyExact(frames, (long) channels * (bits / 8));
                long fileBytes = Math.addExact(44, dataBytes + (dataBytes & 1));
                if (fileBytes > LocalAudio.MAX_RIFF_BYTES || fileBytes > safeOutput.getParentFile().getUsableSpace())
                    throw new IOException(UiStrings.t("CUE 分轨超出 WAV 容量或应用缓存空间不足"));
                try (ParcelFileDescriptor out = ParcelFileDescriptor.open(safeOutput, ParcelFileDescriptor.MODE_READ_WRITE)) {
                    facts = new JSONObject(mix
                            ? NativeDsp.renderDsdCuePcm(in.getFd(), out.getFd(), timeline.sourceStart,
                                timeline.sourceEnd, format.rate, flac, ignored -> {})
                            : NativeDsp.renderCuePcm(in.getFd(), out.getFd(), timeline.sourceStart,
                                timeline.sourceEnd, format.rate, flac, ignored -> {}));
                }
                checkInterrupted();
                try (RandomAccessFile wav = new RandomAccessFile(safeOutput, "r")) {
                    PcmTrackOutput.Wave obtained = PcmTrackOutput.Wave.read(wav);
                    if (!facts.optBoolean("ok") || facts.optLong("outputFrames") != frames
                            || facts.optInt("monitorRate") != format.rate || facts.optInt("monitorBits") != bits
                            || facts.optInt("channels") != channels || obtained.rate != format.rate
                            || obtained.bits != bits || obtained.channels != channels
                            || obtained.frames != frames || obtained.offset != 44 || wav.length() != fileBytes)
                        throw new IOException(UiStrings.t("实际 CUE 分轨样本或 WAV 参数与源不一致"));
                }
                facts.put("inputRate", format.rate).put("outputRate", format.rate).put("bits", bits)
                        .put("cueSourceStartFrame", timeline.sourceStart).put("cueSourceEndFrame", timeline.sourceEnd);
            }
            return new LocalAudio.Rendered(safeOutput, facts, flac ? facts.getInt("bits") : 0);
        } finally {
            if (staged != null) staged.delete();
        }
    }

    private static ParcelFileDescriptor seekable(Context context, Uri source) throws IOException {
        ParcelFileDescriptor in = context.getContentResolver().openFileDescriptor(source, "r");
        if (in == null) throw new IOException(UiStrings.t("无法打开 CUE 原音频"));
        try {
            if (in.getStatSize() > 0) {
                Os.lseek(in.getFileDescriptor(), 0, OsConstants.SEEK_SET);
                return in;
            }
        } catch (ErrnoException pipe) { /* Nonseekable providers may be staged for offline export. */ }
        in.close();
        return null;
    }

    public static float[] waveform(Context context, MusicLibrary.Track track, int columns) throws IOException {
        checkTrack(track);
        checkInterrupted();
        if (columns < 1 || columns > 2048) throw new IllegalArgumentException(UiStrings.t("CUE 波形列数超出范围"));
        try (ParcelFileDescriptor in = seekable(context, track.uri)) {
            if (in == null) throw new IOException(UiStrings.t("无法直接定位该 FLAC 的波形采样"));
            return sparseFlacWaveform(in.getFd(), track.cueStart75, track.cueEnd75, track.sampleRate, columns);
        }
    }

    static native float[] sparseFlacWaveform(int fd, long first75, long end75, int expectedRate, int columns)
            throws IOException;

    static { System.loadLibrary("rlplayer_dsp"); }

    private static void checkTrack(MusicLibrary.Track track) throws IOException {
        if (track == null || !track.isCueTrack() || track.cueEnd75 < -1
                || (track.cueEnd75 >= 0 && track.cueEnd75 <= track.cueStart75))
            throw new IOException(UiStrings.t("请选择具有有效边界的 CUE 分轨"));
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("CUE 音频处理已取消"));
    }
}
