package org.rlplayer.android;

import android.app.Instrumentation;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.net.Uri;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class FloatPlaybackChecks {
    static String run(Instrumentation test) throws Exception {
        var context = test.getTargetContext();
        LocalAudio local = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        File input = File.createTempFile("float-audiotrack-source-", ".wav", context.getCacheDir());
        try {
            String decoder = "dr_mp3 解码 · IEEE float32 PCM";
            String pending = PlaybackService.floatPlaybackEvidence(44100, 32, decoder, 0);
            require(pending.contains("等待 Android 音轨确认") && !pending.contains("旁路")
                    && !pending.contains("交给 Android"), "格式未经 AudioTrack 确认");
            String fallback = PlaybackService.floatPlaybackEvidence(44100, 32, decoder, AudioFormat.ENCODING_PCM_16BIT);
            require(fallback.contains("16 位整数 PCM") && !fallback.contains("浮点旁路")
                    && !fallback.contains("引擎") && !fallback.contains("RLPlayer DSP"), "实际整数回退文案");
            StringBuilder report = new StringBuilder("FLOAT_PLAYBACK_NEUTRAL");
            for (int bits : new int[]{32, 64}) {
                writeFixture(input, bits);
                AtomicReference<GrowingPcm> plan = new AtomicReference<>();
                LocalAudio.Rendered rendered = local.renderStreaming(Uri.fromFile(input), 44100, "", new JSONObject(),
                        0, plan::set);
                try {
                    require(rendered.facts.optBoolean("floatPlaybackSource") &&
                            rendered.facts.getString("inputSampleFormat").equals("ieee_float" + bits) &&
                            rendered.facts.getString("dspSampleFormat").isEmpty() &&
                            rendered.facts.getInt("integerQuantizationStages") == 0,
                            "原率中性模式应生成 Float32 AudioTrack 源");
                    try (RandomAccessFile data = new RandomAccessFile(rendered.wav, "r")) {
                        PcmTrackOutput.Wave wave = PcmTrackOutput.Wave.readInput(data);
                        require(wave.floating && wave.bits == 32 && wave.rate == 44100 && wave.channels == 2,
                                "监听文件帧格式");
                        data.seek(wave.offset);
                        require(Integer.reverseBytes(data.readInt()) == 0x35000001 &&
                                Integer.reverseBytes(data.readInt()) == 0xb5800001, "双声道低电平浮点低位");
                    }
                    CountDownLatch ready = new CountDownLatch(1);
                    AtomicReference<String> error = new AtomicReference<>();
                    AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
                    try (PcmTrackOutput output = new PcmTrackOutput(plan.get(), attributes, new PcmTrackOutput.Listener() {
                        @Override public void ready(long durationMs, String representation) { ready.countDown(); }
                        @Override public void completed() {}
                        @Override public void failed(String failure) { error.set(failure); ready.countDown(); }
                    })) {
                        output.start();
                        require(ready.await(3, TimeUnit.SECONDS) && error.get() == null, "真实 AudioTrack 启动 " + error.get());
                        require(output.configuredTrackEncoding() == AudioFormat.ENCODING_PCM_FLOAT &&
                                output.configuredTrackRate() == 44100, "真实浮点 AudioTrack 44100");
                        String evidence = PlaybackService.floatPlaybackEvidence(output.configuredTrackRate(), bits,
                                "", output.configuredTrackEncoding());
                        require(evidence.contains("WAV IEEE float" + bits) && evidence.contains("Float32 交给 Android")
                                && !evidence.contains("引擎") && !evidence.contains("RLPlayer DSP"), "实际浮点输出文案");
                        output.setPlaying(true);
                        long deadline = SystemClock.elapsedRealtime() + 1500;
                        while (output.presentedFrames() == 0 && error.get() == null && SystemClock.elapsedRealtime() < deadline)
                            SystemClock.sleep(10);
                        require(output.presentedFrames() > 0 && error.get() == null, "音轨实际推进帧");
                        report.append(" FP").append(bits).append("→FP32 rendered=").append(output.presentedFrames());
                    }
                } finally { Files.deleteIfExists(rendered.wav.toPath()); }
            }

            LocalAudio.Rendered effect = local.renderStreaming(Uri.fromFile(input), 0, "",
                    new JSONObject().put("volumeDb", -6), 0, ignored -> {});
            try {
                require(!effect.facts.optBoolean("floatPlaybackSource") && effect.facts.optInt("integerQuantizationStages") == 1,
                        "带增益路径保留原整数交付");
            } finally { Files.deleteIfExists(effect.wav.toPath()); }
            writeFixture(input, 16);
            LocalAudio.Rendered integer = local.renderStreaming(Uri.fromFile(input), 0, "", new JSONObject(), 0, ignored -> {});
            try {
                require(!integer.facts.optBoolean("floatPlaybackSource") && integer.facts.getInt("bits") == 16,
                        "整数源保留原链路");
            } finally { Files.deleteIfExists(integer.wav.toPath()); }
            return report + " explicitDSPAndIntegerPreserved=true";
        } finally { Files.deleteIfExists(input.toPath()); }
    }

    private static void writeFixture(File output, int bits) throws Exception {
        int frames = 22050, stride = 2 * bits / 8, bytes = frames * stride;
        ByteBuffer fixture = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        fixture.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short)(bits == 16 ? 1 : 3)).putShort((short)2)
                .putInt(44100).putInt(44100 * stride).putShort((short)stride).putShort((short)bits)
                .putInt(0x61746164).putInt(bytes);
        for (int n = 0; n < frames; n++) {
            float left = Float.intBitsToFloat(n % 2 == 0 ? 0x35000001 : 0xb5000001);
            float right = Float.intBitsToFloat(n % 2 == 0 ? 0xb5800001 : 0x35800001);
            if (bits == 32) fixture.putFloat(left).putFloat(right);
            else if (bits == 64) fixture.putDouble(left).putDouble(right);
            else fixture.putShort((short)0).putShort((short)0);
        }
        Files.write(output.toPath(), fixture.array());
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private FloatPlaybackChecks() {}
}
