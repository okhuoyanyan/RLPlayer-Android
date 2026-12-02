package org.rlplayer.android;

import android.app.Instrumentation;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class AlbumTransitionChecks {
    static String run(Instrumentation test) throws Exception { return run(test, false); }

    static String ordered(Instrumentation test) throws Exception { return run(test, true); }

    private static String run(Instrumentation test, boolean ordered) throws Exception {
        Context context = test.getTargetContext();
        File firstFile = File.createTempFile("album-first-", ".m4a", context.getCacheDir());
        File secondFile = File.createTempFile("album-second-", ".m4a", context.getCacheDir());
        QueueTransitionPolicy.Mode originalMode = QueueTransitionPolicy.mode(context);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> value = new AtomicReference<>();
        CountDownLatch available = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder handle) {
                value.set(((PlaybackService.LocalBinder) handle).service()); available.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { value.set(null); }
        };
        boolean bound = false, isolated = false;
        try {
            copy(test, "album-transition-one.m4a", firstFile);
            copy(test, "album-transition-two.m4a", secondFile);
            double firstIsolation = verifyTone(firstFile, 521, 811);
            double secondIsolation = verifyTone(secondFile, 811, 521);
            MusicLibrary.Track first = track(firstFile, 1), second = track(secondFile, 2);
            require(first.albumKey().equals(second.albumKey()), "两个真实音频采用同一专辑身份");
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && available.await(8, TimeUnit.SECONDS), "连接真实播放服务");
            PlaybackService player = value.get();
            PlaybackService.State original = state(test, player);
            require(!original.playing && !original.preparing, "验收前暂停用户播放");
            isolation.begin(test, player);
            isolated = true;
            if (ordered) return verifyOrdered(test, player, first, secondFile, firstIsolation, secondIsolation);
            test.runOnMainSync(() -> {
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                player.setQueue(Arrays.asList(first, second), 0, "", 1, new JSONObject());
            });
            PlaybackService.State before = await(test, player, s -> s.playing && s.index == 0 && s.positionMs >= 750);
            require(before.processingFacts.mode.equals("system"), "无 DSP 的两段 AAC 在系统 MediaPlayer 路径");
            test.runOnMainSync(player::playPause);
            PlaybackService.State paused = await(test, player, s -> s.paused && s.index == 0);
            SystemClock.sleep(280);
            require(state(test, player).index == 0, "暂停时不自动跳曲");
            test.runOnMainSync(player::playPause);
            long lastOld = -1, firstNew = -1, observedNewMs = -1;
            long deadline = SystemClock.elapsedRealtime() + 7000;
            while (SystemClock.elapsedRealtime() < deadline) {
                PlaybackService.State active = state(test, player);
                require(active.error.isEmpty(), "自动切换期间无播放器错误 " + active.error);
                if (active.index == 0) lastOld = active.positionMs;
                if (active.index == 1 && active.playing) {
                    require(active.processingEvidence.contains("连续专辑自动衔接") && active.track.id.equals(second.id),
                            "进入已自然开播的原生后继播放器");
                    firstNew = active.positionMs;
                    observedNewMs = SystemClock.elapsedRealtime();
                    break;
                }
                SystemClock.sleep(25);
            }
            require(lastOld > 2750 && firstNew >= 0 && firstNew < 600, "前一首播至尾部，后一首从头开始");
            long transition = firstNew;
            PlaybackService.State after = await(test, player, s -> s.index == 1 && s.playing
                    && s.positionMs >= Math.max(250, transition + 120));
            Bundle notice = null;
            for (StatusBarNotification item : context.getSystemService(NotificationManager.class).getActiveNotifications()) {
                if (item.getId() == PlaybackService.NOTIFICATION) notice = item.getNotification().extras;
            }
            require(notice != null && second.id.equals(notice.getString(PlaybackService.NOTIFICATION_TRACK_ID)),
                    "前台播放通知已同步切换到第二首");
            return String.format(java.util.Locale.ROOT,
                    "ALBUM_TRANSITION naturalLink=true firstNearEnd=%d secondStart=%d secondAdvanced=%d observedForMs=%d pauseAt=%d notice=true sourceIsolationDb=%.1f/%.1f deviceMixCapture=false recentRestored=true",
                    lastOld, firstNew, after.positionMs, SystemClock.elapsedRealtime() - observedNewMs,
                    paused.positionMs, firstIsolation, secondIsolation);
        } finally {
            try {
                if (isolated && value.get() != null) isolation.restoreBeforeUnbind(test, value.get());
            } finally {
                if (bound) context.unbindService(connection);
                try {
                    if (isolated) { test.waitForIdleSync(); isolation.saveAndVerify(); }
                    require(QueueTransitionPolicy.mode(context) == originalMode, "真实曲间衔接偏好保持原样");
                } finally {
                    Files.deleteIfExists(firstFile.toPath());
                    Files.deleteIfExists(secondFile.toPath());
                }
            }
        }
    }

    private static String verifyOrdered(Instrumentation test, PlaybackService player, MusicLibrary.Track first,
                                        File secondFile, double firstIsolation, double secondIsolation) {
        MusicLibrary.Track cross = transitionTrack(secondFile, "另一张专辑");
        MusicLibrary.Track untagged = transitionTrack(secondFile, "");
        test.runOnMainSync(() -> {
            player.setRepeat(PlaybackService.REPEAT_OFF);
            player.setShuffle(false);
            player.setDiagnosticQueueTransition(QueueTransitionPolicy.Mode.SAME_ALBUM);
            player.setQueue(Arrays.asList(first, cross), 0, "", 1, new JSONObject());
        });
        await(test, player, s -> s.playing && s.index == 1 && s.positionMs >= 130);
        require(!state(test, player).processingEvidence.contains("自动衔接"), "默认跨专辑走原普通切曲");

        test.runOnMainSync(() -> player.setQueue(Arrays.asList(first, cross), 0, "", 1, new JSONObject()));
        PlaybackService.State before = await(test, player, s -> s.playing && s.index == 0 && s.positionMs >= 450);
        test.runOnMainSync(() -> player.setDiagnosticQueueTransition(QueueTransitionPolicy.Mode.ORDERED_QUEUE));
        PlaybackService.State after = state(test, player);
        require(after.playing && after.index == 0 && after.positionMs >= before.positionMs,
                "打开整队列衔接不重启当前曲");
        PlaybackService.State crossAlbum = await(test, player, s -> s.playing && s.index == 1 && s.positionMs >= 180);
        require(cross.id.equals(crossAlbum.track.id) && crossAlbum.processingEvidence.contains("顺序播放自动衔接"),
                "整个顺序队列模式实际跨专辑衔接");

        test.runOnMainSync(() -> player.setQueue(Arrays.asList(first, cross), 0, "", 1, new JSONObject()));
        await(test, player, s -> s.playing && s.index == 0 && s.positionMs >= 450);
        test.runOnMainSync(() -> player.seekTo(950));
        await(test, player, s -> s.playing && s.index == 0 && s.positionMs >= 1050);
        test.runOnMainSync(player::playPause);
        await(test, player, s -> s.paused && s.index == 0);
        test.runOnMainSync(() -> {
            player.playNext(untagged);
            player.playPause();
        });
        PlaybackService.State next = await(test, player, s -> s.playing && s.index == 1 && s.positionMs >= 180);
        require(untagged.id.equals(next.track.id) && next.processingEvidence.contains("顺序播放自动衔接"),
                "只接替换后无专辑标签的新下一首，并报告实际顺序队列衔接");
        return "ORDERED_QUEUE_TRANSITION defaultCrossAlbumFallback=true preferenceKeptCurrent=true crossAlbum=true seek=true pause=true"
                + " replacementKeptNewSuccessor=true untagged=true nativeLink=true sourceIsolationDb="
                + firstIsolation + "/" + secondIsolation + " deviceMixCapture=false originalSessionRestored=true";
    }

    private static MusicLibrary.Track transitionTrack(File path, String album) {
        return new MusicLibrary.Track("ordered-transition-" + UUID.randomUUID(), Uri.fromFile(path),
                album.isEmpty() ? "无专辑标签试听" : "跨专辑试听", "RLPlayer 工程夹具", album,
                3500, 44100, 16, "audio/mp4", null, "RLPlayer 工程夹具", 2, 1, false, 0, 0, path.getName());
    }

    static String compressedFloat(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        boolean originalPolicy = FloatDecodePolicy.preferred(context);
        File aac = File.createTempFile("qa-decode-", ".m4a", context.getCacheDir());
        File mp3 = File.createTempFile("qa-decode-", ".mp3", context.getCacheDir());
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        AtomicReference<PlaybackService> value = new AtomicReference<>();
        CountDownLatch available = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder handle) {
                value.set(((PlaybackService.LocalBinder) handle).service()); available.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { value.set(null); }
        };
        boolean bound = false, isolated = false;
        try {
            copy(test, "album-transition-one.m4a", aac);
            copy(test, "float-decode-tone.mp3", mp3);
            String softwareEvidence = verifySoftwareMp3(test, context);
            MusicLibrary.Track first = compressedTrack(aac, "AAC", "audio/mp4");
            MusicLibrary.Track second = compressedTrack(mp3, "MP3", "audio/mpeg");
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && available.await(8, TimeUnit.SECONDS), "连接实际播放服务");
            PlaybackService service = value.get();
            PlaybackService.State original = state(test, service);
            require(!original.playing && !original.preparing, "请先暂停原播放");
            isolation.begin(test, service);
            isolated = true;
            test.runOnMainSync(() -> {
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.setShuffle(false);
                service.setDiagnosticPreferFloat(false);
                service.setQueue(java.util.Collections.singletonList(first), 0, "", 1, new JSONObject());
            });
            PlaybackService.State automatic = await(test, service, item -> item.playing && item.positionMs > 70);
            require(automatic.processingFacts.mode.equals("system")
                    && automatic.processingFacts.decodePreference.isEmpty(), "默认无 DSP 继续用系统播放器");
            test.runOnMainSync(() -> service.setDiagnosticPreferFloat(true));
            PlaybackService.State existing = state(test, service);
            require(existing.playing && existing.index == automatic.index
                    && existing.processingFacts.mode.equals("system"), "修改偏好不会中断当前曲");
            StringBuilder report = new StringBuilder("COMPRESSED_FLOAT baseline=MediaPlayer currentUnchanged=true")
                    .append("\n").append(softwareEvidence);
            for (MusicLibrary.Track clip : Arrays.asList(first, second)) {
                test.runOnMainSync(() -> service.setQueue(java.util.Collections.singletonList(clip), 0, "", 1, new JSONObject()));
                PlaybackService.State item = await(test, service, candidate -> candidate.playing && candidate.track != null
                        && candidate.track.id.equals(clip.id) && candidate.positionMs >= 120
                        && (candidate.renderComplete || "preferred_system_fallback".equals(candidate.processingFacts.decodePreference)));
                PlaybackService.ProcessingFacts facts = item.processingFacts;
                String expectedDecoder = clip == second ? PlatformPcmDecoder.SOFTWARE_MP3 : "Android MediaCodec";
                require("preferred".equals(facts.decodePreference) && facts.sourceDecoder.equals(expectedDecoder)
                        && facts.engineVerified && facts.monitorRate > 0 && facts.targetRate == facts.sourceRate,
                        clip.title + " 经 " + expectedDecoder + " 进原率核心，实际 " + facts.sourceDecoder
                                + "/" + facts.mode + "/" + facts.decodePreference);
                boolean float32 = facts.platformPcmEncoding.equals("IEEE float32 PCM");
                if (clip == second) require(float32, "MP3 软件解码必须真实输出浮点");
                if (float32) {
                    String proof = clip.title + " input=" + facts.inputSampleFormat + " dsp=" + facts.dspSampleFormat
                            + " sourceBits=" + facts.sourceBits + " sink=" + facts.monitorEncoding
                            + " audioTrackEncoding=" + facts.audioTrackEncoding + " quantizations=" + facts.integerQuantizationStages;
                    require(facts.inputSampleFormat.equals("ieee_float32") && facts.sourceBits == 32
                            && facts.audioTrackEncoding != 0 && item.presentedFrames > 0, "实际浮点解码并送达 AudioTrack " + proof);
                    if (facts.floatPlaybackSource) {
                        boolean floatSink = facts.audioTrackEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT;
                        boolean integerSink = facts.audioTrackEncoding == android.media.AudioFormat.ENCODING_PCM_16BIT
                                || facts.audioTrackEncoding == android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED
                                || facts.audioTrackEncoding == android.media.AudioFormat.ENCODING_PCM_32BIT;
                        require((floatSink || integerSink) && facts.floatPlaybackBypass == floatSink
                                        && facts.dspSampleFormat.isEmpty() && facts.monitorRate == facts.sourceRate
                                        && facts.integerQuantizationStages == (floatSink ? 0 : 1),
                                "无 DSP 浮点旁路与音轨实际输出一致 " + proof);
                    } else {
                        require(!facts.floatPlaybackBypass && facts.dspSampleFormat.equals("float64")
                                        && facts.integerQuantizationStages == 1,
                                "浮点核心路径与单次整数化一致 " + proof);
                    }
                } else {
                    require((facts.sourceBits == 16 || facts.sourceBits == 24 || facts.sourceBits == 32)
                            && facts.platformPcmEncoding.equals(facts.sourceBits + "-bit 整数 PCM")
                            && !facts.inputSampleFormat.startsWith("ieee_float"),
                            clip.title + " 整数回落必须如实显示");
                }
                report.append("\n").append(clip.title).append(" requested=float32 actual=")
                        .append(facts.platformPcmEncoding).append(" decoder=").append(facts.sourceDecoder)
                        .append(" input=").append(facts.inputSampleFormat)
                        .append(" bits=").append(facts.sourceBits).append(" rate=").append(facts.sourceRate)
                        .append(" monitor=").append(facts.monitorEncoding).append(" position=").append(item.positionMs)
                        .append(" dsp=").append(facts.dspSampleFormat.isEmpty() ? "none" : facts.dspSampleFormat)
                        .append(" integerQuantizations=").append(facts.integerQuantizationStages)
                        .append(" floatBypass=").append(facts.floatPlaybackBypass)
                        .append(" presentedFrames=").append(item.presentedFrames);
            }
            return report.toString();
        } finally {
            try {
                if (isolated && value.get() != null) isolation.restoreBeforeUnbind(test, value.get());
            } finally {
                if (bound) context.unbindService(connection);
                try {
                    if (isolated) { test.waitForIdleSync(); isolation.saveAndVerify(); }
                    require(FloatDecodePolicy.preferred(context) == originalPolicy, "真实偏好未更改");
                } finally {
                    Files.deleteIfExists(aac.toPath());
                    Files.deleteIfExists(mp3.toPath());
                }
            }
        }
    }

    private static String verifySoftwareMp3(Instrumentation test, Context context) throws Exception {
        File encoded = File.createTempFile("qa-vbr-", ".mp3", context.getCacheDir());
        File decoded = File.createTempFile("qa-vbr-", ".wav", context.getCacheDir());
        try {
            copy(test, "float-vbr-gapless.mp3", encoded);
            PlatformPcmDecoder.Decoded result = PlatformPcmDecoder.decode(context, Uri.fromFile(encoded), decoded);
            require(result.decoder.equals(PlatformPcmDecoder.SOFTWARE_MP3) && result.bits == 32,
                    "实际 VBR MP3 由原生浮点软件解码");
            try (java.io.RandomAccessFile wav = new java.io.RandomAccessFile(decoded, "r")) {
                PcmTrackOutput.Wave format = PcmTrackOutput.Wave.readInput(wav);
                require(format.floating && format.channels == 2 && format.rate == 44100 && format.frames == 55127,
                        "Xing/LAME 补偿后必须恢复双声道原长度55127帧，实际 " + format.frames);
                wav.seek(format.offset);
                long offGrid = 0;
                double maxDifference = 0;
                double aligned = 0, energy = 0, referenceEnergy = 0;
                for (int n = 0; n < format.frames; n++) {
                    for (int ch = 0; ch < 2; ch++) {
                        float value = Float.intBitsToFloat(Integer.reverseBytes(wav.readInt()));
                        require(Float.isFinite(value), "FP32 样本须为有限浮点数");
                        double difference = Math.abs(value - Math.rint(value * 32768.0) / 32768.0);
                        if (difference > 1e-7) offGrid++;
                        maxDifference = Math.max(maxDifference, difference);
                        if (n >= 512 && n < format.frames - 512) {
                            double tone = (ch == 0 ? .017 : .013)
                                    * Math.sin(2 * Math.PI * (ch == 0 ? 731 : 1229) * n / 44100.0);
                            aligned += tone * value;
                            energy += value * value;
                            referenceEnergy += tone * tone;
                        }
                    }
                }
                double correlation = aligned / Math.sqrt(energy * referenceEnergy);
                require(offGrid > format.frames && maxDifference > 0.00001 && correlation > 0.999,
                        "VBR浮点样本必须与原正弦对齐且不落在16位网格，r=" + correlation + " offGrid=" + offGrid);
                copy(test, "album-transition-one.m4a", encoded);
                PlatformPcmDecoder.Decoded disguisedAac = PlatformPcmDecoder.decode(context, Uri.fromFile(encoded), decoded);
                require(disguisedAac.decoder.equals("Android MediaCodec"), "AAC 即使扩展名改成 MP3 也不使用 MP3 软件解码");
                return "MP3_FLOAT_VBR originalFrames=55127 offS16Grid=" + offGrid + " maxS16Error=" + maxDifference
                        + " originalSineCorrelation=" + correlation + " disguisedAac=" + disguisedAac.decoder;
            }
        } finally {
            Files.deleteIfExists(encoded.toPath());
            Files.deleteIfExists(decoded.toPath());
        }
    }

    private static MusicLibrary.Track compressedTrack(File path, String codec, String mime) {
        return new MusicLibrary.Track("float-decode-" + UUID.randomUUID(), Uri.fromFile(path), codec,
                "RLPlayer 工程夹具", "压缩格式验证", 3500, 44100, 0,
                mime, null, "RLPlayer 工程夹具", 0, 0, false, 0, 0, path.getName());
    }

    private static MusicLibrary.Track track(File path, int number) {
        return new MusicLibrary.Track("album-transition-" + UUID.randomUUID(), Uri.fromFile(path), "连续专辑试听 " + number,
                "RLPlayer 工程夹具", "连续衔接验证专辑", 3500, 44100, 16,
                "audio/mp4", null, "RLPlayer 工程夹具", number, 1, false, 0, 0, path.getName());
    }

    private static void copy(Instrumentation test, String name, File output) throws Exception {
        try (InputStream input = test.getContext().getAssets().open(name)) {
            Files.copy(input, output.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static double verifyTone(File source, int tone, int rejectionTone) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(source.getPath());
            require(extractor.getTrackCount() == 1, "AAC 测试音仅含音频");
            MediaFormat format = extractor.getTrackFormat(0);
            extractor.selectTrack(0);
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();
            long deadline = SystemClock.elapsedRealtime() + 6000;
            boolean inputDone = false, outputDone = false;
            MediaCodec.BufferInfo details = new MediaCodec.BufferInfo();
            double mainReal = 0, mainImag = 0, unwantedReal = 0, unwantedImag = 0;
            int sample = 0, examined = 0;
            while (!outputDone && sample < 88200 && SystemClock.elapsedRealtime() < deadline) {
                if (!inputDone) {
                    int input = codec.dequeueInputBuffer(10000);
                    if (input >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(input);
                        int bytes = extractor.readSampleData(buffer, 0);
                        inputDone = bytes < 0;
                        codec.queueInputBuffer(input, 0, Math.max(0, bytes), inputDone ? 0 : extractor.getSampleTime(),
                                inputDone ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        if (!inputDone) extractor.advance();
                    }
                }
                int output = codec.dequeueOutputBuffer(details, 10000);
                if (output < 0) continue;
                ByteBuffer buffer = codec.getOutputBuffer(output).order(ByteOrder.LITTLE_ENDIAN);
                buffer.position(details.offset); buffer.limit(details.offset + details.size);
                while (buffer.remaining() >= 2) {
                    short reading = buffer.getShort();
                    if (sample >= 44100 && sample < 88200) {
                        double expectedPhase = 2 * Math.PI * tone * sample / 44100;
                        double unwantedPhase = 2 * Math.PI * rejectionTone * sample / 44100;
                        mainReal += reading * Math.cos(expectedPhase); mainImag += reading * Math.sin(expectedPhase);
                        unwantedReal += reading * Math.cos(unwantedPhase); unwantedImag += reading * Math.sin(unwantedPhase);
                        examined++;
                    }
                    sample++;
                }
                outputDone = (details.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                codec.releaseOutputBuffer(output, false);
            }
            double main = Math.hypot(mainReal, mainImag), unwanted = Math.hypot(unwantedReal, unwantedImag);
            double amplitude = examined == 0 ? 0 : main * 2 / examined / 32768;
            double rejection = 20 * Math.log10(Math.max(1, unwanted) / Math.max(1, main));
            require(examined == 44100 && amplitude > .008 && amplitude < .04 && rejection < -35,
                    "独立解码存在预期的低电平音频，另一源音调能量可忽略");
            return rejection;
        } finally {
            if (codec != null) codec.release();
            extractor.release();
        }
    }

    private static PlaybackService.State state(Instrumentation test, PlaybackService player) {
        AtomicReference<PlaybackService.State> snapshot = new AtomicReference<>();
        test.runOnMainSync(() -> snapshot.set(player.state()));
        return snapshot.get();
    }

    private static PlaybackService.State await(Instrumentation test, PlaybackService player,
                                               Predicate<PlaybackService.State> condition) {
        long until = SystemClock.elapsedRealtime() + 8000;
        while (SystemClock.elapsedRealtime() < until) {
            PlaybackService.State snapshot = state(test, player);
            require(snapshot.error.isEmpty(), snapshot.error);
            if (condition.test(snapshot)) return snapshot;
            SystemClock.sleep(35);
        }
        throw new AssertionError("等待实际播放状态超时");
    }

    private static void require(boolean ok, String text) { if (!ok) throw new AssertionError(text); }
}
