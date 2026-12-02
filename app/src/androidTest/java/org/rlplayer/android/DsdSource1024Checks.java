package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.UriPermission;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class DsdSource1024Checks {
    private static final int DSD64 = 2822400, FAMILY = 44100, BLOCK_BYTES = 4096;
    private static final String FIXTURE = "dsd64-stereo-tone-10s.dsf";
    private static final String FIXTURE_HASH = "1310f0243ade8120fac55003f6af6de484ed07b3e56871973a5eada95dddbcd8";
    private static final String TF_FIXTURE = "4A21-0000:Music/TEST站测评曲/RLPlayer测试音/原创双声道低电平-997Hz-1499Hz-DSD64.dsf";

    static String run(Instrumentation test, Bundle args) throws Exception {
        Context context = test.getTargetContext();
        String mode = value(args, "dsd_source_1024", "both");
        if (mode.equals("1")) mode = "both";
        require(mode.equals("export") || mode.equals("listen") || mode.equals("both"), "DSD test mode export/listen/both");
        int multiple = Integer.parseInt(value(args, "dsd_target_level", "1024"));
        require(multiple == 128 || multiple == 256 || multiple == 512 || multiple == 1024, "可测目标 DSD128/256/512/1024");
        long timeLimit = 1000 * Long.parseLong(value(args, "dsd_timeout_seconds", "480"));
        require(timeLimit >= 10000 && timeLimit <= 900000, "10–900 秒验收超时");
        boolean usb = value(args, "dsd_require_usb", "0").equals("1");
        boolean keep = value(args, "dsd_keep_output", "0").equals("1");
        String external = value(args, "dsd_source_uri", "");
        boolean tfRequested = value(args, "dsd_source_tf", "0").equals("1");
        File directory = Files.createTempDirectory(context.getCacheDir().toPath(), "dsd-source-proof-").toFile();
        File local = new File(directory, FIXTURE), destination = new File(directory, "DSD" + multiple + "-verified.dsf");
        boolean retained = false;
        try {
            Uri source;
            if (external.isEmpty() && !tfRequested) {
                try (InputStream input = test.getContext().getAssets().open(FIXTURE)) { Files.copy(input, local.toPath()); }
                source = Uri.fromFile(local);
            } else {
                source = external.isEmpty() ? tfFixture(context) : Uri.parse(external);
                try (InputStream input = context.getContentResolver().openInputStream(source)) {
                    require(input != null, "已有系统授权的 DSF 文件可读");
                    Files.copy(input, local.toPath());
                }
            }
            require(sha(local).equals(FIXTURE_HASH), "本次使用可复现原始试音文件 SHA-256");
            LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
            LocalAudio.DsdSource identity = audio.sourceDsd(source);
            require(identity != null && identity.level == 64 && identity.dsdRate == DSD64
                    && identity.pcmRate == FAMILY * 4, "正常音源探测识别 DSD64、1bit 解码输入族");
            StringBuilder result = new StringBuilder("DSD_SOURCE_REAL level=").append(multiple)
                    .append(" source=").append(external.isEmpty() && !tfRequested ? "bundled-original-tone" : "authorized-original-tone");
            Layout reference;
            try (RandomAccessFile file = new RandomAccessFile(local, "r")) { reference = new Layout(file); }
            if (!mode.equals("listen")) {
                LocalAudio.Rendered rendered = null;
                long began = SystemClock.elapsedRealtime();
                try {
                    JSONObject config = new JSONObject().put("sdmPreset", "poly-sinc-short-2s");
                    rendered = audio.renderDsd(source, multiple, config);
                    long computeMs = SystemClock.elapsedRealtime() - began;
                    audio.export(rendered.wav, Uri.fromFile(destination));
                    long completeMs = SystemClock.elapsedRealtime() - began;
                    JSONObject facts = rendered.facts;
                    Layout output;
                    try (RandomAccessFile file = new RandomAccessFile(destination, "r")) { output = new Layout(file); }
                    int factor = multiple / 64;
                    require(output.channels == 2 && output.rate == FAMILY * multiple && output.frames == reference.frames * factor,
                            "DSF 实际样本比、双声道和目标位率");
                    require(output.rate == facts.optInt("dsdRate") && facts.optLong("outputFrames") == output.frames
                                    && facts.optLong("overloadCount", -1) == 0,
                            "原生 modulation facts 与文件头一致，无调制过载 " + facts);
                    result.append(String.format(Locale.ROOT,
                            "\nDSD_SOURCE_EXPORT rate=%d sampleCountPerChannel=%d seconds=%.6f ratio=%d computeMs=%d completedMs=%d realtimeX=%.3f gpu=%s blocks=%d zeroPadding=true overload=0",
                            output.rate, output.frames, output.frames / (double) output.rate, factor, computeMs, completeMs,
                            output.frames / (double) output.rate / (Math.max(1, computeMs) / 1000.0),
                            facts.optBoolean("usedGpu"), facts.optInt("gpuDispatchBlocks")));
                    result.append("\n").append(compareAudio(local, reference, destination, output));
                    result.append("\nDSD_SOURCE_EXPORT_SHA256=").append(sha(destination));
                    if (keep) { retained = true; result.append("\nDSD_SOURCE_OUTPUT_PATH=").append(destination); }
                } finally {
                    if (rendered != null) Files.deleteIfExists(rendered.wav.toPath());
                }
            }
            if (!mode.equals("export")) result.append("\n").append(listen(test, source, identity, reference, multiple, usb, timeLimit));
            return result.toString();
        } finally {
            Files.deleteIfExists(local.toPath());
            if (!retained) { Files.deleteIfExists(destination.toPath()); Files.deleteIfExists(directory.toPath()); }
        }
    }

    static Uri tfFixture(Context context) throws Exception {
        for (UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            Uri tree = permission.getUri();
            if (!permission.isReadPermission() || !DocumentsContract.isTreeUri(tree)
                    || !"com.android.externalstorage.documents".equals(tree.getAuthority())) continue;
            String root = DocumentsContract.getTreeDocumentId(tree);
            if (TF_FIXTURE.startsWith(root.endsWith(":") ? root : root + "/"))
                return DocumentsContract.buildDocumentUriUsingTree(tree, TF_FIXTURE);
        }
        throw new java.io.IOException("找不到包含 TF 正版试音文件的持久读取授权");
    }

    static UsbDevice authorizedDcElite(Context context) {
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        UsbDevice match = null;
        for (UsbDevice device : usb.getDeviceList().values()) {
            String product = device.getProductName();
            if (product == null || !usb.hasPermission(device)
                    || !product.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "").contains("dcelite")) continue;
            require(match == null, "USB 试听只允许连接一台已授权的 DC-Elite");
            match = device;
        }
        require(match != null, "USB 试听需要一台已授权的 DC-Elite");
        return match;
    }

    private static String listen(Instrumentation test, Uri source, LocalAudio.DsdSource identity, Layout sourceLayout,
                                 int multiple, boolean requireUsb, long limit) throws Exception {
        Context context = test.getTargetContext();
        UsbDevice device = requireUsb ? authorizedDcElite(context) : null;
        float usbGain = (float) Math.pow(10, -42.0 / 20);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> current = new AtomicReference<>();
        CountDownLatch available = new CountDownLatch(1);
        ServiceConnection binding = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                current.set(((PlaybackService.LocalBinder) service).service()); available.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { current.set(null); }
        };
        boolean bound = false, diagnostic = false;
        PlaybackService.ProcessingFacts originalRoute = null;
        try {
            bound = context.bindService(PlaybackService.intent(context), binding, Context.BIND_AUTO_CREATE);
            require(bound && available.await(8, TimeUnit.SECONDS), "连接正常播放器服务");
            PlaybackService player = current.get();
            PlaybackService.State initial = state(test, player);
            originalRoute = initial.processingFacts;
            require(!initial.playing && !initial.preparing, "测试从已暂停或已停止会话开始");
            isolation.begin(test, player); diagnostic = true;
            long duration = sourceLayout.frames * 1000 / sourceLayout.rate;
            MusicLibrary.Track clip = new MusicLibrary.Track("dsd-tone-proof-" + UUID.randomUUID(), source,
                    "原创双声道低电平试音", "", "", duration, identity.pcmRate, 1,
                    "audio/x-dsf", null, "", 0, 0, false, identity.dsdRate, identity.level, FIXTURE);
            JSONObject mix = new JSONObject().put("dsdMultiple", multiple).put("sdmPreset", "poly-sinc-short-2s");
            long start = SystemClock.elapsedRealtime();
            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                player.setQueue(Collections.emptyList(), 0, "", 1, new JSONObject());
                if (device != null) {
                    player.setUsbExclusive(device);
                    player.setUsbExclusiveVolume(usbGain);
                }
                player.enqueue(clip);
                player.setProcessing("poly-sinc-short-2s", 1, mix);
                player.playPause();
            });
            PlaybackService.State first = await(test, player, limit, s -> s.playing && transportHead(s, requireUsb) > 0
                    && s.targetRate == FAMILY * multiple && s.monitorRate > 0
                    && (!requireUsb || s.processingFacts.usbSessionActive && s.processingFacts.usbCompletedFrames > 0));
            long firstMs = SystemClock.elapsedRealtime() - start;
            long previousPosition = first.positionMs;
            long deadline = SystemClock.elapsedRealtime() + duration + 8000;
            PlaybackService.State advanced = first;
            while (advanced.positionMs < duration - 450) {
                require(SystemClock.elapsedRealtime() < deadline, "试听必须推进至自然结尾附近");
                SystemClock.sleep(50);
                advanced = state(test, player);
                require(advanced.playing && !advanced.buffering && advanced.error.isEmpty()
                                && advanced.positionMs >= previousPosition,
                        "试听中无二次缓冲、错误或提前结束，位置=" + advanced.positionMs + " " + advanced.error);
                require(!requireUsb || advanced.processingFacts.usbSessionActive
                                && advanced.processingFacts.usbUnderruns == 0,
                        "USB 独占会话保持且无欠载");
                previousPosition = advanced.positionMs;
            }
            require(transportHead(advanced, requireUsb) > transportHead(first, requireUsb),
                    "实际输出计数从首帧推进至曲尾附近");
            PlaybackService.State lastTransport = advanced;
            PlaybackService.State finalState;
            long endDeadline = SystemClock.elapsedRealtime() + 8000;
            while (true) {
                finalState = state(test, player);
                require(finalState.error.isEmpty(), "等待自然停止时发生错误：" + finalState.error);
                if (!finalState.playing) break;
                require(!finalState.buffering && finalState.positionMs >= lastTransport.positionMs
                                && (!requireUsb || finalState.processingFacts.usbUnderruns == 0),
                        "曲尾无二次缓冲、回退或 USB 欠载");
                if (transportHead(finalState, requireUsb) > transportHead(lastTransport, requireUsb))
                    lastTransport = finalState;
                require(SystemClock.elapsedRealtime() < endDeadline, "单曲未自然停止");
                SystemClock.sleep(20);
            }
            require(!finalState.paused && !finalState.preparing && !finalState.buffering
                            && finalState.repeat == PlaybackService.REPEAT_OFF && finalState.queue.size() == 1
                            && finalState.track != null && finalState.track.id.equals(clip.id)
                            && "已停止".equals(finalState.message),
                    "单曲越过曲尾后由服务自然停止，未暂停或进入下一首");
            long lastVisibleHead = transportHead(lastTransport, requireUsb);
            long headAtStop = transportHead(finalState, requireUsb);
            boolean stopRetainedCounter = headAtStop >= lastVisibleHead;
            long recordedHead = stopRetainedCounter ? headAtStop : lastVisibleHead;
            PlaybackService.ProcessingFacts facts = advanced.processingFacts;
            require(facts.engineVerified && facts.sourceRate == DSD64 && facts.sourceBits == 1 && facts.sourcePcmRate == FAMILY * 4
                    && facts.sourcePcmBits == 64,
                    "播放事实区分原始 DSD64、PCM 中间和目标 DSD");
            if (requireUsb) {
                require(finalState.lastStreamFacts != null, "USB 最终传输统计不可用");
                JSONObject tail = new JSONObject(finalState.lastStreamFacts.usbStats);
                require(tail.getLong("errors") == 0 && tail.getLong("outputQueueDrainsWhileFeeding") == 0
                        && finalState.lastStreamFacts.usbUnderruns == 0,
                        "USB 全曲传输无断流或欠载：" + tail);
                JSONObject stats = new JSONObject(facts.usbStats);
                require(facts.usbRate == advanced.monitorRate && facts.usbBits == advanced.monitorBits
                        && facts.usbSessionActive && facts.audioTrackRate == 0
                        && stats.optBoolean("clockVerified") && stats.optInt("clockRate") == advanced.monitorRate
                        && Math.abs(facts.usbGain - usbGain) < 0.00001,
                        "DC-Elite 独占传送监听 PCM，读取实际时钟且数字音量为 −42 dB");
            }
            StringBuilder stages = new StringBuilder();
            for (PlaybackService.FilterStage stage : facts.stages) {
                if (stages.length() > 0) stages.append('|');
                stages.append(stage.inputRate).append('>').append(stage.outputRate).append(" tapsPerPhase=").append(stage.tapsPerPhase);
            }
            return String.format(Locale.ROOT,
                    "DSD_SOURCE_LISTEN sourceDSDHz=%d sourcePCM=%d sourcePcmFloatBits=%d targetDSDHz=%d pcmMonitorHz=%d pcmBits=%d firstTransportMs=%d elapsedMs=%d sourceStageMs=%d producedX=%.3f position=%d→%d audioTrackPresented=%d→%d usbCompletedFrames=%d→%d renderComplete=%s preparation=%s gpuBlocks=%d gpu=%s nativeDsdEndpoint=not-tested route=%s usbPCM=%s usbClockHz=%d usbGain=%.7f usbFirstWriteMs=%d usbCompleted=%d usbUnderruns=%d usbStats=%s stages=%s naturalEnd=true last%sFrames=%d counterAtStop=%d counterBoundary=%s",
                    facts.sourceRate, facts.sourcePcmRate, facts.sourcePcmBits,
                    advanced.targetRate, advanced.monitorRate, advanced.monitorBits, firstMs, SystemClock.elapsedRealtime()-start,
                    facts.sourceRenderElapsedMs,
                    facts.productionRealtimeX, first.positionMs, advanced.positionMs, first.presentedFrames, advanced.presentedFrames,
                    first.processingFacts.usbCompletedFrames, advanced.processingFacts.usbCompletedFrames,
                    advanced.renderComplete, facts.preparationMode, facts.gpuDispatchBlocks, facts.usedGpu, advanced.outputDevice,
                    facts.usbSessionActive, facts.usbRate, facts.usbGain, facts.usbFirstWriteMs, facts.usbCompletedFrames, facts.usbUnderruns, facts.usbStats, stages,
                    requireUsb ? "UsbCompleted" : "AudioTrackPresented", recordedHead, headAtStop,
                    stopRetainedCounter ? "retained-at-stop" : "last-visible-before-stop");
        } finally {
            try {
                if (diagnostic && current.get() != null) {
                    PlaybackService player = current.get();
                    isolation.restoreBeforeUnbind(test, player);
                    PlaybackService.ProcessingFacts restored = state(test, player).processingFacts;
                    require(originalRoute != null && restored.usbExclusive == originalRoute.usbExclusive
                                    && restored.usbGain == originalRoute.usbGain,
                            "已恢复原独占/共享路线及独占数字音量");
                }
            } finally {
                if (bound) context.unbindService(binding);
                test.waitForIdleSync();
                if (diagnostic) isolation.saveAndVerify();
            }
        }
    }

    private static PlaybackService.State state(Instrumentation test, PlaybackService service) {
        AtomicReference<PlaybackService.State> state = new AtomicReference<>();
        test.runOnMainSync(() -> state.set(service.state()));
        return state.get();
    }

    private static long transportHead(PlaybackService.State state, boolean usb) {
        return usb ? state.processingFacts.usbCompletedFrames : state.presentedFrames;
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService service, long max,
                                                java.util.function.Predicate<PlaybackService.State> testState) {
        long deadline = SystemClock.elapsedRealtime() + max;
        PlaybackService.State last;
        do {
            last = state(test, service);
            if (testState.test(last)) return last;
            if (!last.error.isEmpty()) throw new AssertionError("DSD源试听失败 " + last.error);
            SystemClock.sleep(65);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("DSD 试听超时 " + last.message + " target=" + last.targetRate
                + " pcm=" + last.monitorRate + " frames=" + last.renderedFrames + " source=" + last.processingFacts.sourceFormat);
    }

    private static final class Layout {
        final int channels, rate;
        final long frames;
        Layout(RandomAccessFile file) throws Exception {
            require(file.readInt() == 0x44534420 && le64(file) == 28 && le64(file) == file.length() && le64(file) == 0,
                    "DSF 主头、声明文件尺寸、无附加标签");
            require(file.readInt() == 0x666d7420 && le64(file) == 52 && le32(file) == 1 && le32(file) == 0,
                    "标准 DSF 1bit PCM 外格式");
            int layout = le32(file);
            channels = le32(file); rate = le32(file);
            require(layout == 2 && channels == 2 && le32(file) == 1, "标准双声道/低位先 DSD");
            frames = le64(file);
            require(frames > 0 && le32(file) == BLOCK_BYTES && le32(file) == 0 && file.readInt() == 0x64617461, "DSF 数据头");
            long perChannel = (frames + BLOCK_BYTES * 8L - 1) / (BLOCK_BYTES * 8L) * BLOCK_BYTES;
            require(le64(file) == 12L + channels * perChannel && file.length() == 92L + channels * perChannel, "DSF 数据块和无多余输出");
            int usedBits = (int) (frames % (BLOCK_BYTES * 8L));
            if (usedBits != 0) for (int ch = 0; ch < channels; ch++) {
                file.seek(92 + (perChannel - BLOCK_BYTES) * channels + (long) ch * BLOCK_BYTES + usedBits / 8);
                if ((usedBits & 7) != 0)
                    require((file.readUnsignedByte() & (0xff << (usedBits & 7))) == 0, "尾字节未用高位清零");
                while ((file.getFilePointer() - 92) % BLOCK_BYTES != 0)
                    require(file.readUnsignedByte() == 0, "末块未用字节清零");
            }
        }
    }

    private static int le32(RandomAccessFile file) throws Exception { return Integer.reverseBytes(file.readInt()); }
    private static long le64(RandomAccessFile file) throws Exception { return Long.reverseBytes(file.readLong()); }

    private static String compareAudio(File original, Layout in, File output, Layout out) throws Exception {
        // Independent DSF decoder. Average signed one-bit densities at 176.4 kHz, then
        // low-pass and decimate to 44.1 kHz. It does not call the production DSD decoder.
        double[][] reference = signal(original, in), converted = signal(output, out);
        StringBuilder proof = new StringBuilder("DSD_SOURCE_CONTENT");
        for (int ch = 0; ch < 2; ch++) {
            int tone = ch == 0 ? 997 : 1499, other = ch == 0 ? 1499 : 997;
            double a = magnitude(reference[ch], tone), b = magnitude(converted[ch], tone);
            double reject = db(magnitude(converted[ch], other) / b);
            double peak = 0;
            for (double sample : converted[ch]) peak = Math.max(peak, Math.abs(sample));
            double correlation = -1, residual = 1;
            int bestLag = 0;
            for (int lag = -12; lag <= 12; lag++) {
                double xx = 0, yy = 0, xy = 0;
                for (int i = 12; i < reference[ch].length - 12; i++) {
                    double x = reference[ch][i], y = converted[ch][i+lag];
                    xx += x*x; yy += y*y; xy += x*y;
                }
                double value = xy / Math.sqrt(xx * yy);
                if (value > correlation) {
                    correlation = value;
                    residual = Math.sqrt(Math.max(0, xx+yy-2*xy)/xx);
                    bestLag = lag;
                }
            }
            require(a > .047 && b > .04 && Math.abs(db(b / a)) < 2 && reject < -30 && peak < .22
                            && correlation > .995 && residual < .23,
                    "保真音调、隔离和误差测试 ch=" + ch + " gain=" + db(b/a) + " corr=" + correlation
                    + " residual=" + residual + " peak=" + peak + " rejection=" + reject);
            proof.append(String.format(Locale.ROOT,
                    " ch=%d hz=%d inputDbFS=%.3f outputDbFS=%.3f corr=%.8f relRms=%.6f lag44k1=%d otherToneDb=%.1f peak=%.5f",
                    ch+1, tone, db(a), db(b), correlation, residual, bestLag, reject, peak));
        }
        return proof.toString();
    }

    private static double[][] signal(File path, Layout layout) throws Exception {
        int density = FAMILY * 4, seconds = 1, taps = 65;
        int bytesPerBin = layout.rate / density / 8;
        require(bytesPerBin >= 1 && layout.rate == bytesPerBin * density * 8 && BLOCK_BYTES % bytesPerBin == 0,
                "独立解码可准确分组的位时钟");
        int binsPerBlock = BLOCK_BYTES / bytesPerBin;
        int firstBin = density * 2;
        int countBins = seconds * density + taps;
        int startBlock = firstBin / binsPerBlock;
        int offset = firstBin % binsPerBlock;
        double[][] densitySamples = new double[2][countBins];
        try (RandomAccessFile dsf = new RandomAccessFile(path, "r")) {
            dsf.seek(92L + (long) startBlock * BLOCK_BYTES * layout.channels);
            byte[] buffer = new byte[BLOCK_BYTES];
            int written = 0;
            while (written < countBins) {
                int take = Math.min(countBins - written, binsPerBlock - offset);
                for (int ch = 0; ch < 2; ch++) {
                    dsf.readFully(buffer);
                    int begin = offset * bytesPerBin;
                    for (int i = 0; i < take; i++) {
                        int bits = 0;
                        for (int j = 0; j < bytesPerBin; j++) bits += Integer.bitCount(buffer[begin++] & 255);
                        densitySamples[ch][written + i] = (double) bits / (4 * bytesPerBin) - 1;
                    }
                }
                written += take; offset = 0;
            }
        }
        double[] filter = new double[taps];
        double sum = 0;
        for (int k = 0; k < taps; k++) {
            int d = k - taps/2;
            double frequency = 2 * 8500.0 / density;
            double sinc = d == 0 ? frequency : Math.sin(Math.PI * frequency*d)/(Math.PI*d);
            filter[k] = sinc * (.54 - .46 * Math.cos(2*Math.PI*k/(taps-1)));
            sum += filter[k];
        }
        double[][] result = new double[2][seconds * FAMILY];
        for (int ch = 0; ch < 2; ch++) for (int i = 0; i < result[ch].length; i++) {
            for (int k = 0; k < taps; k++) result[ch][i] += filter[k] * densitySamples[ch][i*4+k];
            result[ch][i] /= sum;
        }
        return result;
    }

    private static double db(double value) { return 20*Math.log10(Math.max(1e-12, value)); }
    private static double magnitude(double[] data, int frequency) {
        double re = 0, im = 0;
        for (int i = 0; i < data.length; i++) {
            double theta = 2 * Math.PI * frequency * i / FAMILY;
            re += data[i] * Math.cos(theta); im += data[i] * Math.sin(theta);
        }
        return 2 * Math.hypot(re, im) / data.length;
    }

    private static String sha(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[65536];
            for (int n; (n = in.read(bytes)) != -1;) digest.update(bytes, 0, n);
        }
        StringBuilder result = new StringBuilder(64);
        for (byte one : digest.digest()) result.append(String.format(Locale.ROOT, "%02x", one & 255));
        return result.toString();
    }

    private static String value(Bundle opts, String key, String fallback) {
        return opts == null ? fallback : opts.getString(key, fallback);
    }

    private static void require(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}
