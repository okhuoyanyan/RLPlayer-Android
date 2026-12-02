package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class RlNetPhoneDspChecks {
    private static final int SOURCE_RATE = 48_000, PCM_RATE = 768_000, SDM_RATE = 6_144_000;
    private static final int SOURCE_FRAMES = SOURCE_RATE * 3 / 2;
    private static final long START_MS = 125;

    static String run(Context context) throws Exception {
        File fixture = File.createTempFile("rlnet-phone-only-", ".wav", context.getCacheDir());
        try {
            byte[] sourcePcm = writeFixture(fixture);
            MusicLibrary.Track track = track(fixture, -1, -1);
            PlaybackService.Processing pcm = new PlaybackService.Processing("poly-sinc-short-2s", 16, 0,
                    new JSONObject().put("outputBits", 24).put("validBits", 20).put("volumeDb", -6));
            Result processed = send(context, track, pcm, new Receiver(PCM_RATE, 24, 0, false), true, Mode.COMPLETE);
            require(processed.state.rate == PCM_RATE && processed.state.bits == 24 && processed.state.validBits == 20
                    && processed.state.startPositionMs == START_MS && processed.state.sentFrames > SOURCE_FRAMES * 12L,
                    "PCM 倍频或有效位深没有应用");
            verifyPcm(processed.payload);

            MusicLibrary.Track cue = track(fixture, 15, 60);
            PlaybackService.Processing original = new PlaybackService.Processing("", 1, 0, new JSONObject());
            Result range = send(context, cue, original, new Receiver(SOURCE_RATE, 16, 0, false), false, Mode.COMPLETE);
            int first = (SOURCE_RATE / 5 + SOURCE_RATE / 8) * 4;
            int end = (SOURCE_RATE * 4 / 5) * 4;
            require(Arrays.equals(range.payload, Arrays.copyOfRange(sourcePcm, first, end)), "CUE 分轨或从当前位置取样错误");

            PlaybackService.Processing sdm = new PlaybackService.Processing("", 1, 0,
                    new JSONObject().put("dsdMultiple", 128).put("sdmModulator", "dsd5"));
            Result modulated = send(context, track, sdm, new Receiver(SDM_RATE / 32, 32, SDM_RATE, false), false, Mode.COMPLETE);
            require(modulated.state.dsdRate == SDM_RATE && modulated.state.dsdMultiple == 128
                    && modulated.state.startPositionMs == START_MS
                    && modulated.state.renderedFrames == (SOURCE_FRAMES - SOURCE_RATE / 8L) * 4,
                    "手机未真实生成并发送目标 SDM 帧");
            double[] sdmTones = verifySdm(modulated.payload);

            Receiver unsupported = new Receiver(PCM_RATE, 24, 0, true);
            Result failure = send(context, track, pcm, unsupported, false, Mode.REJECT);
            require(failure.state.phase == MobileRtaNet.Phase.FAILED && unsupported.starts == 0,
                    "不支持的 PCM 规格启动了投放");
            Result stopped = send(context, track, original, new Receiver(SOURCE_RATE, 16, 0, false), false, Mode.STOP);
            require(stopped.state.phase == MobileRtaNet.Phase.STOPPED && stopped.state.renderedFrames < stopped.state.totalFrames,
                    "RLNet 停止未结束电脑流");
            return "RLNET_PHONE_DSP pcm=" + PCM_RATE + "/24(20) sdm=" + SDM_RATE
                    + " sdmLeft1k=" + sdmTones[0] + " sdmRight1k5=" + sdmTones[1]
                    + " sdmCrossLeak=" + sdmTones[2]
                    + " cueExact=true noLibrary=true pausedBeforeStart=true pauseResume=true drainPause=true"
                    + " originalPcmChanged=true incompatibleRejected=true stopConfirmed=true";
        } finally {
            fixture.delete();
        }
    }

    private static MusicLibrary.Track track(File fixture, long cueStart, long cueEnd) {
        return new MusicLibrary.Track("phone-only-" + UUID.randomUUID(), Uri.fromFile(fixture),
                "Phone-exclusive fixture", "", "", 1500, SOURCE_RATE, 16, "audio/wav", null,
                "", 0, 0, false, 0, 0, fixture.getName(), cueStart, cueEnd);
    }

    private enum Mode { COMPLETE, STOP, REJECT }

    private static final class Result {
        final MobileRtaNet.State state;
        final byte[] payload;
        Result(MobileRtaNet.State state, byte[] payload) { this.state = state; this.payload = payload; }
    }

    private static Result send(Context context, MusicLibrary.Track track, PlaybackService.Processing processing,
                               Receiver receiver, boolean pauseTests, Mode mode) throws Exception {
        AtomicReference<MobileRtaNet.State> state = new AtomicReference<>();
        AtomicReference<MobileRtaNet.Session> running = new AtomicReference<>();
        CountDownLatch complete = new CountDownLatch(1);
        boolean[] asked = new boolean[2];
        MobileRtaNet.Session session = new MobileRtaNet.Session(() -> receiver::request, true, next -> {
            state.set(next);
            if (!next.isActive()) complete.countDown();
            if (next.phase == MobileRtaNet.Phase.STREAMING && mode == Mode.STOP) running.get().cancel();
            if (pauseTests && next.phase == MobileRtaNet.Phase.STREAMING && !asked[0]) {
                asked[0] = true;
                running.get().setPaused(true);
            } else if (pauseTests && next.phase == MobileRtaNet.Phase.DRAINING && !asked[1]) {
                asked[1] = true;
                running.get().setPaused(true);
            }
        });
        running.set(session);
        if (pauseTests) session.setPaused(true);
        Thread worker = new Thread(() -> session.run(new PhoneCastAudio.Request(context, track, START_MS, processing)));
        worker.start();
        try {
            if (pauseTests) {
                waitFor(() -> state.get() != null && state.get().phase == MobileRtaNet.Phase.PAUSED, "首帧前暂停未完成");
                require(receiver.starts == 0, "暂停时电脑提前启动");
                session.setPaused(false);
                resumeAfterPause(session, receiver, state, 1);
                resumeAfterPause(session, receiver, state, 2);
            }
            require(complete.await(45, TimeUnit.SECONDS), "RLNet 手机 DSP 超时");
            MobileRtaNet.State finalState = state.get();
            if (mode == Mode.COMPLETE) {
                require(finalState.phase == MobileRtaNet.Phase.FINISHED,
                        "RLNet 手机 DSP 未播放完成（" + finalState.phase + "）" + finalState.detail);
                require(finalState.renderedFrames == finalState.sentFrames && finalState.sentFrames == finalState.totalFrames
                        && finalState.sentFrames == receiver.received && receiver.starts == 1,
                        "电脑确认的已播放帧数与已发送帧数不同");
            }
            return new Result(finalState, receiver.audio.toByteArray());
        } finally {
            if (worker.isAlive()) session.cancel();
            worker.join(8000);
        }
    }

    private static void resumeAfterPause(MobileRtaNet.Session session, Receiver receiver,
                                         AtomicReference<MobileRtaNet.State> state, int expected) throws Exception {
        waitFor(() -> receiver.pauses == expected && state.get() != null
                && state.get().phase == MobileRtaNet.Phase.PAUSED, "电脑未确认暂停 " + expected);
        long heldFrames = state.get().renderedFrames;
        long heldInput = receiver.received;
        SystemClock.sleep(210);
        require(state.get().renderedFrames == heldFrames && receiver.received == heldInput, "暂停期间音频帧继续推进");
        session.setPaused(false);
    }

    private static void waitFor(BooleanSupplier ready, String failure) {
        long deadline = SystemClock.elapsedRealtime() + 18_000;
        while (!ready.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20);
        require(ready.getAsBoolean(), failure);
    }

    private static final class Receiver {
        final int rate, bits, sdmRate;
        final boolean reject;
        final ByteArrayOutputStream audio = new ByteArrayOutputStream();
        int id, nextSequence, statusCount;
        long rendered;
        volatile long received;
        volatile int starts, pauses;
        boolean ended, paused, stopped;
        Boolean pausePending;

        Receiver(int rate, int bits, int sdmRate, boolean reject) {
            this.rate = rate; this.bits = bits; this.sdmRate = sdmRate; this.reject = reject;
        }

        JSONObject request(String path, byte[] payload) throws Exception {
            switch (path) {
                case "start":
                    starts++;
                    ByteBuffer start = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                    id = start.getInt(32);
                    readHeader(start, 1);
                    return state();
                case "frames":
                    require(!paused && !ended, "暂停或结束后仍收到音频");
                    ByteBuffer packets = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                    while (packets.hasRemaining()) {
                        int flags = packets.getShort(packets.position() + 6);
                        int frames = readHeader(packets, flags);
                        if (flags == 2) { ended = true; require(!packets.hasRemaining(), "END 后还有数据"); }
                        else {
                            int length = frames * 2 * (bits / 8);
                            audio.write(payload, packets.position(), length);
                            packets.position(packets.position() + length);
                            received += frames;
                            rendered = Math.max(0, received - 128);
                            nextSequence++;
                        }
                    }
                    return state();
                case "pause":
                case "resume":
                    control(payload);
                    pausePending = path.equals("pause");
                    if (pausePending) pauses++;
                    return state();
                case "status":
                    if (pausePending != null) {
                        paused = pausePending;
                        pausePending = null;
                    }
                    if (ended && !paused && ++statusCount > 8) rendered = received;
                    return state();
                case "stop":
                    control(payload);
                    stopped = true;
                    return state();
                default:
                    require(path.equals("capabilities") || path.equals("capabilities?rate=" + rate),
                            "手机投放请求了非 RLNet 数据端点 " + path);
                    JSONObject offer = new JSONObject().put("rate", rate).put("bits", bits)
                            .put("channels", 2).put("bitRate", sdmRate);
                    return new JSONObject().put("ok", true).put("protocol", 2).put("physicalOutput", false)
                            .put(sdmRate == 0 ? "pcm" : "sdm", reject ? new JSONArray() : new JSONArray().put(offer));
            }
        }

        private int readHeader(ByteBuffer packet, int flags) {
            require(packet.getInt() == 0x4e415452 && packet.getShort() == 1 && packet.getShort() == flags
                    && packet.getInt() == nextSequence && packet.getLong() == received && packet.getInt() == rate
                    && packet.getShort() == 2 && packet.getShort() == bits, "RLNet 音频头、时间戳或格式错误");
            int frames = packet.getShort();
            require(packet.getShort() == frames * 2 * (bits / 8) && packet.getInt() == id
                    && packet.getInt() == (sdmRate == 0 ? 0 : 1), "RLNet 负载编码错误");
            return frames;
        }

        private void control(byte[] payload) {
            require(payload.length == 4 && ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).getInt() == id,
                    "控制命令用错手机音频流标识");
        }

        private JSONObject state() throws Exception {
            String phase = stopped ? "stopped" : ended && rendered == received ? "finished"
                    : received > 0 ? "streaming" : "starting";
            return new JSONObject().put("ok", true).put("stream", id).put("state", phase).put("paused", paused)
                    .put("receivedFrames", received).put("renderedFrames", rendered).put("maxBatchBytes", 65_536);
        }
    }

    private static byte[] writeFixture(File file) throws Exception {
        ByteBuffer pcm = ByteBuffer.allocate(SOURCE_FRAMES * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int frame = 0; frame < SOURCE_FRAMES; ++frame) {
            pcm.putShort((short) Math.round(16000 * Math.sin(2 * Math.PI * 1000 * frame / SOURCE_RATE)));
            pcm.putShort((short) Math.round(8000 * Math.sin(2 * Math.PI * 1500 * frame / SOURCE_RATE)));
        }
        ByteBuffer wav = ByteBuffer.allocate(44 + pcm.capacity()).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36 + pcm.capacity()).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(SOURCE_RATE).putInt(SOURCE_RATE * 4).putShort((short) 4).putShort((short) 16)
                .putInt(0x61746164).putInt(pcm.capacity()).put(pcm.array());
        Files.write(file.toPath(), wav.array());
        return pcm.array();
    }

    private static void verifyPcm(byte[] audio) {
        int measureFrom = PCM_RATE / 24;
        int samples = PCM_RATE / 10;
        double energy = 0, inPhase = 0, quadrature = 0;
        for (int i = 0; i < samples; ++i) {
            int offset = (measureFrom + i) * 6;
            require((audio[offset] & 0x0f) == 0, "24 位 PCM 中 20 位有效深度未应用");
            int signed = (audio[offset] & 255) | (audio[offset + 1] & 255) << 8 | audio[offset + 2] << 16;
            double sample = signed / 8388608.0;
            double phase = 2 * Math.PI * 1000 * i / PCM_RATE;
            energy += sample * sample;
            inPhase += sample * Math.cos(phase);
            quadrature += sample * Math.sin(phase);
        }
        double rms = Math.sqrt(energy / samples);
        double actualAmplitude = 2 * Math.hypot(inPhase, quadrature) / samples;
        double expectedAmplitude = (16000.0 / 32768) * Math.pow(10.0, -6.0 / 20);
        require(Math.abs(actualAmplitude - expectedAmplitude) < .005 && Math.abs(actualAmplitude / Math.sqrt(2) - rms) < .005,
                "接收的 768 kHz PCM 波形未体现源频率或手机 -6 dB 处理");
    }

    private static double[] verifySdm(byte[] wire) {
        final int wordsPerSourceFrame = SDM_RATE / 32 / SOURCE_RATE;
        final int bytesPerSourceFrame = wordsPerSourceFrame * 8;
        final int measurementFrames = SOURCE_RATE / 5;
        double[][] phase = new double[2][2], quadrature = new double[2][2];
        for (int frame = 0; frame < measurementFrames; ++frame) {
            int offset = (SOURCE_RATE / 10 + frame) * bytesPerSourceFrame;
            int leftOnes = 0, rightOnes = 0;
            for (int word = 0; word < wordsPerSourceFrame; ++word) {
                int wireFrame = offset + word * 8;
                for (int i = 0; i < 4; ++i) {
                    leftOnes += Integer.bitCount(wire[wireFrame + i] & 255);
                    rightOnes += Integer.bitCount(wire[wireFrame + 4 + i] & 255);
                }
            }
            double left = leftOnes / (wordsPerSourceFrame * 16.0) - 1.0;
            double right = rightOnes / (wordsPerSourceFrame * 16.0) - 1.0;
            for (int tone = 0; tone < 2; ++tone) {
                double angle = 2 * Math.PI * (tone == 0 ? 1000 : 1500) * frame / SOURCE_RATE;
                phase[0][tone] += left * Math.cos(angle);
                phase[1][tone] += right * Math.cos(angle);
                quadrature[0][tone] += left * Math.sin(angle);
                quadrature[1][tone] += right * Math.sin(angle);
            }
        }
        double left = 2 * Math.hypot(phase[0][0], quadrature[0][0]) / measurementFrames;
        double right = 2 * Math.hypot(phase[1][1], quadrature[1][1]) / measurementFrames;
        double cross = 2 * Math.max(Math.hypot(phase[0][1], quadrature[0][1]),
                Math.hypot(phase[1][0], quadrature[1][0])) / measurementFrames;
        require(left > .1 && left < .5 && right > .05 && right < .25
                        && Math.abs(left / right - 2.0) < .05 && cross < Math.min(left, right) * .01,
                "接收的 SDM 位流未还原声道各自的已知音调或相对电平 L=" + left + " R=" + right + " X=" + cross);
        return new double[]{left, right, cross};
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
