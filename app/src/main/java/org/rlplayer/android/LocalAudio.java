package org.rlplayer.android;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.File;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import android.system.Os;
import android.system.OsConstants;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

final class LocalAudio {
    static final long MAX_RIFF_BYTES = 0xffffffffL + 8;
    private final ContentResolver resolver;
    private final File cacheDir;
    private final Context playbackContext;

    LocalAudio(ContentResolver resolver, File cacheDir) {
        this(resolver, cacheDir, null);
    }

    LocalAudio(Context context, File cacheDir) {
        this(context.getContentResolver(), cacheDir, context.getApplicationContext());
    }

    private LocalAudio(ContentResolver resolver, File cacheDir, Context playbackContext) {
        this.resolver = resolver;
        this.cacheDir = cacheDir;
        this.playbackContext = playbackContext;
    }

    int sourceRate(Uri uri) {
        try (InputStream stream = resolver.openInputStream(uri)) {
            if (stream == null) return 0;
            DataInputStream input = new DataInputStream(new java.io.BufferedInputStream(stream));
            int type = input.readInt();
            if (type == 0x44534420 || type == 0x46524d38) {
                DsdSource dsd = sourceDsd(uri);
                return dsd == null ? 0 : dsd.pcmRate;
            }
            if (type == 0x664c6143 && (input.readInt() & 0x7fffffff) == 34 && input.skipBytes(10) == 10) {
                return (int) (input.readLong() >>> 44);
            }
            if (type != 0x52494646) return 0;
            input.readInt();
            if (input.readInt() != 0x57415645) return 0;
            int remaining = 1024 * 1024;
            boolean floating = false;
            while (remaining >= 16) {
                int chunk = input.readInt();
                int bytes = Integer.reverseBytes(input.readInt());
                if (bytes < 0) return 0;
                if (chunk == 0x666d7420 && bytes >= 16) {
                    input.readInt();
                    return Integer.reverseBytes(input.readInt());
                }
                remaining -= 8;
                if (bytes > remaining - (bytes & 1)) return 0;
                int padded = bytes + (bytes & 1);
                if (input.skipBytes(padded) != padded) return 0;
                remaining -= padded;
            }
        } catch (IOException | SecurityException ignored) {
            // Rate detection guides the menu. The renderer still validates the full file.
        }
        return 0;
    }

    static boolean isDsd64Source(MusicLibrary.Track track) {
        return track != null && track.sourceDsdLevel == 64
                && (track.sourceDsdRate == 2_822_400 || track.sourceDsdRate == 3_072_000);
    }

    static boolean supportsDsd64Conversion(int multiple) {
        return multiple == 128 || multiple == 256 || multiple == 512 || multiple == 1024;
    }

    static int higherDsdLevel(int sourceLevel, int requestedLevel) {
        return sourceLevel >= 1024 ? 0 : Math.max(sourceLevel * 2, requestedLevel);
    }

    static final class DsdSource {
        final String format;
        final int dsdRate, pcmRate, level, channels;
        final long frames;

        DsdSource(JSONObject source) throws Exception {
            format = source.getString("sourceFormat");
            dsdRate = source.getInt("sourceDsdRate");
            pcmRate = source.getInt("decodedPcmRate");
            level = source.getInt("sourceDsdLevel");
            channels = source.getInt("channels");
            frames = source.getLong("sourceDsdFrames");
        }
    }

    static final class PcmSource {
        final int rate, channels, bits, channelMask;
        final long frames;
        final boolean floating;
        PcmSource(int rate, int channels, int bits, long frames) {
            this(rate, channels, bits, frames, false);
        }

        PcmSource(int rate, int channels, int bits, long frames, boolean floating) {
            this(rate, channels, bits, frames, floating, 0);
        }

        PcmSource(int rate, int channels, int bits, long frames, boolean floating, int channelMask) {
            this.rate = rate; this.channels = channels; this.bits = bits; this.frames = frames;
            this.floating = floating;
            this.channelMask = channelMask;
        }
    }

    PcmSource sourcePcm(Uri uri) {
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) return null;
            DataInputStream stream = new DataInputStream(new java.io.BufferedInputStream(in));
            int magic = stream.readInt();
            if (magic == 0x664c6143 && (stream.readInt() & 0x7fffffff) == 34 && stream.skipBytes(10) == 10) {
                long packed = stream.readLong();
                int channels = (int) ((packed >>> 41) & 7) + 1;
                return new PcmSource((int) (packed >>> 44), channels,
                        (int) ((packed >>> 36) & 31) + 1, packed & 0xfffffffffL, false,
                        channels == 6 ? 0x3f : channels == 8 ? 0x63f : 0);
            }
            if (magic != 0x52494646) return null;
            stream.readInt();
            if (stream.readInt() != 0x57415645) return null;
            int channels = 0, rate = 0, bits = 0, stride = 0, remaining = 1024 * 1024;
            int[] mask = {0};
            boolean floating = false;
            while (remaining >= 16) {
                int chunk = stream.readInt();
                long bytes = Integer.toUnsignedLong(Integer.reverseBytes(stream.readInt()));
                remaining -= 8;
                if (chunk == 0x64617461 && stride > 0)
                    return new PcmSource(rate, channels, bits, bytes / stride, floating, mask[0]);
                if (chunk == 0x666d7420 && bytes >= 16) {
                    int format = Short.toUnsignedInt(Short.reverseBytes(stream.readShort()));
                    channels = Short.toUnsignedInt(Short.reverseBytes(stream.readShort()));
                    rate = Integer.reverseBytes(stream.readInt());
                    stream.readInt();
                    stride = Short.toUnsignedInt(Short.reverseBytes(stream.readShort()));
                    bits = Short.toUnsignedInt(Short.reverseBytes(stream.readShort()));
                    int consumed = format == 0xfffe ? 40 : 16;
                    format = WaveSampleFormat.resolve(stream, format, bytes, bits, value -> mask[0] = value);
                    floating = format == 3;
                    if (format != 1 && !floating) return null;
                    bytes -= consumed;
                    remaining -= consumed;
                }
                long padded = bytes + (bytes & 1);
                if (padded > remaining || stream.skipBytes((int) padded) != padded) return null;
                remaining -= (int) padded;
            }
        } catch (IOException | SecurityException ignored) {}
        return null;
    }

    DsdSource sourceDsd(Uri uri) {
        try (ParcelFileDescriptor in = resolver.openFileDescriptor(uri, "r")) {
            if (in == null) return null;
            String result = NativeDsp.probeDsd(in.getFd());
            return result == null ? null : new DsdSource(new JSONObject(result));
        } catch (Exception ignored) {
            return null;
        }
    }

    static final class Rendered {
        final File wav;
        final JSONObject facts;
        final int flacBits;

        Rendered(File wav, JSONObject facts, int flacBits) {
            this.wav = wav;
            this.facts = facts;
            this.flacBits = flacBits;
        }
    }

    Rendered render(Uri uri, int rate, String preset) throws Exception {
        return render(uri, rate, preset, null);
    }

    Rendered render(Uri uri, int rate, String preset, JSONObject effects) throws Exception {
        return renderInternal(uri, rate, preset, effects, 0);
    }

    Rendered renderDsf(Uri uri) throws Exception {
        return renderDsd(uri, 64);
    }

    Rendered renderDsd(Uri uri, int multiple) throws Exception {
        return renderDsd(uri, multiple, (String) null);
    }

    Rendered renderDsd(Uri uri, int multiple, String sdmPreset) throws Exception {
        return renderDsd(uri, multiple, new JSONObject().put("sdmPreset", sdmPreset == null ? "" : sdmPreset));
    }

    Rendered renderDsd(Uri uri, int multiple, JSONObject effects) throws Exception {
        if (multiple < 64 || multiple > 1024 || (multiple & (multiple - 1)) != 0) {
            throw new IOException(UiStrings.t("DSF 导出倍率不受支持"));
        }
        JSONObject offline = StudioBank.dsdEffects(effects);
        offline.remove("sdmExecution");
        return renderInternal(uri, 0, null, offline, multiple);
    }

    static boolean incompatibleDsdConversionEffects(JSONObject effects) {
        try {
            JSONObject conversion = StudioBank.dsdEffects(effects);
            conversion.remove("pcmBackend");
            conversion.remove("sdmExecution");
            return StudioBank.requiresDsp(conversion);
        } catch (org.json.JSONException malformed) {
            return true;
        }
    }

    private Rendered renderDsdFromSource(int inputFd, int multiple, JSONObject effects) throws Exception {
        if (incompatibleDsdConversionEffects(effects))
            throw new IOException(UiStrings.t("DSD 至 DSD 使用专用滤波链，请关闭 PCM 音效与手动分级"));
        String header = NativeDsp.probeDsd(inputFd);
        if (header == null || header.isEmpty()) throw new IOException(UiStrings.t("无法识别 DSF／DFF 格式"));
        DsdSource original = new DsdSource(new JSONObject(header));
        if (original.level != 64 || !supportsDsd64Conversion(multiple)
                || original.channels < 1 || original.channels > 2)
            throw new IOException(UiStrings.t("DSD 重调制支持单／双声道 DSD64 到同族 DSD128、256、512 或 1024"));
        checkCapacity(original.frames, original.dsdRate, 0, original.channels, 1, multiple / 64);
        File output = File.createTempFile("remodulated-", ".dsf", cacheDir);
        boolean complete = false;
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE)) {
            JSONObject facts = new JSONObject(NativeDsp.transcodeDsd(inputFd, fd.getFd(), multiple,
                    StudioBank.option(effects, "sdmModulator"), StudioBank.option(effects, "sdmDither")));
            if (!facts.optBoolean("ok") || output.length() != facts.getLong("fileBytes")
                    || facts.optInt("dsdLevel") != multiple || facts.optInt("sourceDsdRate") != original.dsdRate
                    || facts.optInt("dsdRate") != original.dsdRate / 64 * multiple
                    || facts.optLong("outputFrames") != Math.multiplyExact(original.frames, multiple / 64))
                throw new IOException(UiStrings.t("DSD 重调制输出不完整或与目标位率不符"));
            complete = true;
            return new Rendered(output, facts, 0);
        } finally {
            if (!complete) output.delete();
        }
    }

    private static boolean usesDirectDsdConversion(int inputFd, int multiple, JSONObject effects) throws Exception {
        if (!supportsDsd64Conversion(multiple) || incompatibleDsdConversionEffects(effects)) return false;
        String header = NativeDsp.probeDsd(inputFd);
        return header != null && !header.isEmpty() && new DsdSource(new JSONObject(header)).level == 64;
    }

    private Rendered renderInternal(Uri uri, int rate, String preset, JSONObject effects, int dsdMultiple)
            throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("音频处理已取消"));
        PcmSource source = sourcePcm(uri);
        if (source != null && source.frames > 0 && source.rate > 0) {
            int outputBits = effects == null || effects.optInt("outputBits", 0) == 0 ? (source.floating ? 32 : source.bits) : effects.optInt("outputBits");
            if (dsdMultiple == 0 || !needsDsdPcmPreparation(source))
                checkCapacity(source.frames, source.rate, rate, source.channels, outputBits, dsdMultiple);
        }
        boolean dsd = dsdMultiple != 0;
        if (dsd) {
            int magic = sourceMagic(uri);
            if (magic == 0x44534420 || magic == 0x46524d38) {
                try (ParcelFileDescriptor fd = seekable(uri)) {
                    if (fd != null && usesDirectDsdConversion(fd.getFd(), dsdMultiple, effects))
                        return renderDsdFromSource(fd.getFd(), dsdMultiple, effects);
                }
            }
        }
        File input = stage(uri, MAX_RIFF_BYTES);
        File decoded = null;
        File normalized = null;
        File result = null;
        int flacBits = 0;
        JSONObject dsdSource = null;
        try {
            if (FlacPcm.isFlac(input)) {
                decoded = File.createTempFile("decoded-", ".wav", cacheDir);
                flacBits = FlacPcm.decode(input, decoded);
            } else if (hasDsdMagic(input)) {
                decoded = File.createTempFile("decoded-dsd-", ".wav", cacheDir);
                try (ParcelFileDescriptor in = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY);
                     ParcelFileDescriptor out = ParcelFileDescriptor.open(decoded, ParcelFileDescriptor.MODE_READ_WRITE)) {
                    if (dsd && usesDirectDsdConversion(in.getFd(), dsdMultiple, effects))
                        return renderDsdFromSource(in.getFd(), dsdMultiple, effects);
                    dsdSource = new JSONObject(NativeDsp.decodeDsdPcm(in.getFd(), out.getFd(), dsd));
                    if (dsd && dsdMultiple <= dsdSource.getInt("sourceDsdLevel"))
                        throw new IOException(UiStrings.t("目标 DSD 倍率必须高于音源。"));
                }
            }
            File pcm = decoded == null ? input : decoded;
            PcmSource originalPcm = readPcmFile(pcm);
            int clock=OutputPolicy.target(effects,originalPcm.rate);
            if(clock<0)throw new IOException("目标采样率不可用");
            if(!dsd&&clock>0){
                if(clock!=originalPcm.rate || originalPcm.channels>2){
                    try(var in=ParcelFileDescriptor.open(pcm,ParcelFileDescriptor.MODE_READ_ONLY)){
                        normalized=prepareClock(in,originalPcm,clock,flacBits>0||dsdSource!=null);
                    }
                    pcm=normalized;
                }
                rate=0;
            }
            if (dsd && needsDsdPcmPreparation(originalPcm)) {
                try (ParcelFileDescriptor in = ParcelFileDescriptor.open(pcm, ParcelFileDescriptor.MODE_READ_ONLY)) {
                    normalized = prepareDsdPcm(in, originalPcm, flacBits > 0);
                }
                pcm = normalized;
            }
            try (RandomAccessFile handle = new RandomAccessFile(pcm, "r")) {
                PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.readInput(handle);
                if (dsd && (dsdExportMask(wave.rate, wave.channels) & (dsdMultiple / 64)) == 0) {
                    throw new IOException(UiStrings.f("该 PCM 采样率和声道组合没有已核验的 DSD%1$s 导出档", dsdMultiple));
                }
                int outputBits = effects == null || effects.optInt("outputBits", 0) == 0 ? (wave.floating ? 32 : wave.bits) : effects.optInt("outputBits");
                checkCapacity(wave.frames, wave.rate, rate, wave.channels, outputBits, dsdMultiple);
            }
            result = File.createTempFile("render-", dsd ? ".dsf" : ".wav", cacheDir);
            JSONObject facts;
            try (ParcelFileDescriptor in = ParcelFileDescriptor.open(pcm, ParcelFileDescriptor.MODE_READ_ONLY);
                 ParcelFileDescriptor out = ParcelFileDescriptor.open(result, ParcelFileDescriptor.MODE_READ_WRITE)) {
                facts = new JSONObject(renderNative(in.getFd(), out.getFd(), rate, preset, effects,
                        0, 0, dsdMultiple, null, null, null, 0, false));
            }
            if (!facts.optBoolean("ok")) throw new IOException(facts.optString("error", "引擎处理失败"));
            if (dsdSource != null) {
                for (String field : new String[]{"sourceFormat", "sourceDsdRate", "sourceDsdLevel", "decodedPcmRate"}) {
                    facts.put(field, dsdSource.get(field));
                }
            }
            if (normalized != null) facts.put("originalPcmRate", originalPcm.rate).put("originalPcmChannels", originalPcm.channels);
            Rendered finished = new Rendered(result, facts, flacBits);
            result = null;
            return finished;
        } finally {
            input.delete();
            if (decoded != null) decoded.delete();
            if (normalized != null) normalized.delete();
            if (result != null) result.delete();
        }
    }

    static final String DSD_MONITOR_GAIN_POLICY = "reference_headroom_linked_lookahead";

    interface SinkFormat {
        int[] choose(int preferredRate, int channels, int preferredBits, int sourceRate, int dsdMultiple) throws IOException;
    }

    static boolean canSeekWithoutHistory(JSONObject effects, int dsdMultiple) {
        if (dsdMultiple != 0) return false;
        if (effects == null) return true;
        if (effects.optBoolean("loudness") || effects.optInt("cleanup") != 0 || effects.has("headphoneIr")
                || !"off".equals(effects.optString("crossfeed", "off"))
                || !"none".equals(StudioBank.pcmShaper(effects)) || effects.optInt("validBits") != 0) return false;
        JSONObject headphone = effects.optJSONObject("headphoneEq");
        return !activeEq(effects.optJSONArray("eq")) && (headphone == null || !headphone.optBoolean("enabled")
                || !activeEq(headphone.optJSONArray("eq")));
    }

    private static boolean activeEq(JSONArray eq) {
        for (int i = 0; eq != null && i < eq.length(); i++) {
            JSONObject band = eq.optJSONObject(i);
            if (band != null && band.optBoolean("enabled", true) && band.optDouble("db") != 0.0) return true;
        }
        return false;
    }

    /** WAV providers with seekable descriptors go straight into the native block renderer. */
    Rendered renderStreaming(Uri uri, int target, String preset, JSONObject effects, int dsdMultiple,
                             Consumer<GrowingPcm> onBuffer) throws Exception {
        return renderStreaming(uri, target, preset, effects, dsdMultiple, onBuffer, 0, null);
    }

    Rendered renderStreaming(Uri uri, int target, String preset, JSONObject effects, int dsdMultiple,
                             Consumer<GrowingPcm> onBuffer, long startPositionMs, SinkFormat chooseFormat) throws Exception {
        return renderStreaming(uri, target, preset, effects, dsdMultiple, onBuffer, startPositionMs, chooseFormat, null);
    }

    Rendered renderPcDsd(Uri uri, PlaybackService.Processing options, JSONObject effects,
                         Consumer<GrowingPcm> onBuffer, long startPositionMs, SinkFormat chooseFormat) throws Exception {
        return renderStreaming(uri, 0, "", effects, 0, onBuffer, startPositionMs, chooseFormat, null, options);
    }

    Rendered streamRlNetPcm(Uri uri, MusicLibrary.Track track, PlaybackService.Processing options,
                            JSONObject effects, long startMs, Consumer<GrowingPcm> onBuffer) throws Exception {
        File staged = null, output = null;
        ParcelFileDescriptor input = null;
        GrowingPcm plan = null;
        try {
            input = seekable(uri);
            if (input == null) {
                staged = stage(uri, MAX_RIFF_BYTES);
                uri = Uri.fromFile(staged);
                input = ParcelFileDescriptor.open(staged, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            PcmSource source = sourcePcm(uri);
            if (source == null || source.frames <= 0)
                throw new IOException(UiStrings.t("RLNet 无法识别手机解码后的 PCM 格式"));
            int outputRate = options.destination(source.rate);
            int bits = effects.optInt("outputBits", source.floating ? 32 : source.bits);
            if (bits == 0) bits = source.floating ? 32 : source.bits;
            RlNetFrames format = new RlNetFrames(outputRate, bits, source.channels, 0);
            String preset = options.pcmPreset(source.rate, outputRate);
            long first = 0, end = source.frames;
            if (track.isCueTrack()) {
                if (track.sampleRate > 0 && track.sampleRate != source.rate)
                    throw new IOException(UiStrings.t("音源采样率与已扫描 CUE 不一致，请重扫目录"));
                CueTimeline timeline = new CueTimeline(java.util.Collections.singletonList(
                        new CueTimeline.Entry(0, track.cueStart75, track.cueEnd75)), source.rate, source.frames);
                first = timeline.sourceStart;
                end = timeline.sourceEnd;
            }
            long frames = Math.multiplyExact(end - first, outputRate) / source.rate;
            long start = Math.max(0, Math.min(frames - 1, startMs * outputRate / 1000));
            boolean flac = sourceMagic(uri) == 0x664c6143;
            int capacity = Math.multiplyExact(4, outputRate);
            checkCapacity(capacity, outputRate, outputRate, source.channels, bits, 0);
            output = File.createTempFile("rlnet-pcm-", ".ring", cacheDir);
            PcmTrackOutput.Wave wave = new PcmTrackOutput.Wave(source.channels, outputRate, bits, format.frameBytes, 44, frames);
            GrowingPcm stream = new GrowingPcm(output, wave, outputRate, 0, source.rate, end - first,
                    bits, effects.optInt("validBits", bits), source.rate, source.bits, flac ? "FLAC" : "WAV");
            stream.enableDsdStreaming(start, capacity);
            plan = stream;
            onBuffer.accept(stream);
            JSONObject facts;
            try (ParcelFileDescriptor out = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE)) {
                facts = new JSONObject(renderNative(input.getFd(), out.getFd(), outputRate == source.rate ? 0 : outputRate,
                        preset, effects, outputRate, bits, 0, stream::publish, stream::scan, stream::publishInitialFacts,
                        startMs, flac, capacity, start, stream::awaitDsdCapacity, first, end));
            }
            if (!facts.optBoolean("ok") || facts.optInt("outputRate") != outputRate
                    || facts.optInt("monitorBits") != bits || facts.optInt("channels") != source.channels
                    || facts.optLong("outputFrames") != stream.frames || stream.frames <= 0
                    || facts.optLong("monitorStartFrame", -1) != start
                    || output.length() > 44L + (long) capacity * format.frameBytes)
                throw new IOException(UiStrings.t("RLNet 生成的 PCM 与手机设置或传输帧数不一致"));
            stream.finish(facts);
            return new Rendered(output, facts, flac ? source.bits : 0);
        } catch (Exception failure) {
            if (plan != null) plan.fail(failure.getMessage() == null ? UiStrings.t("RLNet PCM 处理失败") : failure.getMessage());
            else if (output != null) output.delete();
            throw failure;
        } finally {
            try { if (input != null) input.close(); }
            finally { if (staged != null) staged.delete(); }
        }
    }

    void decodeDsd(Uri uri, File output, boolean familyBaseRate) throws Exception {
        File staged = null;
        ParcelFileDescriptor input = null;
        try {
            input = seekable(uri);
            if (input == null) {
                staged = stage(uri, MAX_RIFF_BYTES);
                input = ParcelFileDescriptor.open(staged, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            try (ParcelFileDescriptor out = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE)) {
                JSONObject facts = new JSONObject(NativeDsp.decodeDsdPcm(input.getFd(), out.getFd(), familyBaseRate));
                if (!facts.optBoolean("ok")) throw new IOException(UiStrings.t("RLNet 无法用手机引擎解码 DSD 音源"));
            }
        } finally {
            try { if (input != null) input.close(); }
            finally { if (staged != null) staged.delete(); }
        }
    }

    void streamRlNetDsdSource(Uri uri, DsdSource source, long startMs, Consumer<GrowingPcm> onBuffer) throws Exception {
        File staged = null, output = null;
        ParcelFileDescriptor input = null;
        GrowingPcm active = null;
        try {
            input = seekable(uri);
            if (input == null) {
                staged = stage(uri, MAX_RIFF_BYTES);
                input = ParcelFileDescriptor.open(staged, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            int rate = source.dsdRate / 32;
            RlNetFrames format = new RlNetFrames(rate, 32, source.channels, source.dsdRate);
            long frames = (source.frames + 31) / 32;
            long start = Math.max(0, Math.min(frames - 1, startMs * rate / 1000));
            int capacity = Math.multiplyExact(4, rate);
            checkCapacity(capacity, rate, rate, source.channels, 32, 0);
            output = File.createTempFile("rlnet-dsd-", ".ring", cacheDir);
            PcmTrackOutput.Wave wave = new PcmTrackOutput.Wave(source.channels, rate, 32, format.frameBytes, 44, frames);
            GrowingPcm stream = new GrowingPcm(output, wave, source.dsdRate, source.level, source.pcmRate,
                    source.frames, 1, 1, source.dsdRate, 1, source.format);
            stream.rawDsdWire = true;
            stream.enableDsdStreaming(start, capacity);
            active = stream;
            onBuffer.accept(stream);
            JSONObject facts;
            try (ParcelFileDescriptor out = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE)) {
                facts = new JSONObject(NativeDsdStream.renderRing(input.getFd(), out.getFd(), 0, rate, 32,
                        "", "", "raw-dsd-source", start, capacity, stream::awaitDsdCapacity,
                        stream::publishDsdBlock, null));
            }
            if (!facts.optBoolean("ok") || !facts.optBoolean("rawDsdWire")
                    || facts.optInt("generatedDsdRate") != source.dsdRate || stream.frames != frames - start
                    || facts.optLong("outputFrames") != stream.frames
                    || output.length() > 44L + (long) capacity * format.frameBytes)
                throw new IOException(UiStrings.t("RLNet 的原生 DSD 字节数与源不一致"));
            stream.finish(facts);
        } catch (Exception failure) {
            if (active != null) active.fail(failure.getMessage() == null ? UiStrings.t("RLNet 读取原生 DSD 失败") : failure.getMessage());
            else if (output != null) output.delete();
            throw failure;
        } finally {
            try { if (input != null) input.close(); }
            finally { if (staged != null) staged.delete(); }
        }
    }

    Rendered streamPcmDsdUsb(Uri uri, MusicLibrary.Track track, int multiple, JSONObject effects,
                             CueBuffer onBuffer, long startPositionMs, UsbPlaybackTarget usb,
                             java.util.List<CueTimeline.Entry> entries) throws Exception {
        return streamPcmDsdWire(uri, track, multiple, effects, onBuffer, startPositionMs, usb, entries);
    }

    Rendered streamPcmDsdWire(Uri uri, MusicLibrary.Track track, int multiple, JSONObject effects,
                              CueBuffer onBuffer, long startPositionMs, UsbPlaybackTarget usb,
                              java.util.List<CueTimeline.Entry> entries) throws Exception {
        File staged = null, output = null, decodedPcm = null, normalized = null;
        ParcelFileDescriptor input = null;
        GrowingPcm plan = null;
        try {
            input = seekable(uri);
            if (input == null) {
                staged = stage(uri, MAX_RIFF_BYTES);
                uri = Uri.fromFile(staged);
                input = ParcelFileDescriptor.open(staged, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            PcmSource source = sourcePcm(uri);
            int originalRate = source == null ? 0 : source.rate;
            if (needsDsdPcmPreparation(source)) {
                boolean isFlac = sourceMagic(uri) == 0x664c6143;
                if (isFlac) {
                    if (staged == null) staged = stage(uri, MAX_RIFF_BYTES);
                    decodedPcm = File.createTempFile("dsd-wire-source-", ".wav", cacheDir);
                    FlacPcm.decode(staged, decodedPcm);
                    input.close();
                    input = ParcelFileDescriptor.open(decodedPcm, ParcelFileDescriptor.MODE_READ_ONLY);
                }
                normalized = prepareDsdPcm(input, source, isFlac);
                input.close();
                input = ParcelFileDescriptor.open(normalized, ParcelFileDescriptor.MODE_READ_ONLY);
                source = sourcePcm(Uri.fromFile(normalized));
            }
            if (source == null || source.channels != 2 || (source.rate != 44100 && source.rate != 48000)
                    || (dsdExportMask(source.rate, source.channels) & (multiple / 64)) == 0)
                throw new IOException(UiStrings.t("原生 DSD 输出需要 44.1 或 48 kHz 的双声道 PCM，以及受支持的 DSD 倍率"));
            byte[] signature = new byte[4];
            boolean flac = Os.pread(input.getFileDescriptor(), signature, 0, signature.length, 0) == 4
                    && signature[0] == 'f' && signature[1] == 'L' && signature[2] == 'a' && signature[3] == 'C';
            long first = 0, end = source.frames;
            CueTimeline transportTimeline = null;
            if (track.isCueTrack()) {
                if (track.sampleRate > 0 && track.sampleRate != originalRate)
                    throw new IOException(UiStrings.t("音源采样率与已扫描 CUE 不一致，请重扫目录"));
                if (entries.isEmpty()) throw new IOException(UiStrings.t("缺少 CUE 分轨播放范围"));
                CueTimeline timeline = new CueTimeline(entries, source.rate, source.frames);
                first = timeline.sourceStart;
                end = timeline.sourceEnd;
            }
            int target = Math.multiplyExact(source.rate, multiple), transport = target / 32;
            if (usb != null && !usb.dsdRate(target))
                throw new IOException(UiStrings.t("当前 USB DAC 不接受所选的原生 DSD 倍率"));
            long exact = Math.multiplyExact(end - first, multiple);
            long words = exact / 32;
            if (track.isCueTrack()) {
                // CUE ticks land on exact source frames for the 44.1/48 kHz families.
                long totalTransportFrames = Math.multiplyExact(source.frames, multiple / 32);
                transportTimeline = new CueTimeline(entries, transport, totalTransportFrames);
                if (transportTimeline.totalFrames() != words)
                    throw new IOException(UiStrings.t("CUE 分轨与 DSD 传输帧未对齐"));
            }
            if (words <= 0) throw new IOException(UiStrings.t("PCM 音源没有可转换的样本"));
            long startFrame = transportTimeline == null ? Math.max(0, Math.min(words - 1, startPositionMs * transport / 1000))
                    : transportTimeline.frameForPosition(transportTimeline.firstIndex(), startPositionMs);
            int reserveSeconds = words <= transport * 15L ? 12 : 6;
            int ringFrames = Math.multiplyExact(transport, reserveSeconds);
            checkCapacity(ringFrames, transport, transport, 2, 32, 0);
            output = File.createTempFile("pcm-native-dsd-", ".raw-dsd", cacheDir);
            PcmTrackOutput.Wave wave = new PcmTrackOutput.Wave(2, transport, 32, 8, 44, words);
            plan = new GrowingPcm(output, wave, target, multiple, source.rate, end - first,
                    1, 1, source.rate, source.bits, flac ? "FLAC" : "WAV");
            plan.rawDsdWire = true;
            plan.enableDsdStreaming(startFrame, ringFrames);
            GrowingPcm active = plan;
            onBuffer.ready(transportTimeline, active);
            JSONObject facts;
            boolean prioritize = multiple >= 256 && !"reference".equals(StudioBank.sdmExecution(effects));
            try (AudioWorkerPriority priority = new AudioWorkerPriority(prioritize);
                 ParcelFileDescriptor out = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE)) {
                facts = new JSONObject(renderNative(input.getFd(), out.getFd(), 0, "", effects, transport,
                        32, multiple, active::publishDsdBlock, null, active::publishInitialFacts, 0, flac,
                        ringFrames, startFrame, active::awaitDsdCapacity, first, end));
            }
            if (!facts.optBoolean("ok") || !facts.optBoolean("rawDsdWire")
                    || facts.optLong("generatedDsdFrames") != exact || facts.optInt("generatedDsdRate") != target
                    || active.frames != words - startFrame || output.length() > 44L + ringFrames * 8L)
                throw new IOException(UiStrings.t("原生 DSD 位流或长度与计划不一致"));
            active.finish(facts);
            return new Rendered(output, facts, flac ? source.bits : 0);
        } catch (Exception failure) {
            if (plan != null) plan.fail(failure.getMessage() == null ? UiStrings.t("PCM 转原生 DSD 失败") : failure.getMessage());
            else if (output != null) output.delete();
            throw failure;
        } finally {
            try { if (input != null) input.close(); }
            finally {
                if (staged != null) staged.delete();
                if (decodedPcm != null) decodedPcm.delete();
                if (normalized != null) normalized.delete();
            }
        }
    }

    Rendered streamDsd64(Uri uri, int multiple, JSONObject effects, Consumer<GrowingPcm> onBuffer,
                         long startPositionMs, SinkFormat chooseFormat, boolean builtInSpeaker,
                         UsbPlaybackTarget nativeDsdUsb, boolean enableHints, boolean playWhenReady) throws Exception {
        return streamDsd64(uri, multiple, effects, onBuffer, startPositionMs, chooseFormat, builtInSpeaker,
                nativeDsdUsb, enableHints, playWhenReady, false);
    }

    Rendered streamDsd64RlNet(Uri uri, int multiple, JSONObject effects, Consumer<GrowingPcm> onBuffer,
                              long startPositionMs) throws Exception {
        return streamDsd64(uri, multiple, effects, onBuffer, startPositionMs, null, false, null,
                false, true, true);
    }

    private Rendered streamDsd64(Uri uri, int multiple, JSONObject effects, Consumer<GrowingPcm> onBuffer,
                                 long startPositionMs, SinkFormat chooseFormat, boolean builtInSpeaker,
                                 UsbPlaybackTarget nativeDsdUsb, boolean enableHints, boolean playWhenReady,
                                 boolean networkDsd) throws Exception {
        if (incompatibleDsdConversionEffects(effects))
            throw new IOException(UiStrings.t("DSD 重调制使用专用滤波链，请关闭 PCM 音效与手动分级"));
        File staged = null, output = null;
        ParcelFileDescriptor input = null;
        GrowingPcm plan = null;
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("音频处理已取消"));
            input = seekable(uri);
            if (input == null) {
                staged = stage(uri, MAX_RIFF_BYTES);
                input = ParcelFileDescriptor.open(staged, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            String header = NativeDsp.probeDsd(input.getFd());
            if (header == null || header.isEmpty()) throw new IOException(UiStrings.t("无法识别 DSD64 音源"));
            DsdSource source = new DsdSource(new JSONObject(header));
            if (source.level != 64 || !supportsDsd64Conversion(multiple) || source.channels < 1 || source.channels > 2)
                throw new IOException(UiStrings.t("实时重调制支持单／双声道 DSD64 到同族 DSD128、256、512 或 1024"));
            int family = source.dsdRate / 64;
            int target = Math.multiplyExact(family, multiple);
            boolean rawWire = nativeDsdUsb != null || networkDsd;
            if (networkDsd && source.channels != 2)
                throw new IOException(UiStrings.t("RLNet 原生 DSD 需要双声道音源"));
            if (nativeDsdUsb != null && (source.channels != 2 || !nativeDsdUsb.dsdRate(target)))
                throw new IOException(UiStrings.t("当前 USB DAC 不接受所选的双声道原生 DSD 倍率。"));
            int[] sink = rawWire ? new int[]{target / 32, 32}
                    : chooseFormat == null ? systemPcm(source.pcmRate, source.channels, 24)
                    : chooseFormat.choose(family * 16, source.channels, 32, family, 0);
            int monitor = sink[0], bits = sink[1];
            if (!rawWire && monitor != family && monitor != family * 2 && monitor != family * 4
                    && monitor != family * 8 && monitor != family * 16)
                throw new IOException(UiStrings.t("当前输出未接受 DSD 流式监听所需的同族 PCM"));
            long estimated = (Math.multiplyExact(source.frames, monitor) + source.dsdRate - 1) / source.dsdRate;
            long startFrame = Math.max(0, Math.min(estimated - 1,
                    (startPositionMs / 1000) * monitor + (startPositionMs % 1000) * monitor / 1000));
            int ringSeconds = rawWire ? 4 : 8;
            if (rawWire && multiple == 1024 && estimated - startFrame > 30L * monitor) {
                int extended = GrowingPcm.RAW_DSD_STARTUP_RING_SECONDS;
                long bytes = 44L + extended * (long) monitor * source.channels * (bits / 8);
                if (cacheDir.getUsableSpace() >= bytes) ringSeconds = extended;
            }
            int ringFrames = Math.multiplyExact(ringSeconds, monitor);
            checkCapacity(ringFrames, monitor, monitor, source.channels, bits, 0);
            output = File.createTempFile("monitor-dsd-stream-", rawWire ? ".raw-dsd" : ".pcm", cacheDir);
            PcmTrackOutput.Wave wave = new PcmTrackOutput.Wave(source.channels, monitor, bits, source.channels * bits / 8, 44, estimated);
            plan = new GrowingPcm(output, wave, target, multiple, source.pcmRate, source.frames,
                    1, 1, source.dsdRate, 1, source.format);
            plan.rawDsdWire = rawWire;
            plan.enableDsdStreaming(startFrame, ringFrames);
            if (nativeDsdUsb != null && multiple == 1024) {
                plan.dspHints = AndroidDspHints.forDsd(playbackContext, enableHints, plan);
                plan.setHintPlaying(playWhenReady);
            }
            GrowingPcm active = plan;
            JSONObject facts;
            String backend = effects.optString("pcmBackend", "cpu");
            if (rawWire) {
                backend = "raw-dsd-" + backend;
            } else if (builtInSpeaker && chooseFormat == null && ("auto".equals(backend) || "cpu".equals(backend))) {
                backend += "-built-in-speaker";
            }
            boolean prioritize = rawWire && multiple == 1024;
            boolean gpuTrial = prioritize && !networkDsd && "raw-dsd-adreno".equals(backend);
            if (gpuTrial) active.enableRawDsdGpuStartTrial();
            onBuffer.accept(active);
            try (AudioWorkerPriority priority = new AudioWorkerPriority(prioritize);
                 ParcelFileDescriptor out = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE)) {
                try {
                    facts = renderDsd64Ring(input.getFd(), out.getFd(), multiple, effects, monitor, bits,
                            backend, startFrame, ringFrames, active, false);
                } catch (GrowingPcm.RetryRawDsdWithCpu slowGpu) {
                    if (!gpuTrial || Thread.currentThread().isInterrupted()) throw slowGpu;
                    active.resetForRawDsdCpuRetry();
                    facts = renderDsd64Ring(input.getFd(), out.getFd(), multiple, effects, monitor, bits,
                            "raw-dsd-cpu", startFrame, ringFrames, active, true);
                }
            }
            long rendered = estimated - startFrame;
            if (!facts.optBoolean("ok") || facts.optInt("monitorRate") != monitor || facts.optInt("monitorBits") != bits
                    || facts.optBoolean("monitorAntiAliased") == rawWire
                    || facts.optBoolean("rawDsdWire") != rawWire || facts.optInt("generatedDsdRate") != target
                    || facts.optLong("generatedDsdFrames") != Math.multiplyExact(source.frames, multiple / 64)
                    || facts.optLong("monitorStartFrame", -1) != startFrame
                    || rendered != active.frames || rendered <= 0 || output.length() > 44L + ringFrames * wave.frameBytes)
                throw new IOException(UiStrings.f("流式监听 PCM 的帧数、环形容量或输出格式与计划不符 %1$s", facts));
            facts.put("outputFrames", rendered);
            active.finish(facts);
            return new Rendered(output, facts, 0);
        } catch (Exception failure) {
            if (plan != null) plan.fail(failure.getMessage() == null ? UiStrings.t("流式 DSD 转换失败") : failure.getMessage());
            else if (output != null) output.delete();
            throw failure;
        } finally {
            try { if (input != null) input.close(); }
            finally { if (staged != null) staged.delete(); }
        }
    }

    private static JSONObject renderDsd64Ring(int input, int output, int multiple, JSONObject effects,
                                                int rate, int bits, String backend, long start, int capacity,
                                                GrowingPcm active, boolean retry) throws Exception {
        DspHintSession hints = active.dspHints;
        if (retry && hints != null) hints.restartPass();
        JSONObject finalFacts;
        String exit = "render_interrupted_or_failed";
        try {
            finalFacts = new JSONObject(NativeDsdStream.renderHintedRing(input, output, multiple, rate, bits,
                    StudioBank.option(effects, "sdmModulator"), StudioBank.option(effects, "sdmDither"),
                    backend, StudioBank.sdmExecution(effects), start, capacity, active::awaitDsdCapacity,
                    active::publishDsdBlock, json -> {
                        if (!retry) active.publishInitialFacts(json);
                        else try {
                            active.publishInitialFacts(cpuRetryFacts(new JSONObject(json)).toString());
                        } catch (org.json.JSONException malformed) {
                            throw new IllegalStateException(UiStrings.t("无法读取 CPU 回退事实"), malformed);
                        }
                    }, !retry && "raw-dsd-adreno".equals(backend) && multiple == 1024
                            ? active::preferCpuDsdInterpolation : null, hints != null && hints.canMeasure() ? hints : null));
            exit = "render_finished";
        } finally {
            if (hints != null) hints.endPass(exit);
        }
        if (hints != null) finalFacts.put("adpf", AndroidDspHints.json(hints.facts()));
        return retry ? cpuRetryFacts(finalFacts) : finalFacts;
    }

    private static JSONObject cpuRetryFacts(JSONObject facts) throws org.json.JSONException {
        return facts.put("requestedBackend", "adreno").put("gpuFallbackReason", "raw_dsd_gpu_sustained_throughput");
    }

    Rendered monitorConvertedDsd(Rendered converted, Consumer<GrowingPcm> onBuffer,
                                 SinkFormat chooseFormat) throws Exception {
        return renderStreaming(Uri.fromFile(converted.wav), 0, "", new JSONObject(), 0, onBuffer, 0,
                chooseFormat, converted.facts);
    }

    interface CueBuffer {
        void ready(CueTimeline timeline, GrowingPcm stream);
    }

    Rendered renderCue(Uri uri, java.util.List<CueTimeline.Entry> entries, long positionMs, CueBuffer onBuffer)
            throws Exception {
        int magic = sourceMagic(uri);
        boolean flac = magic == 0x664c6143;
        PcmSource format = sourcePcm(uri);
        if ((!flac && magic != 0x52494646) || format == null || format.floating || format.channels < 1
                || format.channels > 2 || (format.bits != 16 && format.bits != 24 && format.bits != 32)
                || (flac && format.bits == 32))
            throw new IOException(UiStrings.t("CUE 分轨试听支持双声道或单声道整数 WAV / 16 或 24 位 FLAC"));
        CueTimeline timeline = new CueTimeline(entries, format.rate, format.frames);
        long start = timeline.frameForPosition(timeline.firstIndex(), positionMs);
        try {
            checkCueCapacity(timeline.totalFrames() - start, format);
        } catch (IOException combinedTooLarge) {
            if (entries.size() == 1) throw combinedTooLarge;
            timeline = new CueTimeline(java.util.Collections.singletonList(entries.get(0)), format.rate, format.frames);
            start = timeline.frameForPosition(timeline.firstIndex(), positionMs);
            checkCueCapacity(timeline.totalFrames() - start, format);
        }
        try (ParcelFileDescriptor in = seekable(uri)) {
            if (in == null) throw new IOException(UiStrings.t("该 CUE 音源无法直接定位到采样，请从可读音乐目录打开"));
            File pcm = File.createTempFile("monitor-cue-", ".wav", cacheDir);
            PcmTrackOutput.Wave wave = new PcmTrackOutput.Wave(format.channels, format.rate, format.bits,
                    format.channels * (format.bits / 8), 44, timeline.totalFrames());
            GrowingPcm plan = new GrowingPcm(pcm, wave, format.rate, 0, format.rate, timeline.totalFrames(),
                    format.bits, format.bits, format.rate, format.bits, flac ? "FLAC" : "WAV");
            boolean handedOff = false;
            try {
                plan.publishInitialFacts(new JSONObject().put("ok", true).put("monitorRate", wave.rate)
                        .put("monitorBits", wave.bits).put("monitorStartFrame", start)
                        .put("inputSampleFormat", "pcm_int" + format.bits).toString());
                onBuffer.ready(timeline, plan);
                handedOff = true;
                try (ParcelFileDescriptor out = ParcelFileDescriptor.open(pcm, ParcelFileDescriptor.MODE_READ_WRITE)) {
                    JSONObject facts = new JSONObject(NativeDsp.renderCuePcm(in.getFd(), out.getFd(),
                            timeline.sourceStart + start, timeline.sourceEnd, wave.rate, flac, plan::publish));
                    if (!facts.optBoolean("ok") || facts.optLong("outputFrames") != timeline.totalFrames() - start
                            || facts.optLong("outputFrames") != plan.frames || facts.optInt("monitorRate") != wave.rate
                            || facts.optInt("monitorBits") != wave.bits || facts.optInt("channels") != wave.channels)
                        throw new IOException(UiStrings.t("CUE 音频实际样本范围与播放计划不一致"));
                    facts.put("monitorStartFrame", start).put("inputSampleFormat", "pcm_int" + format.bits);
                    plan.finish(facts);
                    return new Rendered(pcm, facts, flac ? format.bits : 0);
                }
            } catch (Exception error) {
                plan.fail(error.getMessage() == null ? UiStrings.t("无法读取 CUE 分段") : error.getMessage());
                if (!handedOff) pcm.delete();
                throw error;
            }
        }
    }

    private void checkCueCapacity(long frames, PcmSource source) throws IOException {
        long bytes = outputBytesFloor(frames, source.rate, source.rate, source.channels, source.bits, 0);
        if (bytes > MAX_RIFF_BYTES || cacheDir.getUsableSpace() < bytes)
            throw new IOException(UiStrings.t("此 CUE 分轨的临时 PCM 超出 WAV 容量或手机可用缓存空间"));
    }

    private Rendered renderStreaming(Uri uri, int target, String preset, JSONObject effects, int dsdMultiple,
                                     Consumer<GrowingPcm> onBuffer, long startPositionMs, SinkFormat chooseFormat,
                                     JSONObject conversion) throws Exception {
        return renderStreaming(uri, target, preset, effects, dsdMultiple, onBuffer, startPositionMs, chooseFormat, conversion, null);
    }

    private Rendered renderStreaming(Uri uri, int target, String preset, JSONObject effects, int dsdMultiple,
                                     Consumer<GrowingPcm> onBuffer, long startPositionMs, SinkFormat chooseFormat,
                                     JSONObject conversion, PlaybackService.Processing pcDsd) throws Exception {
        ParcelFileDescriptor pfd = null;
        File staged = null, decoded = null, output = null, normalized = null;
        GrowingPcm active = null;
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(UiStrings.t("音频处理已取消"));
            PcmSource format;
            int magic;
            JSONObject dsdSource = null;
            if (pcDsd != null) {
                pfd = seekable(uri);
                if (pfd == null) throw new IOException(UiStrings.t("无法读取电脑音频，请检查电脑连接"));
                String probe = NativeDsp.probeDsd(pfd.getFd());
                if (probe == null || probe.isEmpty()) throw new IOException(UiStrings.t("无法读取电脑音频，请检查电脑连接"));
                dsdSource = new JSONObject(probe);
                DsdSource dsd = new DsdSource(dsdSource);
                format = new PcmSource(dsd.pcmRate, dsd.channels, 32, dsdSource.getLong("outputFrames"));
                int requested = pcDsd.destination(format.rate);
                if (requested <= 0 || requested > PlaybackService.MAX_NATIVE_RATE)
                    throw new IOException(UiStrings.t("目标采样率超出当前音频引擎范围"));
                preset = pcDsd.pcmPreset(format.rate, requested);
                target = requested == format.rate ? 0 : requested;
                magic = 0;
            } else {
                format = sourcePcm(uri);
                magic = sourceMagic(uri);
            }
            boolean directFlac = magic == 0x664c6143 && !effects.has("clockRate") && dsdMultiple == 0 && format != null && format.frames > 0
                    && (format.bits == 16 || format.bits == 24) && format.channels > 0 && format.channels <= 2;
            if (format != null && format.frames > 0 && (magic == 0x52494646 || directFlac)) pfd = seekable(uri);
            directFlac &= pfd != null;
            int flacBits = 0;
            if (directFlac) flacBits = format.bits;
            int[] convertedSink = null;
            if (pfd == null) {
                File input;
                if (conversion != null) {
                    input = new File(uri.getPath());
                } else {
                    staged = stage(uri, MAX_RIFF_BYTES);
                    input = staged;
                }
                if (FlacPcm.isFlac(input)) {
                    decoded = File.createTempFile("play-flac-", ".wav", cacheDir);
                    flacBits = FlacPcm.decode(input, decoded);
                    input = decoded;
                } else if (hasDsdMagic(input)) {
                    if (conversion != null) {
                        DsdSource generated = sourceDsd(uri);
                        if (generated == null || generated.level != conversion.optInt("dsdLevel")
                                || generated.dsdRate != conversion.optInt("dsdRate")
                                || generated.channels != conversion.optInt("channels")
                                || generated.frames != conversion.optLong("outputFrames"))
                            throw new IOException(UiStrings.t("无法核对所生成的 DSD 文件"));
                        long pcmFrames = (Math.multiplyExact(generated.frames, (long) generated.pcmRate)
                                + generated.dsdRate - 1) / generated.dsdRate;
                        convertedSink = chooseFormat == null ? systemPcm(generated.pcmRate, generated.channels, 32)
                                : chooseFormat.choose(generated.pcmRate, generated.channels, 32, generated.pcmRate, 0);
                        checkCapacity(pcmFrames, generated.pcmRate, generated.pcmRate, generated.channels, 32, 0);
                        checkCapacity(pcmFrames, generated.pcmRate, convertedSink[0], generated.channels, convertedSink[1], 0);
                        long decodedBytes = outputBytesFloor(pcmFrames, generated.pcmRate, generated.pcmRate,
                                generated.channels, 32, 0);
                        long monitorBytes = outputBytesFloor(pcmFrames, generated.pcmRate, convertedSink[0],
                                generated.channels, convertedSink[1], 0);
                        if (Math.addExact(decodedBytes, monitorBytes) > cacheDir.getUsableSpace())
                            throw new IOException(UiStrings.t("缓存空间不足，无法同时保存 DSD 解码与试听 PCM。"));
                    }
                    decoded = File.createTempFile("play-dsd-source-", ".wav", cacheDir);
                    try (ParcelFileDescriptor in = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY);
                         ParcelFileDescriptor out = ParcelFileDescriptor.open(decoded, ParcelFileDescriptor.MODE_READ_WRITE)) {
                        dsdSource = new JSONObject(NativeDsp.decodeDsdPcm(in.getFd(), out.getFd(), dsdMultiple != 0));
                        if (dsdMultiple != 0 && dsdMultiple <= dsdSource.getInt("sourceDsdLevel"))
                            throw new IOException(UiStrings.t("目标 DSD 倍率必须高于音源。"));
                    }
                    input = decoded;
                }
                try (RandomAccessFile wav = new RandomAccessFile(input, "r")) {
                    PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.readInput(wav);
                    format = new PcmSource(wave.rate, wave.channels, wave.bits, wave.frames, wave.floating);
                }
                pfd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            boolean dsdMode = dsdMultiple != 0;
            int originalPcmRate = format.rate;
            int originalChannels = format.channels;
            if (dsdMode && needsDsdPcmPreparation(format)) {
                normalized = prepareDsdPcm(pfd, format, flacBits > 0);
                pfd.close();
                pfd = ParcelFileDescriptor.open(normalized, ParcelFileDescriptor.MODE_READ_ONLY);
                format = readPcmFile(normalized);
            }
            int clock=OutputPolicy.target(effects,format.rate);
            if(clock<0)throw new IOException("本组的目标采样率不可用");
            if(!dsdMode && (clock!=0&&clock!=format.rate ||
                    format.channels>2 && !passSurround(format,flacBits>0||dsdSource!=null,target,effects,chooseFormat))){
                if(chooseFormat!=null&&"bit_perfect".equals(effects.optString("playbackMode")))
                    throw new IOException("所选设备无法按原格式直通，请切换到音乐台模式再混成立体声");
                if(pcDsd!=null)throw new IOException("电脑直送 DSD 请先选同族输出或缓存原曲");
                normalized=prepareClock(pfd,format,clock,flacBits>0||dsdSource!=null);
                pfd.close();
                pfd=ParcelFileDescriptor.open(normalized,ParcelFileDescriptor.MODE_READ_ONLY);
                format=readPcmFile(normalized);
            }
            if(!dsdMode&&clock>0)target=0;
            int engine = target == 0 ? format.rate : target;
            if (FloatPlayback.eligible(format.floating, format.channels, format.rate, target,
                    chooseFormat != null || dsdMode || conversion != null || dsdSource != null, StudioBank.requiresDsp(effects))
                    && PcmTrackOutput.acceptsFloat(format.rate, format.channels)) {
                Rendered dry = renderNeutralFloat(pfd, format, startPositionMs, onBuffer);
                if (dry != null) return dry;
            }
            if (dsdMode && (dsdExportMask(format.rate, format.channels) & (dsdMultiple / 64)) == 0) {
                throw new IOException(UiStrings.f("该采样率和声道没有已验证的 DSD%1$s 试听路径。", dsdMultiple));
            }
            int formatBits = effects.optInt("outputBits", 0);
            if (formatBits == 0) formatBits = dsdMode ? 24 : format.floating ? 32 : format.bits;
            int initialMonitor = dsdMode ? format.rate * 4 : engine;
            int[] sink = convertedSink != null ? convertedSink
                    : chooseFormat == null ? systemPcm(initialMonitor, format.channels, formatBits)
                    : chooseFormat.choose(initialMonitor, format.channels, formatBits, format.rate, dsdMultiple);
            final int monitor = sink[0], bits = sink[1];
            boolean adjustedUsbPcm = !dsdMode && ZiSanPcmPolicy.hasAdjustedStudioOutput(sink);
            int renderedTarget = adjustedUsbPcm ? monitor : target;
            JSONObject renderedEffects = effects;
            if (adjustedUsbPcm) {
                engine = monitor;
                renderedEffects = new JSONObject(effects.toString());
                renderedEffects.put("outputBits", bits);
                int requestedValidBits = effects.optInt("validBits", 0);
                if (requestedValidBits > bits) renderedEffects.put("validBits", bits);
                else if (requestedValidBits == 0 && effects.optInt("outputBits", 0) > 0 && formatBits < bits)
                    renderedEffects.put("validBits", formatBits);
            }
            if (dsdMode) engine = format.rate * dsdMultiple;
            int seekPrecision = adjustedUsbPcm ? bits : formatBits;
            long localStart = !format.floating && startPositionMs > 0 && monitor % format.rate == 0 && seekPrecision >= format.bits
                    && canSeekWithoutHistory(renderedEffects, dsdMultiple)
                    ? Math.min(format.frames - 1, Math.min(startPositionMs, 1000 * format.frames / format.rate + 1) * format.rate / 1000)
                    : 0;
            long estimated = (Math.multiplyExact(format.frames, monitor) + format.rate - 1) / format.rate;
            int ring = pcDsd == null ? 0 : Math.multiplyExact(4, monitor);
            long start = pcDsd == null ? 0 : Math.min(estimated - 1, Math.multiplyExact(startPositionMs, monitor) / 1000);
            if (ring == 0) checkCapacity(format.frames - localStart, format.rate, monitor, format.channels, bits, 0);
            else checkCapacity(ring, monitor, monitor, format.channels, bits, 0);
            output = File.createTempFile("monitor-", ring == 0 ? ".wav" : ".ring", cacheDir);
            PcmTrackOutput.Wave wave = new PcmTrackOutput.Wave(format.channels, monitor, bits,
                    format.channels * bits / 8, 44, estimated);
            GrowingPcm stream = new GrowingPcm(output, wave, engine, dsdMultiple, format.rate, format.frames,
                    dsdMode ? 1 : adjustedUsbPcm ? bits : formatBits,
                    dsdMode ? 1 : renderedEffects.optInt("validBits", 0),
                    dsdSource == null ? originalPcmRate : dsdSource.getInt("sourceDsdRate"),
                    dsdSource != null ? 1 : flacBits != 0 ? flacBits : format.bits,
                    dsdSource != null ? dsdSource.getString("sourceFormat") : flacBits != 0 ? "FLAC" : "WAV");
            if (!dsdMode && ZiSanPcmPolicy.hasPcmRequest(sink))
                stream.usbPcmRequest(ZiSanPcmPolicy.requestedRate(sink), ZiSanPcmPolicy.requestedBits(sink));
            stream.preparedSource=normalized!=null;
            if(format.channels!=originalChannels)stream.sourceFormat+=" · "+originalChannels+" → "+format.channels+" 声道";
            active = stream;
            if (conversion != null) stream.convertedDsd(conversion);
            if (ring != 0) {
                stream.networkDsdPcm = true;
                stream.enableDsdStreaming(start, ring);
            }
            onBuffer.accept(stream);
            JSONObject facts;
            try (ParcelFileDescriptor out = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE)) {
                facts = new JSONObject(renderNative(pfd.getFd(), out.getFd(), dsdMode ? 0 : renderedTarget,
                        preset, renderedEffects, monitor, bits, dsdMultiple, stream::publish, stream::scan, stream::publishInitialFacts,
                        startPositionMs, directFlac, ring, start, ring == 0 ? null : stream::awaitDsdCapacity,
                        0, 0, ring != 0));
            }
            if (!facts.optBoolean("ok") || facts.optInt("outputRate") != monitor
                    || facts.optInt("bits") != bits || facts.optInt("channels") != format.channels
                    || facts.optInt("monitorBits") != bits
                    || facts.optLong("outputFrames", 0) <= 0
                    || (monitor != engine && !facts.optBoolean("monitorAntiAliased"))
                    || (dsdMode && (facts.optInt("generatedDsdRate") != engine
                        || !DSD_MONITOR_GAIN_POLICY.equals(facts.optString("gainPolicy"))
                        || !Double.isFinite(facts.optDouble("dsdMonitorGainDb"))))) {
                throw new IOException(UiStrings.t("生成的监听 PCM 与实际系统输出计划不符"));
            }
            if (ring != 0) {
                if (facts.optLong("outputFrames") != stream.frames || facts.optLong("monitorStartFrame", -1) != start
                        || output.length() > 44L + (long) ring * wave.frameBytes)
                    throw new IOException(UiStrings.t("监听 PCM 的文件头、已发布帧数与缓存大小不一致"));
            } else try (RandomAccessFile pcm = new RandomAccessFile(output, "r")) {
                PcmTrackOutput.Wave finalized = PcmTrackOutput.Wave.read(pcm);
                long size = finalized.frames * finalized.frameBytes;
                if (finalized.offset != wave.offset || finalized.rate != wave.rate || finalized.bits != wave.bits
                        || finalized.channels != wave.channels || finalized.frames != stream.frames
                        || finalized.frames != facts.optLong("outputFrames") || pcm.length() != finalized.offset + size + (size & 1))
                    throw new IOException(UiStrings.t("监听 PCM 的文件头、已发布帧数与缓存大小不一致"));
            }
            if (dsdSource != null) {
                for (String field : new String[]{"sourceFormat", "sourceDsdRate", "sourceDsdLevel", "decodedPcmRate"}) {
                    facts.put(field, dsdSource.get(field));
                }
            }
            if (normalized != null) facts.put("originalPcmRate", originalPcmRate).put("originalPcmChannels", originalChannels);
            stream.finish(facts);
            return new Rendered(output, facts, flacBits);
        } catch (Exception exception) {
            if (active != null) active.fail(exception.getMessage() == null ? UiStrings.t("音频处理失败") : exception.getMessage());
            else if (output != null) output.delete();
            throw exception;
        } finally {
            try {
                if (pfd != null) pfd.close();
            } finally {
                if (staged != null) staged.delete();
                if (decoded != null) decoded.delete();
                if (normalized != null) normalized.delete();
            }
        }
    }

    private Rendered renderNeutralFloat(ParcelFileDescriptor input, PcmSource expected, long startMs,
                                        Consumer<GrowingPcm> onBuffer) throws Exception {
        GrowingPcm active = null;
        File output = null;
        boolean[] offered = {false};
        try (ParcelFileDescriptor.AutoCloseInputStream source =
                     new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(input.getFileDescriptor()))) {
            FloatPlayback.Source format = FloatPlayback.inspect(source.getChannel());
            if (format.rate() != expected.rate || format.channels() != expected.channels || format.bits() != expected.bits)
                throw new IOException(UiStrings.t("浮点 WAV 文件头与来源描述不一致"));
            long durationMs = 1000 * format.frames() / format.rate();
            long start = Math.min(format.frames() - 1, Math.max(0L, Math.min(startMs, durationMs)) * format.rate() / 1000);
            long length = format.frames() - start;
            checkCapacity(length, format.rate(), format.rate(), format.channels(), 32, 0);
            output = File.createTempFile("float-monitor-", ".wav", cacheDir);
            PcmTrackOutput.Wave wave = new PcmTrackOutput.Wave(format.channels(), format.rate(), 32,
                    format.channels() * 4, FloatPlayback.HEADER_BYTES, format.frames(), true);
            GrowingPcm stream = new GrowingPcm(output, wave, format.rate(), 0, format.rate(), format.frames(),
                    32, 32, format.rate(), format.bits(), "WAV");
            active = stream;
            JSONObject facts = new JSONObject().put("ok", true).put("floatPlaybackSource", true)
                    .put("inputRate", format.rate()).put("inputBits", format.bits())
                    .put("inputFrames", format.frames()).put("channels", format.channels())
                    .put("outputRate", format.rate()).put("targetRate", format.rate())
                    .put("monitorRate", format.rate()).put("monitorBits", 32).put("bits", 32)
                    .put("engineBits", 32).put("engineValidBits", 32)
                    .put("monitorStartFrame", start).put("monitorFastSeekEligible", true)
                    .put("inputSampleFormat", "ieee_float" + format.bits()).put("dspSampleFormat", "")
                    .put("integerQuantizationStages", 0);
            String initial = facts.toString();
            try (RandomAccessFile written = new RandomAccessFile(output, "rw")) {
                FloatPlayback.Result result = FloatPlayback.render(source.getChannel(), format, written.getChannel(),
                        start, frames -> {
                            if (!offered[0]) {
                                stream.publishInitialFacts(initial);
                                offered[0] = true;
                                onBuffer.accept(stream);
                            }
                            stream.publish(frames);
                        });
                facts.put("outputFrames", result.frames()).put("floatPlaybackClampedSamples", result.clampedSamples())
                        .put("floatPlaybackNonFiniteSamples", result.nonFiniteSamples());
            }
            stream.finish(facts);
            return new Rendered(output, facts, 0);
        } catch (Exception failure) {
            if (offered[0]) active.fail(failure.getMessage() == null ? UiStrings.t("浮点监听处理失败") : failure.getMessage());
            else {
                if (output != null) output.delete();
                if (failure instanceof IOException && !(failure instanceof InterruptedIOException)
                        && !Thread.currentThread().isInterrupted()) return null;
            }
            throw failure;
        }
    }

    private int sourceMagic(Uri uri) {
        try (InputStream stream = resolver.openInputStream(uri)) {
            return stream == null ? 0 : new DataInputStream(stream).readInt();
        } catch (IOException | SecurityException ignored) { return 0; }
    }

    private ParcelFileDescriptor seekable(Uri uri) {
        ParcelFileDescriptor source = null;
        try {
            source = resolver.openFileDescriptor(uri, "r");
            if (source == null) return null;
            if (source.getStatSize() <= 0) throw new IOException(UiStrings.t("来源没有可读取的文件长度"));
            Os.lseek(source.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            return source;
        } catch (Exception notSeekable) {
            if (source != null) try { source.close(); } catch (IOException ignored) {}
            return null;
        }
    }

    static int[] systemPcm(int requested, int channels, int bits) throws IOException {
        int family = requested % 48000 == 0 ? 48000 : requested % 44100 == 0 ? 44100 : 0;
        int[] rates = family == 0 ? new int[]{requested}
                : new int[]{requested, family * 8, family * 4, family * 2, family};
        IOException failure = null;
        int previousDepth = 0;
        for (int depth : new int[]{bits, 24, 16}) {
            if (depth > bits || depth == previousDepth) continue;
            previousDepth = depth;
            for (int index = 0; index < rates.length; index++) {
                int rate = rates[index];
                if (rate <= 0 || rate > requested || (index > 0 && rate == requested)) continue;
                try {
                    PcmTrackOutput.requireSystemFormat(rate, channels, depth);
                    return new int[]{rate, depth};
                } catch (IOException unsupported) { failure = unsupported; }
            }
        }
        throw new IOException(UiStrings.t("Android 无法接收此采样率族和声道的 PCM 监听。"
                + "请在音乐台选择系统支持的输出规格，或使用支持此规格的 USB DAC 独占输出。"), failure);
    }

    static int dsdExportMask(int rate, int channels) {
        try { return NativeDsp.supportedDsdExportMask(rate, channels); }
        catch (UnsatisfiedLinkError unavailable) {
            return (rate == 44100 || rate == 48000) && channels >= 1 && channels <= 2 ? 1 : 0;
        }
    }

    static int dsdFamilyRate(int rate) {
        if (rate <= 0) return 0;
        for (int base : new int[]{44100, 48000}) {
            int divisor = rate / base;
            if (divisor > 0 && divisor <= 16 && rate % base == 0 && (divisor & (divisor - 1)) == 0) return base;
        }
        return 0;
    }

    static PcmSource dsdInputFormat(PcmSource source) {
        if (!needsDsdPcmPreparation(source) || source.channels > 2 && !knownDsdLayout(source)) return source;
        return new PcmSource(dsdFamilyRate(source.rate), Math.min(source.channels, 2), 32, 0, false, source.channelMask);
    }

    private static boolean knownDsdLayout(PcmSource source) {
        return source.channels == 6 && (source.channelMask == 0x3f || source.channelMask == 0x60f)
                || source.channels == 8 && source.channelMask == 0x63f;
    }

    private static boolean needsDsdPcmPreparation(PcmSource source) {
        if (source == null || source.channels < 1) return false;
        int base = dsdFamilyRate(source.rate);
        return base > 0 && (base != source.rate || source.channels > 2);
    }

    // Negotiate the unmodified layout before folding to stereo. Never hand
    // multi-channel data to a two-channel endpoint or assume an unknown order.
    private boolean passSurround(PcmSource source,boolean canonical,int target,JSONObject e,SinkFormat sink){
        int n=source.channels;
        if((n!=4&&n!=6&&n!=8)||!canonical&&!(knownDsdLayout(source)
                ||n==4&&(source.channelMask==0x33||source.channelMask==0x603)))return false;
        if(target!=0||source.floating||StudioBank.requiresDsp(e)||e.optBoolean("stereoOnly"))return false;
        if(sink==null&&OutputPolicy.stereo(playbackContext,e,n,false))return false;
        try{
            int[] layout=sink==null?systemPcm(source.rate,n,source.bits)
                    :sink.choose(source.rate,n,source.bits,source.rate,0);
            return layout[0]==source.rate&&layout[1]>=source.bits;
        }catch(IOException unavailable){return false;}
    }

    private File prepareClock(ParcelFileDescriptor input,PcmSource format,int target,boolean canonical)throws Exception{
        int rate=target==0?format.rate:target;
        checkCapacity(format.frames,format.rate,rate,Math.min(2,format.channels),32,0);
        File file=File.createTempFile("target-", ".wav",cacheDir);
        boolean ok=false;
        try(var out=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_WRITE)){
            NativeDsp.prepareClockPcm(input.getFd(),out.getFd(),rate,canonical);
            PcmSource actual=readPcmFile(file);
            if(actual.rate!=rate||actual.channels!=Math.min(2,format.channels)
                    ||actual.frames!=(format.frames*rate+format.rate/2)/format.rate)
                throw new IOException("转换结果与目标规格不符");
            ok=true;
            return file;
        }finally{if(!ok)file.delete();}
    }

    private File prepareDsdPcm(ParcelFileDescriptor input, PcmSource source, boolean flacLayout) throws Exception {
        if (source.channels <= 2) return normalizeDsdPcm(input, source);
        checkCapacity(source.frames, source.rate, source.rate, 2, 32, 0);
        File mixed = File.createTempFile("dsd-stereo-", ".wav", cacheDir);
        boolean keep = false;
        try {
            try (ParcelFileDescriptor out = ParcelFileDescriptor.open(mixed, ParcelFileDescriptor.MODE_READ_WRITE)) {
                NativeDsp.downmixStereoPcm(input.getFd(), out.getFd(), flacLayout);
            }
            PcmSource stereo = readPcmFile(mixed);
            if (source.rate == dsdFamilyRate(source.rate)) {
                keep = true;
                return mixed;
            }
            try (ParcelFileDescriptor pcm = ParcelFileDescriptor.open(mixed, ParcelFileDescriptor.MODE_READ_ONLY)) {
                return normalizeDsdPcm(pcm, stereo);
            }
        } finally {
            if (!keep) mixed.delete();
        }
    }

    private static PcmSource readPcmFile(File file) throws IOException {
        try (RandomAccessFile wav = new RandomAccessFile(file, "r")) {
            PcmTrackOutput.Wave format = PcmTrackOutput.Wave.readInput(wav);
            return new PcmSource(format.rate, format.channels, format.bits, format.frames, format.floating);
        }
    }

    private File normalizeDsdPcm(ParcelFileDescriptor input, PcmSource source) throws Exception {
        int base = dsdFamilyRate(source.rate);
        checkCapacity(source.frames, source.rate, base, source.channels, 32, 0);
        File file = File.createTempFile("dsd-family-", ".wav", cacheDir);
        boolean complete = false;
        try (ParcelFileDescriptor out = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)) {
            JSONObject facts = new JSONObject(renderNative(input.getFd(), out.getFd(), 0, "", new JSONObject(),
                    base, 32, 0, null, null, null, 0, false));
            PcmSource actual = readPcmFile(file);
            long frames = (source.frames + source.rate / base - 1) / (source.rate / base);
            if (!facts.optBoolean("monitorAntiAliased") || actual.rate != base || actual.channels != source.channels
                    || actual.bits != 32 || actual.frames != frames)
                throw new IOException(UiStrings.t("生成的监听 PCM 与实际系统输出计划不符"));
            complete = true;
            return file;
        } finally {
            if (!complete) file.delete();
        }
    }

    private void checkCapacity(long frames, int inputRate, int outputRate, int channels, int bits, int dsdMultiple)
            throws IOException {
        long bytes = outputBytesFloor(frames, inputRate, outputRate, channels, bits, dsdMultiple);
        if (dsdMultiple == 0 && bytes > MAX_RIFF_BYTES) {
            throw new IOException(UiStrings.t("这首歌按所选采样率和位深会超过标准 RIFF WAV 的 4 GiB 上限。请降低倍率或位深。"));
        }
        long free = cacheDir.getUsableSpace();
        if (free < bytes) throw new IOException(UiStrings.f("手机私有缓存空间不足，至少需要 %1$s 来暂存渲染结果。", String.format(java.util.Locale.ROOT, "%.2f GiB", bytes / 1073741824.0)));
    }

    static long outputBytesFloor(long frames, int inputRate, int outputRate, int channels, int bits, int dsdMultiple)
            throws IOException {
        if (frames < 0 || inputRate <= 0 || outputRate < 0 || channels <= 0 || bits <= 0) throw new IOException(UiStrings.t("无法预估音频文件容量"));
        try {
            if (dsdMultiple != 0) {
                long dsdSamples = Math.multiplyExact(frames, dsdMultiple);
                long dsfBlocks = Math.addExact(dsdSamples, 32767) / 32768;
                return Math.addExact(92, Math.multiplyExact(dsfBlocks, 4096L * channels));
            }
            int target = outputRate == 0 ? inputRate : outputRate;
            long resultFrames = Math.multiplyExact(frames, target) / inputRate;
            return Math.addExact(44, Math.multiplyExact(resultFrames, (long) channels * ((bits + 7) / 8)));
        } catch (ArithmeticException overflow) {
            throw new IOException(UiStrings.t("预计输出文件大小超出可处理范围"), overflow);
        }
    }

    private static boolean hasDsdMagic(File file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            if (in.length() < 4) return false;
            int magic = in.readInt();
            return magic == 0x44534420 || magic == 0x46524d38;
        }
    }

    private String renderNative(int in, int out, int rate, String preset, JSONObject effects)
            throws Exception {
        return renderNative(in, out, rate, preset, effects, 0, 0, 0, null, null, null, 0, false);
    }

    private String renderNative(int in, int out, int rate, String preset, JSONObject effects,
                                       int monitorRate, int monitorBits, int dsdMultiple,
                                       LongConsumer progress, LongConsumer scan, Consumer<String> initialFacts,
                                       long startPositionMs, boolean streamingFlac) throws Exception {
        return renderNative(in, out, rate, preset, effects, monitorRate, monitorBits, dsdMultiple,
                progress, scan, initialFacts, startPositionMs, streamingFlac, 0, 0, null, 0, 0);
    }

    private String renderNative(int in, int out, int rate, String preset, JSONObject effects,
                                       int monitorRate, int monitorBits, int dsdMultiple,
                                       LongConsumer progress, LongConsumer scan, Consumer<String> initialFacts,
                                       long startPositionMs, boolean streamingFlac, int rawRingFrames,
                                       long rawStartFrame, LongConsumer beforeWrite, long sourceFirst,
                                       long sourceEnd) throws Exception {
        return renderNative(in, out, rate, preset, effects, monitorRate, monitorBits, dsdMultiple, progress, scan,
                initialFacts, startPositionMs, streamingFlac, rawRingFrames, rawStartFrame, beforeWrite, sourceFirst, sourceEnd, false);
    }

    private String renderNative(int in, int out, int rate, String preset, JSONObject effects,
                                       int monitorRate, int monitorBits, int dsdMultiple,
                                       LongConsumer progress, LongConsumer scan, Consumer<String> initialFacts,
                                       long startPositionMs, boolean streamingFlac, int rawRingFrames,
                                       long rawStartFrame, LongConsumer beforeWrite, long sourceFirst,
                                       long sourceEnd, boolean streamingDsd) throws Exception {
        if (effects == null) return NativeDsp.renderWav(in, out, rate, preset);
        JSONObject headphone = effects.optJSONObject("headphoneEq");
        if (headphone != null && !headphone.optBoolean("enabled", false)) headphone = null;
        double[] buffer = new double[40 * 4];
        int count = appendEq(effects.optJSONArray("eq"), buffer, 0);
        if (headphone != null) count = appendEq(headphone.optJSONArray("eq"), buffer, count);
        double[] bands = java.util.Arrays.copyOf(buffer, count);
        double phaseMix = effects.has("phaseMix") && !effects.isNull("phaseMix")
                ? effects.getDouble("phaseMix") : -1.0;
        if (effects.has("phaseMix") && !effects.isNull("phaseMix") &&
                !(phaseMix >= 0.0 && phaseMix <= 1.0)) {
            throw new IOException(UiStrings.t("混合相位参数须在 0 到 1 之间"));
        }
        double preamp = effects.optDouble("eqPreampDb", 0.0);
        double[] gain = EqPresetText.nativeGain(
                effects.has("volumeDb") ? effects.getDouble("volumeDb") : 0.0,
                effects.has("headroomDb") ? effects.getDouble("headroomDb") : 0.0,
                preamp);
        String crossfeed = effects.optString("crossfeed", "off");
        String shaper = StudioBank.pcmShaper(effects);
        int outputBits = integerOption(effects, "outputBits"), validBits = integerOption(effects, "validBits");
        int taps = effects.optInt("taps", 0);
        String backend = effects.optString("pcmBackend", "cpu");
        double[] tuning = { effects.optDouble("crossHz", 700), effects.optDouble("crossDb", 12),
                effects.optDouble("volumeDb", 0), effects.optBoolean("loudness") ? 1 : 0,
                effects.optBoolean("isp") ? 1 : 0, effects.optDouble("cleanup", 0),
                effects.optDouble("noiseFloor", -101.1), effects.optDouble("noiseStrength", .5),
                effects.optDouble("noiseMax", 6),effects.optDouble("firAtten",0),effects.optDouble("firTransition",0) };
        try (ParcelFileDescriptor ir = HeadphoneIr.open(playbackContext, effects)) {
            return NativeDsp.renderWithTypedEq(in, out, rate, monitorRate,
                    dsdMultiple, dsdMultiple != 0 ? StudioBank.dsdPreset(effects) : preset,
                    gain[0], gain[1], crossfeed, bands, phaseMix, outputBits,
                    validBits, shaper, taps, backend, monitorBits, progress, scan, initialFacts,
                    effects.optInt("twoStage", 0),
                    headphone == null ? 0.0 : headphone.optDouble("eqPreampDb", 0.0), Math.max(0, preamp),
                    StudioBank.option(effects, "sdmModulator"), StudioBank.option(effects, "sdmDither"), startPositionMs, streamingFlac,
                    rawRingFrames, rawStartFrame, beforeWrite, sourceFirst, sourceEnd, StudioBank.sdmExecution(effects), streamingDsd,
                    tuning, ir == null ? -1 : ir.getFd());
        }
    }

    private static int appendEq(JSONArray eq, double[] buffer, int index) throws Exception {
        if (eq == null) return index;
        if (eq.length() > 20) throw new IOException(UiStrings.t("每组均衡最多支持 20 段"));
        for (int i = 0; i < eq.length(); i++) {
            JSONObject band = eq.getJSONObject(i);
            if (!band.optBoolean("enabled", true) || band.getDouble("db") == 0.0) continue;
            buffer[index++] = band.getDouble("hz");
            buffer[index++] = band.getDouble("db");
            buffer[index++] = band.getDouble("q");
            buffer[index++] = EqPresetText.typeCode(band.optString("type", "PK"));
        }
        return index;
    }

    private static int integerOption(JSONObject options, String key) throws Exception {
        if (!options.has(key)) return 0;
        double value = options.getDouble(key);
        if (!(value >= 0 && value <= 32 && value == (int) value)) {
            throw new IOException(UiStrings.t("位深选项须为 0–32 的整数"));
        }
        return (int) value;
    }

    void export(File wav, Uri destination) throws IOException {
        try (InputStream input = new FileInputStream(wav);
             OutputStream output = resolver.openOutputStream(destination, "wt")) {
            if (output == null) throw new IOException(UiStrings.t("目标位置无法写入"));
            PcRemote.copy(input, output, wav.length());
        }
    }

    File stage(Uri uri, long limit) throws IOException {
        File staged = File.createTempFile("input-", ".tmp", cacheDir);
        try (InputStream input = resolver.openInputStream(uri);
             OutputStream output = new FileOutputStream(staged)) {
            if (input == null) throw new IOException(UiStrings.t("无法打开所选文件"));
            PcRemote.copy(input, output, limit);
        } catch (IOException | RuntimeException ex) {
            staged.delete();
            throw ex;
        }
        return staged;
    }
}

