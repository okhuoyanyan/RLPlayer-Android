package org.rlplayer.android;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class FilterAudition {
    private final MainActivity host;
    private final Playground operation;
    private final PlaybackService service;
    private final AudioManager audio;
    private final PlayerSheet sheet;
    private final TextView prompt;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable watch = this::watchPlayback;
    private MediaPlayer preview;
    private AudioFocusRequest focus;
    private Pair prepared;
    private boolean closed, blind, swapped;

    private FilterAudition(MainActivity host, MusicLibrary.Track track, int factor, String first, String second, JSONObject options) {
        this.host = host;
        service = host.outputService();
        audio = host.getSystemService(AudioManager.class);
        long position = service.state().track != null && track.id.equals(service.state().track.id)
                ? service.state().positionMs : 0;
        operation = () -> render(host, track, position, factor, first, second, options);
        sheet = new PlayerSheet(host, UiStrings.t("滤波 A/B 试听"));
        prompt = host.ui().label(UiStrings.t("正在计算同一个短片段…"), 15, host.ui().ink, false);
        sheet.body.addView(prompt);
        host.line(sheet.body, "play", UiStrings.t("试听 A"), "", () -> listen(false));
        host.line(sheet.body, "play", UiStrings.t("试听 B"), "", () -> listen(true));
        host.line(sheet.body, null, UiStrings.t("随机盲听"), "", () -> {
            releasePlayer(); blind = true; swapped = new SecureRandom().nextBoolean(); details();
        });
        host.line(sheet.body, null, UiStrings.t("揭示滤波"), "", () -> { blind = false; details(); });
        host.line(sheet.body, null, UiStrings.t("停止试听"), "", this::releasePlayer);
        host.hint(sheet.body, UiStrings.t("仅在本机 Android 共享输出试听。以共同片段的均方根电平对齐，只降低较响一侧，试听音量另留余量。"));
        host.hint(sheet.body, UiStrings.t("盲听隐藏 A/B 对应关系。每次试听从同一位置开始。"));
        sheet.onDismiss(this::close);
    }

    static boolean available(MainActivity activity) {
        PlaybackService service = activity.outputService();
        if (service == null || service.usbExclusiveRequested() || activity.castActive() || activity.remoteMode()) return false;
        PlaybackService.State state = service.state();
        return !state.playing && !state.preparing;
    }

    static FilterAudition show(MainActivity host, MusicLibrary.Track track, int factor, String first, String second, JSONObject effects) {
        if (first.equals(second)) { host.toast(UiStrings.t("请选择两个不同的滤波器")); return null; }
        if (!available(host)) { host.toast(UiStrings.t("请先暂停本机播放，并使用 Android 共享输出")); return null; }
        FilterAudition ui = new FilterAudition(host, track, factor, first, second, effects);
        ui.start();
        return ui;
    }

    private void start() {
        sheet.present();
        service.addListener(watch);
        worker.execute(() -> {
            try {
                Pair result = operation.run();
                if (Thread.currentThread().isInterrupted()) { result.close(); return; }
                host.runOnUiThread(() -> {
                    if (closed) result.close();
                    else { prepared = result; details(); }
                });
            } catch (Exception failed) {
                host.runOnUiThread(() -> {
                    if (!closed) prompt.setText(UiStrings.f("无法准备试听。%1$s", (failed.getMessage() == null ? UiStrings.t("无法读取或处理片段") : failed.getMessage())));
                });
            }
        });
    }

    private void details() {
        if (prepared == null) return;
        String mapped = blind ? UiStrings.t("盲听映射已隐藏") : "A · " + variant(false).preset + "　 B · " + variant(true).preset;
        String description = UiStrings.f("\n%1$s · 两侧均为原文件同一片段", MainActivity.rate(prepared.rate));
        if (!blind) description += String.format(Locale.ROOT, UiStrings.t(" · 试听衰减 %.1f / %.1f dB"),
                -20 * Math.log10(variant(false).volume), -20 * Math.log10(variant(true).volume));
        prompt.setText(mapped + description);
    }

    private Variant variant(boolean b) { return b ^ swapped ? prepared.b : prepared.a; }

    private void listen(boolean b) {
        if (!available(host)) { watchPlayback(); return; }
        if (prepared == null) return;
        releasePlayer();
        Variant variant = variant(b);
        AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes).setOnAudioFocusChangeListener(change -> {
                    if (change < 0) releasePlayer();
                }).build();
        if (audio == null || audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            host.toast(UiStrings.t("当前无法取得系统试听音频焦点")); return;
        }
        focus = request;
        MediaPlayer player = new MediaPlayer();
        preview = player;
        try (java.io.FileInputStream input = new java.io.FileInputStream(variant.file)) {
            player.setAudioAttributes(attributes);
            player.setDataSource(input.getFD());
            player.setOnPreparedListener(value -> {
                if (preview != value || !available(host)) { releasePlayer(); return; }
                value.setVolume(variant.volume, variant.volume);
                value.start();
            });
            player.setOnCompletionListener(value -> { if (preview == value) releasePlayer(); });
            player.setOnErrorListener((value, code, extra) -> {
                if (preview == value) { releasePlayer(); host.toast(UiStrings.t("Android 共享输出无法播放此试听格式")); }
                return true;
            });
            player.prepareAsync();
        } catch (Exception unavailable) { releasePlayer(); host.toast(UiStrings.t("Android 共享输出无法播放此试听格式")); }
    }

    private void watchPlayback() {
        if (!closed && !available(host)) {
            releasePlayer();
            host.runOnUiThread(() -> {
                if (!closed) sheet.body.post(sheet::dismiss);
            });
        }
    }

    void dismiss() {
        if (sheet.showing()) sheet.dismiss();
        else close();
    }

    private void releasePlayer() {
        MediaPlayer player = preview;
        preview = null;
        if (player != null) player.release();
        AudioFocusRequest request = focus;
        focus = null;
        if (request != null && audio != null) audio.abandonAudioFocusRequest(request);
    }

    private void close() {
        if (closed) return;
        closed = true;
        service.removeListener(watch);
        releasePlayer();
        worker.shutdownNow();
        if (prepared != null) prepared.close();
    }

    private interface Playground { Pair run() throws Exception; }

    static final class Variant {
        final File file;
        final String preset;
        final float volume;
        Variant(File file, String preset, float volume) { this.file = file; this.preset = preset; this.volume = volume; }
    }

    static final class Pair implements AutoCloseable {
        final Variant a, b;
        final int rate;
        Pair(Variant a, Variant b, int rate) { this.a = a; this.b = b; this.rate = rate; }
        @Override public void close() { a.file.delete(); b.file.delete(); }
    }

    static Pair render(Context context, MusicLibrary.Track track, long position, int factor, String a,
                       String b, JSONObject effects) throws Exception {
        File cache = context.getCacheDir();
        LocalAudio audio = new LocalAudio(context.getContentResolver(), cache);
        LocalAudio.PcmSource format = audio.sourcePcm(track.uri);
        if (format == null || format.floating || format.channels > 2 || track.sourceDsdRate > 0)
            throw new IOException(UiStrings.t("试听支持可定位的单/双声道整数 WAV 或 FLAC"));
        int target = Math.multiplyExact(format.rate, factor);
        if (factor < 2 || target > 192000) throw new IOException(UiStrings.t("请选目标不高于 192 kHz 的 PCM 升频倍率"));
        File clip = File.createTempFile("filter-ab-input-", ".wav", cache);
        LocalAudio.Rendered first = null, second = null;
        boolean retained = false;
        try (ParcelFileDescriptor input = context.getContentResolver().openFileDescriptor(track.uri, "r");
             ParcelFileDescriptor output = ParcelFileDescriptor.open(clip, ParcelFileDescriptor.MODE_READ_WRITE)) {
            if (input == null) throw new IOException(UiStrings.t("无法打开音乐文件"));
            byte[] magic = new byte[4];
            if (android.system.Os.pread(input.getFileDescriptor(), magic, 0, 4, 0) != 4)
                throw new IOException(UiStrings.t("无法读取音乐文件"));
            String kind = new String(magic, java.nio.charset.StandardCharsets.US_ASCII);
            if (!(kind.equals("RIFF") || kind.equals("fLaC"))) throw new IOException(UiStrings.t("试听支持整数 WAV 或 FLAC"));
            long begin = track.isCueTrack() ? track.cueStart75 * format.rate / 75 : 0;
            long end = track.isCueTrack() && track.cueEnd75 >= 0 ? track.cueEnd75 * format.rate / 75 : format.frames;
            end = Math.min(end, format.frames);
            long count = Math.min(end - begin, format.rate * 4L);
            if (count < format.rate / 2L) throw new IOException(UiStrings.t("曲目有效片段太短"));
            long start = Math.min(end - count, begin + Math.max(0, position) * format.rate / 1000);
            NativeDsp.renderCuePcm(input.getFd(), output.getFd(), start, start + count, format.rate,
                    kind.equals("fLaC"), ignored -> {});
            JSONObject common = new JSONObject(ReplayGain.playback(context, track, effects, 0).toString());
            common.remove("phaseMix");
            common.remove("outputBits");
            common.remove("validBits");
            common.remove("dither");
            common.remove("noiseShaping");
            common.put("outputBits", 24).put("shaper", "none");
            first = audio.render(Uri.fromFile(clip), target, a, common);
            second = audio.render(Uri.fromFile(clip), target, b, common);
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            long frames = Math.multiplyExact(count, factor);
            Stats sa = measure(first, target, frames), sb = measure(second, target, frames);
            if (sa.rms <= 1e-7 || sb.rms <= 1e-7) throw new IOException(UiStrings.t("这个片段电平过低，无法可靠匹配"));
            if (sa.peak >= .99999 || sb.peak >= .99999) throw new IOException(UiStrings.t("某一滤波的片段已削波，请在音乐台降低增益"));
            trim(first, frames);
            trim(second, frames);
            double match = Math.min(sa.rms, sb.rms) * 0.25;
            Pair pair = new Pair(new Variant(first.wav, a, (float) (match / sa.rms)),
                    new Variant(second.wav, b, (float) (match / sb.rms)), target);
            retained = true;
            return pair;
        } finally {
            clip.delete();
            if (!retained) {
                if (first != null) first.wav.delete();
                if (second != null) second.wav.delete();
            }
        }
    }

    private static void trim(LocalAudio.Rendered result, long frames) throws IOException {
        try (RandomAccessFile wav = new RandomAccessFile(result.wav, "rw")) {
            PcmTrackOutput.Wave format = PcmTrackOutput.Wave.read(wav);
            if (format.offset != 44) throw new IOException(UiStrings.t("不支持当前试听 WAV 头"));
            long source = format.offset + result.facts.optLong("delayFrames") * format.frameBytes;
            long length = Math.multiplyExact(frames, format.frameBytes);
            byte[] buffer = new byte[8192];
            for (long at = 0; at < length; at += buffer.length) {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                int block = (int) Math.min(buffer.length, length - at);
                wav.seek(source + at);
                wav.readFully(buffer, 0, block);
                wav.seek(format.offset + at);
                wav.write(buffer, 0, block);
            }
            wav.setLength(format.offset + length + (length & 1));
            if ((length & 1) != 0) { wav.seek(format.offset + length); wav.write(0); }
            wav.seek(4);
            wav.writeInt(Integer.reverseBytes((int) (wav.length() - 8)));
            wav.seek(40);
            wav.writeInt(Integer.reverseBytes((int) length));
        }
    }

    private static Stats measure(LocalAudio.Rendered result, int rate, long count) throws IOException {
        try (RandomAccessFile wav = new RandomAccessFile(result.wav, "r")) {
            PcmTrackOutput.Wave format = PcmTrackOutput.Wave.read(wav);
            long delay = Math.max(0, result.facts.optLong("delayFrames"));
            if (format.rate != rate || format.bits != 24 || format.frames < delay + count)
                throw new IOException(UiStrings.t("滤波试听格式或范围不一致"));
            wav.seek(format.offset + delay * format.frameBytes);
            int channels = format.channels;
            double sum = 0, peak = 0;
            byte[] buffer = new byte[1024 * channels * 3];
            long samples = count * channels;
            for (long i = 0; i < samples;) {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                int block = (int) Math.min(samples - i, 1024L * channels);
                wav.readFully(buffer, 0, block * 3);
                for (int sample = 0; sample < block * 3; sample += 3) {
                    double value = ((buffer[sample] & 255) | ((buffer[sample + 1] & 255) << 8)
                            | (buffer[sample + 2] << 16)) / 8388608.0;
                    sum += value * value;
                    peak = Math.max(peak, Math.abs(value));
                }
                i += block;
            }
            return new Stats(Math.sqrt(sum / samples), peak);
        }
    }

    private static final class Stats {
        final double rms, peak;
        Stats(double rms, double peak) { this.rms = rms; this.peak = peak; }
    }
}
