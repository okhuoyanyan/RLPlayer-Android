package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Network;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class RtaNetDeviceChecks {
    private static final int BITS = 24, CHANNELS = 2, FRAME_BYTES = 6;

    private RtaNetDeviceChecks() { }

    static String run(Instrumentation test, Bundle args) throws Exception {
        require("1".equals(args.getString("rtanet_isolated")), "RTANet 测试要求隔离电脑实例");
        String entered = args.getString("rtanet_address", "");
        String code = args.getString("rtanet_code", "");
        String mode = args.getString("rtanet_output", "null");
        boolean ui = "1".equals(args.getString("rtanet_ui"));
        require(code.matches("[0-9]{6}"), "缺少有效的隔离配对码");
        require(mode.equals("null") || mode.equals("vbmatrix-shared"), "仅允许 Null 或 VBMatrix 共享测试");
        String address = RemoteModeTransport.address(entered);
        int rate = Integer.parseInt(args.getString("rtanet_rate", "48000"));
        require(rate >= 8000 && rate <= 192000, "测试采样率无效");
        int seconds = Integer.parseInt(args.getString("rtanet_seconds", "4"));
        require(seconds >= 3 && seconds <= 45 && (seconds <= 4 || mode.equals("null")), "测试时长无效");
        Context context = test.getTargetContext();
        String vaultName = "rtanet-device-" + UUID.randomUUID();
        RemoteModeCredentials vault = new RemoteModeCredentials(context, vaultName);
        File sample = File.createTempFile("rtanet-qa-", ".wav", context.getCacheDir());
        MainActivity activity = null;
        RemoteModeController controller = null;
        String token = null;
        Network network = null;
        boolean revoked = false;
        try {
            int seekFrame = rate / 8;
            String expectedDigest = fixture(sample, rate, seconds, seekFrame, mode.equals("null"));
            if (ui) {
                activity = PcLibraryHandoffChecks.launchForeground(test, context);
                MainActivity host = activity;
                waitFor(() -> StudioListenChecks.activityIsBound(test, host), 8_000, "未连接手机播放服务");
                PlaybackService.State local = StudioListenChecks.read(test, host.outputService());
                require(!local.playing && !local.preparing && !host.castActive(), "请先停止手机播放和其它投放");
                Field member = MainActivity.class.getDeclaredField("remoteController");
                member.setAccessible(true);
                controller = (RemoteModeController) member.get(host);
            } else {
                controller = new RemoteModeController(context);
            }
            RemoteModeController bound = controller;
            Field credentials = RemoteModeController.class.getDeclaredField("credentials");
            credentials.setAccessible(true);
            test.runOnMainSync(() -> {
                try { credentials.set(bound, vault); }
                catch (IllegalAccessException ex) { throw new AssertionError("无法隔离测试配对库", ex); }
            });
            CountDownLatch paired = new CountDownLatch(1);
            AtomicBoolean available = new AtomicBoolean();
            test.runOnMainSync(() -> bound.pair(entered, code, (snapshot, error) -> {
                available.set(snapshot != null && snapshot.online && bound.canSendRtaNet());
                paired.countDown();
            }));
            require(paired.await(18, TimeUnit.SECONDS) && available.get(), "隔离电脑配对或 RTANet 输出配置未就绪");
            JSONObject session = vault.read();
            require(session != null && address.equals(session.optString("address")), "测试配对库未装入当前会话");
            token = session.getString("token");
            network = RemoteModeDiscovery.localNetwork(context, address);

            Uri source = Uri.fromFile(sample);
            long expectedFrames = (long) rate * seconds - seekFrame;
            RunState playback = new RunState();
            long began = SystemClock.elapsedRealtime();
            test.runOnMainSync(() -> bound.startRtaNet(context.getContentResolver(), source,
                    seekFrame / (double) rate, playback::observe));
            if (!playback.terminal.await(seconds > 4 ? seconds * 3L + 25 : 22, TimeUnit.SECONDS)) {
                JSONObject pending = RemoteModeTransport.rtaNet(network, address, "status", token, null);
                throw new AssertionError("RTANET_TRANSFER_TIMEOUT state=" + pending.optString("state")
                        + " receivedFrames=" + pending.optLong("receivedFrames")
                        + " consumedFrames=" + pending.optLong("renderedFrames")
                        + " sourceWaitEvents=" + pending.optLong("sourceWaitEvents", -1)
                        + " sourceWaitUs=" + pending.optLong("sourceWaitUs", -1)
                        + " elapsedMs=" + (SystemClock.elapsedRealtime() - began));
            }
            long elapsedMs = SystemClock.elapsedRealtime() - began;
            MobileRtaNet.State finalState = playback.latest.get();
            require(finalState.phase == MobileRtaNet.Phase.FINISHED && playback.streaming.get(),
                    "RTANet 未经历实际开始并完成");
            require(finalState.sentFrames == expectedFrames && finalState.totalFrames == expectedFrames
                    && finalState.rate == rate && finalState.bits == BITS
                    && finalState.channels == CHANNELS, "手机 PCM 帧数或格式错误");
            JSONObject evidence = RemoteModeTransport.rtaNet(network, address, "status", token, null);
            boolean rightOutput = mode.equals("null") ? "Null".equals(evidence.optString("output"))
                    : evidence.optString("output").contains("VBMatrix In 2")
                      && evidence.optString("output").contains("WASAPI")
                      && evidence.optString("output").contains("2→6")
                      && evidence.optInt("outputChannels") == 6 && evidence.optInt("outputChannelMask") == 0x3f;
            require(rightOutput && !evidence.getBoolean("exactOutput"), "电脑实际输出与隔离测试配置不符");
            require(evidence.getLong("receivedFrames") == expectedFrames
                    && evidence.getLong("renderedFrames") == expectedFrames
                    && expectedDigest.equals(evidence.getString("transportPcmFnv64")), "电脑返回的 PCM 取证不一致");

            RunState stopped = new RunState();
            test.runOnMainSync(() -> bound.startRtaNet(context.getContentResolver(), source, stopped::observe));
            require(stopped.started.await(9, TimeUnit.SECONDS), "停止用例尚未开始送音");
            if (ui) {
                MainActivity host = activity;
                test.runOnMainSync(host::cast);
                String stopLabel = UiStrings.t("停止电脑音频传输");
                waitFor(() -> ExperienceUiChecks.has(test, stopLabel), 3_000, "投放页没有显示 RTANet 停止入口");
                ExperienceUiChecks.selectSheetOption(test, stopLabel);
            } else {
                test.runOnMainSync(bound::stopRtaNet);
            }
            require(stopped.terminal.await(12, TimeUnit.SECONDS), "没有返回停止状态");
            require(stopped.latest.get().phase == MobileRtaNet.Phase.STOPPED, "手机没有停止当前传输");
            String value = token;
            Network route = network;
            waitFor(() -> "stopped".equals(RemoteModeTransport.rtaNet(route, address, "status", value, null)
                    .optString("state")), 3_000, "电脑尚未终止实际 RTANet 流");
            revoke(network, address, token);
            revoked = true;
            try {
                RemoteModeTransport.rtaNet(network, address, "status", token, null);
                throw new AssertionError("已撤销会话仍可读取音频状态");
            } catch (RemoteModeTransport.Failure expected) {
                require(expected.status == 401, "撤销后拒绝状态异常");
            }
            return "RTANET_DEVICE backend=" + mode + " rate=" + rate + " bits=" + BITS
                    + " channels=" + CHANNELS + " frames=" + expectedFrames + " pcmFnv64=" + expectedDigest
                    + " outputChannels=" + evidence.optInt("outputChannels", CHANNELS)
                    + " mask=" + evidence.optInt("outputChannelMask")
                    + " streaming=true stop=true uiStop=" + ui + " revoked=true"
                    + " receivedFrames=" + evidence.getLong("receivedFrames")
                    + " consumedFrames=" + evidence.getLong("renderedFrames") + " droppedFrames=0"
                    + " elapsedMs=" + elapsedMs + " nominalMs=" + (expectedFrames * 1_000L / rate)
                    + " sourceWaitEvents=" + evidence.optLong("sourceWaitEvents", -1)
                    + " sourceWaitUs=" + evidence.optLong("sourceWaitUs", -1)
                    + " largestBatchBytes=" + evidence.optLong("largestAcceptedBatchBytes", -1);
        } finally {
            if (controller != null) {
                RemoteModeController bound = controller;
                test.runOnMainSync(bound::close);
            }
            if (!revoked && token == null) {
                JSONObject pending = null;
                try { pending = vault.read(); } catch (Exception ignored) { }
                if (pending != null) token = pending.optString("token", "");
            }
            if (!revoked && token != null && !token.isEmpty()) {
                try { revoke(network, address, token); } catch (Exception ignored) { }
            }
            context.deleteSharedPreferences(vaultName);
            if (activity != null) {
                MainActivity host = activity;
                test.runOnMainSync(host::finish);
            }
            Files.deleteIfExists(sample.toPath());
        }
    }

    private static void revoke(Network network, String address, String token) throws Exception {
        RemoteModeTransport.json(network, address, "POST", "/revoke", token, new JSONObject());
    }

    private static String fixture(File target, int rate, int seconds, int seekFrame,
                                  boolean exerciseNonZero) throws Exception {
        // Silence for the virtual WASAPI test. The Null test ranges only ±200/2^23 (< -92 dBFS).
        int frames = rate * seconds;
        int pcmBytes = frames * FRAME_BYTES;
        ByteBuffer wav = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36 + pcmBytes).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) CHANNELS)
                .putInt(rate).putInt(rate * FRAME_BYTES).putShort((short) FRAME_BYTES).putShort((short) BITS)
                .putInt(0x61746164).putInt(pcmBytes);
        long hash = 0xcbf29ce484222325L;
        try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(target), 64 * 1024)) {
            out.write(wav.array());
            for (int i = 0; i < frames * CHANNELS; ++i) {
                int value = exerciseNonZero ? (i * 111 % 401) - 200 : 0;
                for (int shift = 0; shift < 24; shift += 8) {
                    int sampleByte = (value >> shift) & 255;
                    out.write(sampleByte);
                    if (i >= seekFrame * CHANNELS) hash = (hash ^ sampleByte) * 0x100000001b3L;
                }
            }
        }
        return Long.toUnsignedString(hash);
    }

    private interface Check { boolean ready() throws Exception; }
    private static void waitFor(Check condition, int timeoutMs, String error) throws Exception {
        long until = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            if (condition.ready()) return;
            SystemClock.sleep(45);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError(error);
    }

    private static void require(boolean passed, String reason) {
        if (!passed) throw new AssertionError(reason);
    }

    private static final class RunState {
        final CountDownLatch terminal = new CountDownLatch(1), started = new CountDownLatch(1);
        final AtomicReference<MobileRtaNet.State> latest = new AtomicReference<>();
        final AtomicBoolean streaming = new AtomicBoolean();
        void observe(MobileRtaNet.State state) {
            latest.set(state);
            if (state.phase == MobileRtaNet.Phase.STREAMING) {
                streaming.set(true);
                started.countDown();
            }
            if (!state.isActive()) terminal.countDown();
        }
    }
}
