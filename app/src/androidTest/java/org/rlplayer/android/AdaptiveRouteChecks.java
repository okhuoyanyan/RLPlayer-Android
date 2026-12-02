package org.rlplayer.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class AdaptiveRouteChecks {
    static String run(Instrumentation test, Bundle options) throws Exception {
        checkPolicy();
        boolean fast = options != null && ("fast".equals(options.getString("adaptive_route"))
                || "fast".equals(options.getString("adaptive_route_checks")));
        Context context = test.getTargetContext();
        LocalAudio local = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        MusicLibrary.Track source = source(context, local, options == null ? "" : options.getString("adaptive_route_source", ""));
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        CountDownLatch joined = new CountDownLatch(1);
        AtomicReference<PlaybackService> player = new AtomicReference<>();
        ServiceConnection binding = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                player.set(((PlaybackService.LocalBinder)binder).service());
                joined.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { player.set(null); }
        };
        Activity activity = null;
        boolean bound = false, diagnostic = false;
        try {
            activity = test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            bound = context.bindService(PlaybackService.intent(context), binding, Context.BIND_AUTO_CREATE);
            require(bound && joined.await(8, TimeUnit.SECONDS), "未连接播放服务");
            test.waitForIdleSync();
            PlaybackService service = player.get();
            isolation.begin(test, service);
            diagnostic = true;
            test.runOnMainSync(() -> {
                service.setRepeat(PlaybackService.REPEAT_OFF);
                service.setShuffle(false);
            });
            StringBuilder summary = new StringBuilder("ADAPTIVE_ROUTE_POLICY_PASS; TF=" + source.sourceName);
            for (int mode : fast ? new int[]{64} : new int[]{4, 32, 256}) {
                boolean dsd = mode >= 64;
                JSONObject effects = new JSONObject().put("volumeDb", -54).put("pcmBackend", "cpu");
                if (dsd) effects.put("dsdMultiple", mode).put("sdmPreset", "poly-sinc-hb-s-2s");
                long started = SystemClock.elapsedRealtime();
                String label = dsd ? "DSD" + mode : "PCM" + mode + "x";
                mark(test, label + " BEGIN t=" + started + " sourceHz=" + source.sampleRate);
                test.runOnMainSync(() -> service.setQueue(Collections.singletonList(source), 0, "poly-sinc-short-2s",
                        dsd ? 1 : mode, effects));
                long firstAt = 0, firstHead = 0, nextReport = started;
                boolean firstComplete = false;
                String firstReason = "";
                double firstConservative = 0;
                PlaybackService.State state;
                while (true) {
                    state = state(test, service);
                    long now = SystemClock.elapsedRealtime();
                    require(state.error.isEmpty(), state.error);
                    if (firstAt == 0 && state.playing && state.presentedFrames > 0) {
                        firstAt = now;
                        firstHead = state.presentedFrames;
                        firstComplete = state.renderComplete;
                        firstReason = state.processingFacts.preparationReason;
                        firstConservative = state.processingFacts.startupConservativeX;
                        mark(test, label + " FIRST_HEAD " + observed(state, started, now));
                    }
                    if (now >= nextReport) {
                        mark(test, label + " SAMPLE " + observed(state, started, now));
                        nextReport = now + 1500;
                    }
                    if (firstAt > 0 && now - firstAt >= 4000 || firstAt == 0 && now - started >= 12_000) break;
                    SystemClock.sleep(100);
                }
                require(state.targetRate == source.sampleRate * mode, "DSP 目标倍率与请求不一致");
                if (firstAt > 0) {
                    require(state.monitorRate > 0 && state.monitorRate % 44100 == 0
                                    && state.processingFacts.audioTrackRate == state.monitorRate
                                    && state.presentedFrames - firstHead >= state.monitorRate * 2L,
                            "AudioTrack 未按同族速率持续出帧: " + label);
                    summary.append("\n").append(label).append(" firstHeadMs=").append(firstAt - started)
                            .append(" headDelta=").append(state.presentedFrames - firstHead);
                } else {
                    require(dsd, "PCM 未在上限内出帧: " + label);
                    summary.append("\n").append(label).append(" prefill_only startupLimitMs=12000");
                }
                summary.append(" ").append(observed(state, started, SystemClock.elapsedRealtime()));
                if (fast && firstAt > 0) {
                    boolean sustained = !firstComplete && "sustained_throughput".equals(firstReason);
                    require(!sustained || firstConservative >= 1.0, "DSD64 持续流式起播缺少保守速度余量");
                    summary.append(" FAST_DSD64=").append(sustained ? "sustained_before_eof"
                            : firstComplete ? "completed_before_first_head" : firstReason)
                            .append(" firstDecision=").append(firstReason)
                            .append(" firstConservativeX=").append(firstConservative);
                }
                mark(test, label + " END " + observed(state, started, SystemClock.elapsedRealtime()));
                test.runOnMainSync(service::stop);
            }
            return summary.toString();
        } finally {
            try {
                if (diagnostic && player.get() != null) isolation.restoreBeforeUnbind(test, player.get());
            } finally {
                if (activity != null) {
                    Activity opened = activity;
                    test.runOnMainSync(opened::finish);
                }
                if (bound) context.unbindService(binding);
                test.waitForIdleSync();
                if (diagnostic) isolation.saveAndVerify();
            }
        }
    }

    private static MusicLibrary.Track source(Context context, LocalAudio audio, String needle) {
        MusicLibrary.Track result = null;
        for (Uri uri : TfReadChecks.authorizedWaves(context)) {
            String name = TfReadChecks.documentName(uri);
            String folded = name.toLowerCase(Locale.ROOT);
            if (!needle.isBlank() && !folded.contains(needle.toLowerCase(Locale.ROOT))) continue;
            LocalAudio.PcmSource wav = audio.sourcePcm(uri);
            if (wav == null || wav.rate != 44100 || wav.channels != 2 || wav.frames < wav.rate * 16L) continue;
            result = new MusicLibrary.Track("adaptive-route-tf", uri, name, "", "",
                    wav.frames * 1000 / wav.rate, wav.rate, wav.bits, "audio/wav", null);
            if (folded.contains("kanon") || !needle.isBlank()) break;
        }
        require(result != null, "缺少已授权的 44.1 kHz 双声道 TF WAV");
        return result;
    }

    private static PlaybackService.State state(Instrumentation test, PlaybackService player) {
        AtomicReference<PlaybackService.State> result = new AtomicReference<>();
        test.runOnMainSync(() -> result.set(player.state()));
        return result.get();
    }

    private static String observed(PlaybackService.State state, long started, long now) {
        PlaybackService.ProcessingFacts facts = state.processingFacts;
        return String.format(Locale.ROOT, "t=%d elapsedMs=%d sourceHz=%d targetHz=%d audioTrackHz=%d monitorHz=%d "
                        + "head=%d rendered=%d complete=%s policy=%s/%s avgX=%.3f recentX=%.3f conservativeX=%.3f "
                        + "route=%s routeAdvertisedHz=%s actualHalHz=unobserved",
                now, now - started, facts.sourcePcmRate > 0 ? facts.sourcePcmRate : facts.sourceRate,
                state.targetRate, facts.audioTrackRate, state.monitorRate, state.presentedFrames, state.renderedFrames,
                state.renderComplete, facts.preparationMode, facts.preparationReason,
                facts.productionRealtimeX, facts.recentRealtimeX, facts.conservativeRealtimeX,
                state.outputDevice, Arrays.toString(facts.routeAdvertisedRates));
    }

    private static void mark(Instrumentation test, String line) {
        Bundle report = new Bundle();
        report.putString("stream", "\nADAPTIVE_ROUTE " + line + "\n");
        test.sendStatus(0, report);
    }

    private static void checkPolicy() {
        GrowingPcm fast = plan(1024, 40);
        fast.publish(100, 100);
        fast.publish(95_000, 600);
        require(!fast.readyAt(0, 600), "高档在观测窗口不足时早放行");
        fast.publish(145_000, 1100);
        require(fast.readyAt(0, 1100) && fast.preparationReason().equals("sustained_throughput"),
                "高档有可靠实测余量仍无法流式");
        fast.underrun();
        require(!fast.readyAt(0, 1100) && fast.preparationReason().equals("underrun_wait_for_completion"),
                "欠载后再次误放行");
        GrowingPcm slow = plan(256, 40);
        slow.publish(100, 100);
        slow.publish(30_000, 600);
        slow.publish(50_000, 1100);
        require(!slow.readyAt(0, 1100) && slow.preparationReason().equals("insufficient_throughput"),
                "首段速度快但当前吞吐不足时误放行");
        GrowingPcm stale = plan(512, 40);
        stale.publish(100, 100);
        stale.publish(600_000, 1000);
        require(!stale.readyAt(0, 2500) && stale.preparationReason().equals("insufficient_throughput"),
                "旧速度观测在停止推进后误放行");
        GrowingPcm nearlyDone = plan(256, 8);
        nearlyDone.publish(100, 100);
        nearlyDone.publish(320_000, 9000);
        require(nearlyDone.readyAt(0, 9000) && nearlyDone.preparationReason().equals("buffer_covers_remaining"),
                "保守估算已经覆盖曲尾仍不允许启动");

        GrowingPcm coldRaw = plan(256, 300);
        coldRaw.rawDsdWire = true;
        coldRaw.enableDsdStreaming(0, 6 * 44100);
        coldRaw.publish(100, 100);
        coldRaw.publish(62000, 1100);
        require(!coldRaw.readyAt(0, 1100), "高倍率原生USB瞬间能跑满时仍应等持续测量");
        coldRaw.publish(120000, 2100);
        require(!coldRaw.readyAt(0, 2100), "高倍率原生USB不足持续观测时间");
        coldRaw.publish(193000, 3350);
        require(coldRaw.readyAt(0, 3350), "高倍率原生USB实测保持充足时仍未开流");

        GrowingPcm slowRaw = plan(256, 300);
        slowRaw.rawDsdWire = true;
        slowRaw.enableDsdStreaming(0, 6 * 44100);
        slowRaw.publish(100, 100);
        slowRaw.publish(60000, 3500);
        require(!slowRaw.readyAt(0, 3500) && slowRaw.failure == null, "慢速应先等测量容量");
        slowRaw.publish(256000, 14800);
        require(!slowRaw.readyAt(0, 14800) && slowRaw.failure != null
                && slowRaw.failure.contains("较低倍率"), "慢速长源到测量容量应明确拒绝开流");

        // Recorded short source after the device fell back from GPU at cold startup.
        GrowingPcm shortDsf = rawDsfPlan(24);
        shortDsf.publish(32768, 4164);
        shortDsf.publish(2768779, 6116);
        require(!shortDsf.readyAt(0, 6116), "短DSF仍应有至少两秒实测缓冲");
        shortDsf.publish(3538827, 6621);
        require(shortDsf.readyAt(0, 6621), "短DSF的实测缓冲足以覆盖剩余播放，应放行");

        for (int seconds : new int[]{24, 31, 300}) {
            GrowingPcm bounded = rawDsfPlan(seconds);
            bounded.publish(100, 100);
            long wallAtCapacity = seconds == 24 ? 5400 : 3900;
            bounded.publish(5510000, wallAtCapacity);
            require(!bounded.readyAt(0, wallAtCapacity) && bounded.failure != null,
                    "缓冲不足的24s和未达到持续门槛的31s/300s必须继续明确拒播");
        }

        checkExtendedRawDsfStartup();

        GrowingPcm pcm24 = plan(1024, 24);
        pcm24.rawDsdWire = true;
        pcm24.enableDsdStreaming(0, 4 * 44100);
        pcm24.publish(100, 100);
        pcm24.publish(172000, 3900);
        require(!pcm24.readyAt(0, 3900) && pcm24.failure != null, "普通PCM的24秒策略不得因DSF例外而改变");

        GrowingPcm recordedPcm = rawPcmPlan(1024, 10, 12);
        recordedPcm.publish(100, 100);
        recordedPcm.publish(7778772, 11608);
        require(!recordedPcm.readyAt(0, 11608), "开播前约0.48×，必须锁定完整预缓冲");
        recordedPcm.publish(8114644, 12110);
        require(!recordedPcm.readyAt(0, 12110) && recordedPcm.preparationReason().equals("short_raw_pcm_prebuffer"),
                "实际5.75秒预缓冲不能再次早开USB");
        recordedPcm.publish(14112000, 27700);
        require(!recordedPcm.readyAt(0, 27700), "还未确认尾部和帧数时不应开流");
        completeRawPcm(recordedPcm, 14112000);
        require(recordedPcm.readyAt(0, 27710), "慢速短源完整生成后应允许播放");

        GrowingPcm extremelySlow = rawPcmPlan(1024, 10, 12);
        extremelySlow.publish(100, 100);
        extremelySlow.publish(1411200, 7100);
        require(!extremelySlow.readyAt(0, 7100) && extremelySlow.failure == null
                && extremelySlow.preparationReason().equals("short_raw_pcm_prebuffer"), "极慢短源也可等待完整预缓冲");
        Thread.currentThread().interrupt();
        try {
            extremelySlow.awaitDsdCapacity(12L * 1411200 + 1);
            throw new AssertionError("预缓冲不能吞掉取消");
        } catch (java.util.concurrent.CancellationException expected) {
            require(!extremelySlow.done, "取消不可标为生成完成");
        } finally {
            Thread.interrupted();
        }

        GrowingPcm overflow = rawPcmPlan(1024, 13, 12);
        overflow.publish(100, 100);
        overflow.publish(2822400, 4100);
        require(!overflow.readyAt(0, 4100) && overflow.failure != null && overflow.failure.contains("现有缓冲"),
                "慢速短曲装不下时应提前告知，避免等到环满");
        GrowingPcm realtime = rawPcmPlan(1024, 10, 12);
        realtime.publish(100, 100);
        realtime.publish(2400000, 1100);
        require(realtime.readyAt(0, 1100), "确实可实时的10秒普通PCM仍应正常边生成边播");
        GrowingPcm pcm256 = rawPcmPlan(256, 10, 12);
        pcm256.publish(100, 100);
        pcm256.publish(2500000, 7600);
        require(pcm256.readyAt(0, 7600), "已有PCM256缓冲覆盖不应受1024规则影响");

        GrowingPcm slowGpu = new GrowingPcm(null, new PcmTrackOutput.Wave(2, 44100, 32, 8, 44, 44100L * 300),
                44100 * 1024, 1024, 176400, 2822400L * 300, 1, 1, 2822400, 1, "DSF");
        slowGpu.rawDsdWire = true;
        slowGpu.enableDsdStreaming(0, 4 * 44100);
        slowGpu.enableRawDsdGpuStartTrial();
        slowGpu.publishInitialFacts("{\"ok\":true,\"monitorRate\":44100,\"monitorBits\":32,"
                + "\"usedGpu\":true,\"gpuDispatchBlocks\":12}");
        slowGpu.publish(100, 100);
        slowGpu.publish(42000, 3200);
        require(!slowGpu.readyAt(0, 3200) && slowGpu.failure == null, "GPU运行慢时尚未填满试验环");
        slowGpu.publish(170000, 12800);
        require(!slowGpu.readyAt(0, 12800) && slowGpu.failure == null
                && slowGpu.preparationReason().equals("gpu_throughput_cpu_retry"), "GPU低速应在启播前请求CPU回退");
        try {
            slowGpu.awaitDsdCapacity(170001);
            throw new AssertionError("GPU 生产者没有收到回退信号");
        } catch (GrowingPcm.RetryRawDsdWithCpu expected) {
            slowGpu.resetForRawDsdCpuRetry();
        }
        require(slowGpu.frames == 0 && slowGpu.reportedFacts() == null && !slowGpu.readyAt(0, 12900),
                "CPU回退前必须舍弃全部试验期间的位流");

        GrowingPcm declining = plan(1024, 300);
        declining.rawDsdWire = true;
        declining.enableDsdStreaming(0, 4 * 44100);
        declining.publish(100, 100);
        declining.publish(176000, 1900);
        require(declining.readyAt(0, 1900), "持续测试未成功启动");
        require(!declining.preferCpuDsdInterpolation(1900), "USB尚未消耗前不能更改后端");
        feedRawDsdBuffer(declining, 165000, 3.99);
        require(!declining.preferCpuDsdInterpolation(165000), "满环保持GPU");
        feedRawDsdBuffer(declining, 183000, 3.55);
        require(!declining.preferCpuDsdInterpolation(183000), "首次降低时先确认趋势");
        feedRawDsdBuffer(declining, 185000, 3.52);
        require(!declining.preferCpuDsdInterpolation(185000), "短抖动不应切换");
        feedRawDsdBuffer(declining, 188000, 3.39);
        require(declining.preferCpuDsdInterpolation(188000), "持续下降应在还有三秒以上缓冲时转CPU");
        feedRawDsdBuffer(declining, 190000, 3.90);
        require(declining.preferCpuDsdInterpolation(190000), "同一播放在恢复后也不反复切回GPU");
    }

    private static void feedRawDsdBuffer(GrowingPcm plan, long now, double secondsAhead) {
        long consumed = now * 44100 / 1000;
        plan.consumeAt(consumed);
        plan.publish(consumed + Math.round(secondsAhead * 44100), now);
    }

    private static void checkExtendedRawDsfStartup() {
        int rate = 1411200;
        GrowingPcm fast = rawDsfPlan(300, 8);
        fast.publish(100, 100);
        fast.publish(rate * 2L, 1100);
        require(!fast.readyAt(0, 1100), "快速路径仍须满足原有水位");
        fast.publish(rate * 4L, 2100);
        require(fast.readyAt(0, 2100), "增大环形缓存不应拖慢快速起播");

        GrowingPcm near = rawDsfPlan(300, 8);
        near.publish(100, 100);
        for (int seconds = 1; seconds <= 6; ++seconds) {
            long now = seconds * 1000L + 100;
            near.publish(rate * (long)seconds + 100, now);
            require(near.readyAt(0, now) == (seconds == 6), "约实时的300秒曲目须按余量缓冲后启动");
            require(near.failure == null, "观测近实时吞吐期间不能提前拒播");
        }

        GrowingPcm longSource = rawDsfPlan(3600, 8);
        longSource.publish(100, 100);
        for (int seconds = 1; seconds <= 8; ++seconds) {
            long now = seconds * 1000L + 100;
            longSource.publish(Math.min(8L * rate, seconds * (long)rate + 100), now);
            require(!longSource.readyAt(0, now) && longSource.failure == null,
                    "同样的产速和缓存不能覆盖一小时曲目，也不能假定已背压");
        }
        require(!longSource.readyAt(0, 15101) && longSource.failure != null,
                "等待时间达到上限后必须拒绝没有安全余量的长曲目");

        GrowingPcm blocked = rawDsfPlan(3600, 8);
        blocked.publish(100, 100);
        for (int seconds = 1; seconds <= 8; ++seconds) {
            blocked.publish(Math.min(8L * rate, seconds * (long)rate + 100), seconds * 1000L + 100);
        }
        java.util.concurrent.atomic.AtomicBoolean writerStopped = new java.util.concurrent.atomic.AtomicBoolean();
        Thread writer = new Thread(() -> {
            try {
                blocked.awaitDsdCapacity(8L * rate + 1);
            } catch (java.util.concurrent.CancellationException stopped) {
                writerStopped.set(blocked.failure != null);
            }
        });
        writer.start();
        try {
            long waitUntil = System.nanoTime() + 1_000_000_000L;
            while (writer.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < waitUntil) Thread.yield();
            require(writer.getState() == Thread.State.TIMED_WAITING, "必须让生产者真实阻塞在下一次写入");
            require(!blocked.readyAt(0, 8125) && blocked.failure != null && blocked.rawDsdStartupMeasuredMs == 8000,
                    "到达真实容量后立即决定，挂起等待不能计入产速分母");
            writer.join(1000);
            require(writerStopped.get() && !writer.isAlive(), "起播拒绝后必须释放等待缓存的生产者");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        } finally {
            writer.interrupt();
        }

        GrowingPcm dipping = rawDsfPlan(300, 8);
        dipping.publish(100, 100);
        double publishedSeconds = 0;
        for (int seconds = 1; seconds <= 7; ++seconds) {
            publishedSeconds += seconds <= 3 ? 1.06 : 0.94;
            long now = seconds * 1000L + 100;
            dipping.publish(Math.round(publishedSeconds * rate) + 100, now);
            require(!dipping.readyAt(0, now), "尾窗持续不足时不能用首段较高的累计速率放行");
        }
        require(!dipping.readyAt(0, 15101) && dipping.failure != null, "持续低于实时必须明确拒绝");
    }

    private static GrowingPcm rawPcmPlan(int level, int seconds, int ringSeconds) {
        int rate = 44100, carrier = rate * level / 32;
        var stream = new GrowingPcm(null, new PcmTrackOutput.Wave(2, carrier, 32, 8, 44, carrier * (long) seconds),
                rate * level, level, rate, rate * (long) seconds, 1, 1, rate, 16, "WAV");
        stream.rawDsdWire = true;
        stream.enableDsdStreaming(0, carrier * ringSeconds);
        return stream;
    }

    private static void completeRawPcm(GrowingPcm plan, long frames) {
        try {
            plan.finish(new JSONObject().put("outputFrames", frames));
        } catch (org.json.JSONException invalid) {
            throw new AssertionError(invalid);
        }
    }

    private static GrowingPcm rawDsfPlan(int seconds) {
        return rawDsfPlan(seconds, 4);
    }

    private static GrowingPcm rawDsfPlan(int seconds, int ringSeconds) {
        int carrier = 1411200;
        var stream = new GrowingPcm(null, new PcmTrackOutput.Wave(2, carrier, 32, 8, 44, carrier * (long) seconds),
                45158400, 1024, 176400, 2822400L * seconds, 1, 1, 2822400, 1, "DSF");
        stream.rawDsdWire = true;
        stream.enableDsdStreaming(0, carrier * ringSeconds);
        return stream;
    }

    private static GrowingPcm plan(int level, int seconds) {
        return new GrowingPcm(null, new PcmTrackOutput.Wave(2, 44100, 16, 4, 44, 44100L * seconds),
                44100 * level, level, 44100, 44100L * seconds, 1, 1, 44100, 16, "WAV");
    }

    private static void require(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}
