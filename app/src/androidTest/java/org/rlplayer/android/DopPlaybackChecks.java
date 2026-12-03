package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class DopPlaybackChecks {
    private static final int DSF_BLOCK_BYTES = 4096;
    private static final byte DSD_IDLE = 0x69;

    static String run(Instrumentation test, Bundle args) throws Exception {
        Context target = test.getTargetContext();
        require(BuildConfig.DEBUG && target.getPackageName().endsWith(".qa"), "需要隔离的 QA 调试包");
        require(!PlaybackService.silentTest(), "需要允许真实 USB 输出的 QA 进程");
        String source = args.getString("dop_source", "dsf");
        boolean converted = "converted".equals(source);
        require(converted || "dsf".equals(source), "dop_source 必须是 dsf 或 converted");
        String mode = args.getString("dop_playback", "");
        boolean pcm = "pcm".equals(mode);
        require(pcm || "64".equals(mode) || "128".equals(mode) || "256".equals(mode),
                "dop_playback 必须明确指定 64、128、256 或 pcm");
        int family = number(args, "dop_hz");
        require(family == 44100 || family == 48000, "dop_hz 必须明确指定 44100 或 48000");
        require(!pcm || family == 44100, "PCM 对照只使用 176400 Hz 载波，请指定 dop_hz 44100");
        require(!converted || "64".equals(mode) && family == 44100,
                "PCM 转 DoP 对照只使用 44100 Hz PCM 转 DSD64");
        int seconds = number(args, "dop_seconds");
        require(seconds >= 3 && seconds <= 180, "dop_seconds 必须在 3 到 180 之间");
        int level = pcm ? 0 : Integer.parseInt(mode);
        int dsdRate = family * level;
        int carrier = pcm ? 176400 : dsdRate / 16;
        UsbManager manager = target.getSystemService(UsbManager.class);
        UsbDevice device = selectDac(manager, number(args, "usb_vendor"), number(args, "usb_product"));
        List<UsbExclusive.Format> declared = UsbExclusive.dopFormats(manager, device);
        Set<Integer> carriers = DopWire.carriers(declared);
        require(carriers.contains(carrier), "DAC 未声明精确的双声道载波 " + carrier + " Hz，已声明 " + carriers);
        int bits = declared.stream().filter(format -> format.rate == carrier && format.dopCarrier())
                .findFirst().orElseThrow().bits;
        boolean wav = pcm || converted;
        int sourceRate = converted ? family : carrier;
        int sourceBits = converted ? 16 : pcm ? bits : 1;

        Map<String, ?> originalUsb = target.getSharedPreferences("rlplayer_usb_output", 0).getAll();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(target);
        AtomicReference<PlaybackService> reference = new AtomicReference<>();
        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                reference.set(((PlaybackService.LocalBinder) binder).service());
                connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        File fixture = File.createTempFile("qa-dop-idle-", wav ? ".wav" : ".dsf", target.getCacheDir());
        MainActivity activity = null;
        boolean bound = false, isolated = false;
        try {
            if (wav) writePcm(fixture, sourceRate, sourceBits, seconds);
            else writeDsf(fixture, dsdRate, seconds);
            activity = (MainActivity) test.startActivitySync(new Intent(target, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            bound = target.bindService(PlaybackService.intent(target), connection, Context.BIND_AUTO_CREATE);
            require(bound && connected.await(5, TimeUnit.SECONDS), "无法连接播放器服务");
            PlaybackService service = reference.get();
            PlaybackService.State original = LiveCloudChecks.state(test, service);
            require(!original.playing && !original.preparing, "QA 包已有播放，请先停播");
            FutureTask<Boolean> existingDop = new FutureTask<>(service::dopRequested);
            test.runOnMainSync(existingDop);
            require(!existingDop.get(), "QA 包已有本次连接的 DoP 设置，请先关闭再运行诊断");
            isolation.begin(test, service);
            isolated = true;
            MusicLibrary.Track track = new MusicLibrary.Track("qa-dop-idle", Uri.fromFile(fixture),
                    "QA USB silent fixture", "", "", seconds * 1000L, sourceRate, sourceBits,
                    wav ? "audio/wav" : "audio/dsf", null, "", 0, 0, false, wav ? 0 : dsdRate, wav ? 0 : level);
            long started = SystemClock.elapsedRealtime();
            FutureTask<Void> launch = new FutureTask<>(() -> {
                service.clearQueue();
                service.setProcessing("", 1, new JSONObject());
                service.setUsbExclusive(device);
                String route = service.selectedUsbKey();
                require(!route.isEmpty() && device.equals(service.usbExclusiveDevice()) && manager.hasPermission(device),
                        "准备期间所选 DAC 已变化或已失去 USB 授权");
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.setShuffle(false);
                if (pcm) service.enableDiagnosticCaptureCompletion();
                else {
                    service.setDop(device, carriers, level);
                    service.enableDiagnosticUsbPayload();
                }
                require(service.dopRequested() == !pcm && !service.usbNativeDsdRequested(), "独占输出模式未生效");
                JSONObject effects = new JSONObject().put("boundRoute", route)
                        .put("playbackMode", converted ? ListeningMode.CUSTOM.id : ListeningMode.BIT_PERFECT.id);
                if (converted) effects.put("dsdMultiple", level).put("pcmBackend", "cpu");
                service.setQueue(List.of(track), 0, "", 1, effects);
                return null;
            });
            test.runOnMainSync(launch);
            launch.get();
            return observe(test, service, pcm, carrier, dsdRate, track, seconds, started);
        } finally {
            try {
                if (isolated) {
                    test.runOnMainSync(reference.get()::clearDop);
                    isolation.restoreBeforeUnbind(test, reference.get());
                }
            } finally {
                try {
                    if (bound) target.unbindService(connection);
                    if (activity != null) test.runOnMainSync(activity::finish);
                    test.waitForIdleSync();
                    if (isolated) isolation.saveAndVerify();
                    require(originalUsb.equals(target.getSharedPreferences("rlplayer_usb_output", 0).getAll()),
                            "QA 检查修改了保存的 USB 配置");
                } finally {
                    Files.deleteIfExists(fixture.toPath());
                }
            }
        }
    }

    private static String observe(Instrumentation test, PlaybackService service, boolean pcm, int carrier,
                                  int dsdRate, MusicLibrary.Track track, int seconds, long started) throws Exception {
        String expected = pcm ? "PCM" : "DoP";
        boolean dsf = track.sourceDsdLevel > 0;
        boolean converted = !pcm && !dsf;
        String sourceFormat = dsf ? "DSF" : "WAV";
        long carrierFrames = (long) carrier * seconds;
        long nextStatus = started;
        long deadline = started + seconds * 1000L + 15000;
        boolean observed = false;
        String latest = "";
        while (SystemClock.elapsedRealtime() < deadline) {
            PlaybackService.State state = LiveCloudChecks.state(test, service);
            PlaybackService.ProcessingFacts live = state.processingFacts;
            if (!live.usbStats.isEmpty()) latest = live.usbStats;
            require(state.error.isEmpty(), "USB 播放错误 " + state.error + " stats=" + latest);
            require(live.audioTrackRate == 0 && !"system".equals(live.mode), "意外走 Android 系统音轨");
            if (live.usbCompletedFrames > 0 && !live.usbStats.isEmpty()) {
                JSONObject stats = new JSONObject(live.usbStats);
                require(expected.equals(stats.getString("format")) && !live.usbNativeDsdRequested,
                        "USB 播放格式不符 stats=" + stats);
                if (state.playing && live.usbSessionActive && stats.getLong("feedbackPackets") > 0) {
                    require(live.usbDop == !pcm && live.usbExclusive && live.usbRate == carrier
                                    && live.usbNativeDsdRate == dsdRate,
                            "播放服务的活动输出与实际会话不一致 stats=" + stats);
                    observed = true;
                    long now = SystemClock.elapsedRealtime();
                    if (now >= nextStatus) {
                        report(test, "DOP_PLAYBACK_ACTIVE wallMs=" + (now - started) + " stats=" + stats);
                        nextStatus = now + 15000;
                    }
                }
            }
            PlaybackService.ProcessingFacts done = state.lastStreamFacts;
            if (done != null && !state.playing && !state.preparing) {
                String evidence = "DOP_PLAYBACK_FINAL wallMs=" + (SystemClock.elapsedRealtime() - started)
                        + " expectedCarrierFrames=" + carrierFrames + " serviceFrames=" + done.usbCompletedFrames
                        + " sourceFormat=" + done.sourceFormat + " sourceRate=" + done.sourceRate
                        + " sourceBits=" + done.sourceBits + " audioTrackRate=" + done.audioTrackRate
                        + (converted ? " convertedDsdBits=" + done.producedDsdFrames : "")
                        + " usbSessions=" + done.usbSessionStarts + " producedDsdFrames=" + done.producedDsdFrames + " inputSampleFormat=" + done.inputSampleFormat
                        + " engineMode=" + done.mode + " stats=" + done.usbStats;
                report(test, evidence);
                JSONObject stats = new JSONObject(done.usbStats);
                require(observed && done.usbExclusive && !done.usbNativeDsdRequested && done.audioTrackRate == 0
                        && done.verifiedSource && sourceFormat.equals(done.sourceFormat)
                        && done.sourceRate == (dsf ? dsdRate : track.sampleRate) && done.sourceBits == track.bitsPerSample
                        && done.usbSessionStarts == 1 && done.usbUnderruns == 0 && done.monitorUnderruns == 0
                        && done.usbCompletedFrames == (pcm ? carrierFrames : carrierFrames / 2), evidence);
                if (converted) {
                    require(done.streamingDsd && done.engineVerified && "pcm16".equals(done.inputSampleFormat)
                            && "dsd".equals(done.mode)
                            && done.producedDsdFrames == (long) dsdRate * seconds, evidence);
                }
                require(expected.equals(stats.getString("format")) && stats.getInt("dsdRate") == dsdRate
                        && stats.getInt("rate") == carrier && stats.getInt("channels") == 2
                        && stats.getBoolean("clockVerified") && stats.getInt("clockRate") == carrier
                        && stats.getInt("clockBeforeStreamingAlt") == carrier && stats.getInt("clockAfterStreamingAlt") == carrier
                        && VerifiedOutputFormats.alternateConfirmed(stats) && stats.getInt("outEndpoint") > 0
                        && stats.getInt("feedbackEndpoint") > 0 && stats.getLong("feedbackPackets") > 0
                        && stats.getLong("completedPackets") > 0 && stats.getLong("errors") == 0
                        && VerifiedOutputFormats.outputQueueDrains(stats) == 0
                        && stats.getLong("submittedFrames") == carrierFrames
                        && stats.getLong("completedFrames") == carrierFrames, evidence);
                if (!pcm) {
                    long wireFrames = stats.getLong("dopWireFrames");
                    long nonIdleMediaFrames = stats.getLong("dopNonIdleMediaFrames");
                    require("iso_urb_submitted".equals(stats.getString("dopPayloadTap"))
                            && stats.getLong("dopPayloadFrames") == carrierFrames && stats.getLong("dopPayloadPackets") > 0
                            && wireFrames == stats.getLong("scheduledFrames") && wireFrames >= carrierFrames
                            && stats.getLong("dopPaddingFrames") == wireFrames - carrierFrames
                            && stats.getInt("dopFirstMarker") == 0x05 && stats.getInt("dopLastMediaMarker") == 0xfa
                            && stats.getLong("dopMarkerErrors") == 0
                            && stats.getLong("dopStereoMarkerErrors") == 0 && stats.getLong("dopPaddingErrors") == 0
                            && stats.getLong("dopTailIdleErrors") == 0
                            && nonIdleMediaFrames >= 0 && nonIdleMediaFrames <= carrierFrames
                            && (!dsf || nonIdleMediaFrames == 0), evidence);
                }
                return evidence;
            }
            SystemClock.sleep(50);
        }
        throw new AssertionError("未等到 USB 自然播完 stats=" + latest);
    }

    private static UsbDevice selectDac(UsbManager manager, int vendor, int product) {
        require(manager != null, "无 Android USB 服务");
        require(vendor >= 0 && vendor <= 0xffff && product >= 0 && product <= 0xffff, "USB VID/PID 超出范围");
        UsbDevice found = null;
        for (UsbDevice device : UsbExclusive.devices(manager)) {
            if (device.getVendorId() == vendor && device.getProductId() == product) {
                require(found == null, "同一 VID/PID 的设备只能连接一个");
                found = device;
            }
        }
        require(found != null && manager.hasPermission(found), "请连接并为 QA 包授权所指定的测试 DAC");
        return found;
    }

    private static void writeDsf(File file, int rate, int seconds) throws IOException {
        long samples = (long) rate * seconds;
        long payload = (samples + DSF_BLOCK_BYTES * 8L - 1) / (DSF_BLOCK_BYTES * 8L) * DSF_BLOCK_BYTES * 2;
        ByteBuffer header = ByteBuffer.allocate(92).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'D', 'S', 'D', ' '}).putLong(28).putLong(92 + payload).putLong(0);
        header.put(new byte[]{'f', 'm', 't', ' '}).putLong(52).putInt(1).putInt(0).putInt(2).putInt(2)
                .putInt(rate).putInt(8).putLong(samples).putInt(DSF_BLOCK_BYTES).putInt(0);
        header.put(new byte[]{'d', 'a', 't', 'a'}).putLong(payload + 12);
        writeFixture(file, header.array(), payload, DSD_IDLE);
        try (UsbDsfSource source = new UsbDsfSource(file)) {
            byte[] stereo = new byte[8];
            require(source.dsdRate == rate && source.samples == samples
                    && source.read(stereo, 0, stereo.length) == stereo.length
                    && Arrays.equals(stereo, new byte[]{DSD_IDLE, DSD_IDLE, DSD_IDLE, DSD_IDLE,
                            DSD_IDLE, DSD_IDLE, DSD_IDLE, DSD_IDLE}), "DSF 空闲码或头信息不符");
        }
    }

    private static void writePcm(File file, int rate, int bits, int seconds) throws IOException {
        int stride = bits / 8 * 2;
        int payload = rate * stride * seconds;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(payload + 36).put(new byte[]{'W', 'A', 'V', 'E'});
        header.put(new byte[]{'f', 'm', 't', ' '}).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(rate).putInt(rate * stride).putShort((short) stride).putShort((short) bits);
        header.put(new byte[]{'d', 'a', 't', 'a'}).putInt(payload);
        writeFixture(file, header.array(), payload, (byte) 0);
    }

    private static void writeFixture(File file, byte[] header, long payload, byte value) throws IOException {
        require(file.getUsableSpace() >= payload + header.length, "QA 缓存空间不足，无法生成静音夹具");
        byte[] block = new byte[65536];
        Arrays.fill(block, value);
        try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(file.toPath()))) {
            output.write(header);
            for (long remaining = payload; remaining > 0; remaining -= block.length)
                output.write(block, 0, (int) Math.min(remaining, block.length));
        }
    }

    private static int number(Bundle args, String key) {
        String value = args.getString(key);
        require(value != null && !value.isEmpty(), "必须明确指定 " + key);
        return Integer.decode(value);
    }

    private static void report(Instrumentation test, String message) {
        Bundle status = new Bundle();
        status.putString("stream", "\n" + message + "\n");
        test.sendStatus(0, status);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
