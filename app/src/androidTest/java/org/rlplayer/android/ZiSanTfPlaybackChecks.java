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
import android.provider.DocumentsContract;

import org.json.JSONObject;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class ZiSanTfPlaybackChecks {
    private static final String PROVIDER = "com.android.externalstorage.documents";
    private static final String PREFIX = "4A21-0000:Music/TEST站测评曲/";

    static String run(Instrumentation test, Bundle args) throws Exception {
        boolean line = "1".equals(args.getString("zisan_tf_line"));
        int gainDb = line ? -24 : -72;
        int seconds = Integer.parseInt(args.getString("zisan_tf_seconds", "18"));
        require(seconds >= 16 && seconds <= 22, "观察窗口须为16–22秒");
        Context context = test.getTargetContext();
        UsbManager manager = context.getSystemService(UsbManager.class);
        UsbDevice dac = null;
        require(manager != null, "USB 管理器不可用");
        for (UsbDevice candidate : UsbExclusive.devices(manager)) {
            if (candidate.getVendorId() != 0x152a || candidate.getProductId() != 0x8807) continue;
            require(dac == null, "只连接一台 ZiSan 再验收");
            dac = candidate;
        }
        require(dac != null && manager.hasPermission(dac), "需要已授权的 ZiSan 152a:8807");
        final UsbDevice target = dac;
        Candidate chosen = select(context, seconds, args.getString("zisan_tf_name", ""));
        MusicLibrary.Track track = chosen.track;
        int rate = chosen.source.rate;
        int bits = chosen.source.bits;
        boolean flac = track.sourceName.toLowerCase(Locale.ROOT).endsWith(".flac");
        String source = "ZISAN_TF verifiedTf=true name=" + track.sourceName.replace('\n', ' ').replace('\r', ' ')
                + " origin=" + chosen.origin + " codec=" + (flac ? "FLAC" : "WAV") + " source=" + rate
                + "/" + bits + " lengthMs=" + track.durationMs + " gainDb=" + gainDb;
        deliver(test, source);

        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        Map<String, ?> preferences = context.getSharedPreferences("rlplayer_usb_output", 0).getAll();
        AtomicReference<PlaybackService> service = new AtomicReference<>();
        CountDownLatch arrived = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                service.set(((PlaybackService.LocalBinder) binder).service());
                arrived.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) {}
        };
        MainActivity activity = null;
        boolean bound = false, isolated = false;
        try {
            activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            bound = context.bindService(PlaybackService.intent(context), connection, Context.BIND_AUTO_CREATE);
            require(bound && arrived.await(8, TimeUnit.SECONDS), "连接正式播放服务");
            PlaybackService player = service.get();
            PlaybackService.State previous = StudioListenChecks.read(test, player);
            require(!previous.playing && !previous.preparing, "请先暂停现有播放");
            isolation.begin(test, player);
            isolated = true;
            JSONObject settings = new JSONObject().put("playbackMode", "bit_perfect");
            long begin = SystemClock.elapsedRealtime();
            long epoch = System.currentTimeMillis(), captured = SystemClock.elapsedRealtime();
            if (line) deliver(test, "ZISAN_ANALOG_ORIGIN route=tf-pcm epochMs=" + epoch
                    + " elapsedMs=" + begin + " elapsedAfterClockMs=" + captured
                    + " clockCaptureMs=" + (captured - begin) + " gainDb=" + gainDb);
            test.runOnMainSync(() -> {
                player.setUsbExclusive(target);
                player.setUsbExclusiveVolume((float) Math.pow(10, gainDb / 20.0));
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.setShuffle(false);
                player.setQueue(Collections.singletonList(track), 0, "", 1, settings);
            });
            long deadline = begin + 30000;
            PlaybackService.State first;
            do {
                first = StudioListenChecks.read(test, player);
                require(first.error.isEmpty(), first.error);
                if (first.playing && first.processingFacts.usbCompletedFrames > 0) break;
                SystemClock.sleep(40);
            } while (SystemClock.elapsedRealtime() < deadline);
            require(first.playing && first.processingFacts.usbCompletedFrames > 0, "ZiSan 未完成首批真实USB帧");
            long start = SystemClock.elapsedRealtime();
            validated(first, track.id, rate, bits, gainDb);
            long ticks = 0, lastTick = start, lastAdvance = start, largestGap = 0;
            long previousFrames = first.processingFacts.usbCompletedFrames, sampledFrames = previousFrames;
            long localDrops = 0, inactiveSamples = 0, bufferingSamples = 0;
            PlaybackService.State state = first;
            while (SystemClock.elapsedRealtime() < start + seconds * 1000L) {
                SystemClock.sleep(40);
                state = StudioListenChecks.read(test, player);
                validated(state, track.id, rate, bits, gainDb);
                long now = SystemClock.elapsedRealtime();
                long frames = state.processingFacts.usbCompletedFrames;
                if (!state.processingFacts.usbSessionActive) inactiveSamples++;
                if (state.buffering) bufferingSamples++;
                if (frames > previousFrames) {
                    largestGap = Math.max(largestGap, now - lastAdvance);
                    lastAdvance = now;
                    previousFrames = frames;
                }
                if (now - lastTick >= 500) {
                    JSONObject usb = new JSONObject(state.processingFacts.usbStats);
                    long delta = frames - sampledFrames;
                    if (delta < rate * (now - lastTick) * 0.0008) localDrops++;
                    deliver(test, "ZISAN_TF_SAMPLE elapsedMs=" + (now - start) + " windowMs=" + (now - lastTick)
                            + " deltaFrames=" + delta + " completed=" + frames
                            + " clock=" + usb.optInt("clockRate") + " errors=" + usb.optLong("errors")
                            + " feedback=" + usb.optLong("feedbackPackets") + " underruns="
                            + state.processingFacts.usbUnderruns + " sessions=" + state.processingFacts.usbSessionStarts
                            + " drains=" + usb.optLong("outputQueueDrainsWhileFeeding", -1)
                            + " maxUsbReapUs=" + usb.optLong("maxOutputReapGapUs", -1)
                            + " maxFeedbackGapUs=" + usb.optLong("maxFeedbackReapGapUs", -1)
                            + " buffering=" + state.buffering + " usbActive=" + state.processingFacts.usbSessionActive);
                    ++ticks;
                    sampledFrames = frames;
                    lastTick = now;
                }
            }
            largestGap = Math.max(largestGap, SystemClock.elapsedRealtime() - lastAdvance);
            PlaybackService.ProcessingFacts facts = state.processingFacts;
            JSONObject usb = new JSONObject(facts.usbStats);
            String result = source + " firstMs=" + (start - begin) + " windowSamples=" + ticks
                    + " clockHz=" + usb.getInt("clockRate") + " usbBits=" + facts.usbBits
                    + " usbAlt=" + usb.getInt("alt") + " usbSubslotBytes=" + usb.getInt("subslotBytes")
                    + " containerPreservesSourceBits=true actualDigitalGain=" + facts.usbGain
                    + " observedMaxPosGapMs=" + largestGap + " slow500msWindows=" + localDrops
                    + " inactiveSamples=" + inactiveSamples + " bufferingSamples=" + bufferingSamples
                    + " nativeErrors=" + usb.getLong("errors") + " underruns=" + facts.usbUnderruns
                    + " sessions=" + facts.usbSessionStarts + " stats=" + facts.usbStats;
            deliver(test, result);
            require(ticks >= seconds - 1 && localDrops == 0 && largestGap < 350
                    && usb.getLong("errors") == 0 && usb.getLong("outputQueueDrainsWhileFeeding") == 0
                    && usb.optLong("feedbackPackets") > 0
                    && facts.usbUnderruns == 0 && facts.usbSessionStarts == 1
                    && inactiveSamples == 0 && bufferingSamples == 0, result);
            return result;
        } finally {
            try {
                if (isolated) isolation.restoreBeforeUnbind(test, service.get());
            } finally {
                if (bound) context.unbindService(connection);
                if (activity != null) test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                if (isolated) isolation.saveAndVerify();
                require(preferences.equals(context.getSharedPreferences("rlplayer_usb_output", 0).getAll()),
                        "USB 用户偏好发生变化");
            }
        }
    }

    private static void validated(PlaybackService.State state, String id, int rate, int bits, int gainDb) throws Exception {
        PlaybackService.ProcessingFacts facts = state.processingFacts;
        require(state.error.isEmpty() && state.playing && state.track != null && id.equals(state.track.id),
                "实际试播中断：" + state.error + " " + state.message);
        JSONObject usb = new JSONObject(facts.usbStats);
        int wireBits = bits == 16 ? 32 : bits;
        int wireAlt = wireBits == 24 ? 2 : 1;
        double expectedGain = Math.pow(10, gainDb / 20.0);
        require(facts.usbExclusive && facts.audioTrackRate == 0 && state.presentedFrames == 0
                && state.multiplier == 1 && state.dsdMultiple == 0 && facts.usbRate == rate && facts.targetRate == rate
                && facts.sourceRate == rate && facts.sourceBits == bits && facts.usbBits == wireBits
                && usb.getInt("bits") == wireBits && usb.getInt("subslotBytes") == 4
                && usb.getInt("alt") == wireAlt
                && VerifiedOutputFormats.alternateConfirmed(usb)
                && Math.abs(facts.usbGain - expectedGain) <= expectedGain * 0.00001
                && usb.getInt("clockRate") == rate && usb.optBoolean("clockVerified")
                && "PCM".equals(usb.optString("format")), "必须是已核对DAC时钟、受控电平的原率USB PCM：sourceBits=" + bits
                + " expectedWireBits=" + wireBits + " expectedAlt=" + wireAlt + " gainDb=" + gainDb
                + " actualGain=" + facts.usbGain + " " + usb);
    }

    private static Candidate select(Context context, int seconds, String requested) throws Exception {
        Map<Uri, MusicLibrary.Track> candidates = new LinkedHashMap<>();
        for (MusicLibrary.Track entry : MusicLibrary.get(context).tracks()) {
            if (!entry.isCueTrack() && eligible(entry.uri, requested)) candidates.put(entry.uri, entry);
        }
        for (Uri uri : TfReadChecks.authorizedWaves(context))
            if (eligible(uri, requested) && !candidates.containsKey(uri)) candidates.put(uri, null);
        LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        Candidate selected = null;
        for (Map.Entry<Uri, MusicLibrary.Track> entry : candidates.entrySet()) {
            Uri uri = entry.getKey();
            LocalAudio.PcmSource pcm;
            try { pcm = audio.sourcePcm(uri); } catch (SecurityException unavailable) { continue; }
            if (pcm == null || (pcm.rate != 44100 && pcm.rate != 48000) || pcm.channels != 2
                    || (pcm.bits != 16 && pcm.bits != 24 && pcm.bits != 32)
                    || pcm.frames < (seconds + 10L) * pcm.rate) continue;
            String name = TfReadChecks.documentName(uri);
            boolean flac = name.toLowerCase(Locale.ROOT).endsWith(".flac");
            int rank = flac && pcm.bits == 24 ? 0 : flac ? 1 : pcm.bits == 24 ? 2 : 3;
            if (selected != null && (rank > selected.rank
                    || (rank == selected.rank && name.compareTo(selected.track.sourceName) >= 0))) continue;
            MusicLibrary.Track library = entry.getValue();
            MusicLibrary.Track track = new MusicLibrary.Track("diagnostic-zisan-tf", uri,
                    library == null ? name : library.title, library == null ? "" : library.artist,
                    library == null ? "" : library.album, pcm.frames * 1000L / pcm.rate, pcm.rate, pcm.bits,
                    flac ? "audio/flac" : "audio/wav", null, "", 0, 0, false, 0, 0, name);
            selected = new Candidate(track, pcm, rank, library == null ? "SAF" : "library-SAF");
        }
        require(selected != null, "TEST站测评曲没有合规且已授权的真实TF WAV/FLAC");
        return selected;
    }

    private static boolean eligible(Uri uri, String requested) {
        if (!PROVIDER.equals(uri.getAuthority())) return false;
        String id;
        try { id = DocumentsContract.getDocumentId(uri); }
        catch (IllegalArgumentException invalid) { return false; }
        if (!id.startsWith(PREFIX)) return false;
        String relative = id.substring(PREFIX.length());
        String name = relative.substring(relative.lastIndexOf('/') + 1);
        String lower = relative.toLowerCase(Locale.ROOT);
        return (requested.isEmpty() || requested.equals(name))
                && !lower.contains("rlplayer测试音") && !lower.contains("fixture") && !lower.contains("rlplayer-qa")
                && !lower.contains("验收") && !lower.contains("测试素材")
                && (lower.endsWith(".flac") || lower.endsWith(".wav") || lower.endsWith(".wave"));
    }

    private static final class Candidate {
        final MusicLibrary.Track track;
        final LocalAudio.PcmSource source;
        final int rank;
        final String origin;
        Candidate(MusicLibrary.Track track, LocalAudio.PcmSource source, int rank, String origin) {
            this.track = track; this.source = source; this.rank = rank; this.origin = origin;
        }
    }

    private static void deliver(Instrumentation test, String line) {
        Bundle progress = new Bundle();
        progress.putString("stream", "\n" + line + "\n");
        test.sendStatus(0, progress);
    }

    private static void require(boolean condition, String why) {
        if (!condition) throw new AssertionError(why);
    }
}
