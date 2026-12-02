package org.rlplayer.android;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class SignalChainChecks {
    private SignalChainChecks() {}

    static String run(Instrumentation test, Bundle options) throws Exception {
        verifyTones(test.getTargetContext());
        if ("1".equals(options.getString("signal_chain_tones"))) return "SIGNAL_CHAIN_TONES_PASS palette, network claims and pause";
        Context context = test.getTargetContext();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        File source = File.createTempFile("signal-chain-audition-", ".wav", context.getCacheDir());
        File artwork = new File(context.getCacheDir(), source.getName() + ".jpg");
        boolean tf = "1".equals(options.getString("signal_chain_tf"));
        AtomicReference<PlaybackService> connected = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        ServiceConnection binding = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                connected.set(((PlaybackService.LocalBinder) binder).service()); ready.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { connected.set(null); }
        };
        MainActivity opened = null;
        int original = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        boolean bound = false, diagnostic = false;
        try {
            fixture(source);
            MusicLibrary.Track first = tf ? authorizedTrack(context, artwork) : track(source, "信号链 DSD64 验证曲");
            MusicLibrary.Track second = track(source, "信号链 PCM 下一曲");
            require(context.bindService(PlaybackService.intent(context), binding, Context.BIND_AUTO_CREATE), "真实播放服务绑定");
            bound = true;
            require(ready.await(8, TimeUnit.SECONDS), "服务连接");
            PlaybackService player = connected.get();
            isolation.begin(test, player);
            diagnostic = true;
            test.runOnMainSync(() -> {
                player.setQueue(java.util.Collections.emptyList(), 0, "", 1, new JSONObject());
                player.setShuffle(false);
                player.setRepeat(PlaybackService.REPEAT_OFF);
                player.enqueue(first); player.enqueue(second);
            });
            opened = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity activity = opened;
            original = activity.getRequestedOrientation();
            orient(test, activity, true);
            await(() -> query(test, () -> activity.playback() != null), "Activity 连接");
            click(test, activity.getWindow().getDecorView(), "展开正在播放");
            click(test, activity.getWindow().getDecorView(), "信号链");
            Dialog dialog = dialog(activity);
            require(dialog != null && dialog.isShowing(), "真实可关闭信号链");
            View decor = dialog.getWindow().getDecorView();
            TextView banner = decor.findViewWithTag("signal-chain-banner");
            TextView path = decor.findViewWithTag("signal-chain-banner-detail");
            ScrollView scroll = decor.findViewWithTag("signal-chain-scroll");
            require(banner != null && path != null && scroll != null, "固定标题和滚动体");
            require((dialog.getWindow().getAttributes().gravity & Gravity.VERTICAL_GRAVITY_MASK)
                    == Gravity.CENTER_VERTICAL, "横屏居中卡片");
            require(query(test, () -> banner.getText().toString().contains("等待")), "停播显示等待");
            require(query(test, () -> SignalChainData.from(player.state()).entries.get("result").tone == SignalChainTone.UNKNOWN),
                    "等待播放时无法核验逐位");

            JSONObject mode = new JSONObject().put("dsdMultiple", 64);
            test.runOnMainSync(() -> player.playQueueItem(0, "", 1, mode));
            await(() -> query(test, () -> {
                PlaybackService.State state = player.state();
                int rate = first.sampleRate * 64;
                return state.targetRate == rate && state.presentedFrames > 0 && state.processingFacts.engineVerified
                        && (!tf || (!state.processingFacts.stages.isEmpty() && Double.isFinite(state.processingFacts.peakGainDb)))
                        && text(decor, "dsd").contains(MainActivity.dsdRate(rate)) && text(decor, "android").contains("AudioTrack 已接收");
            }), "信号链跟随真实 DSD64、AudioTrack PCM");
            require(query(test, () -> text(decor, "route").contains("硬件锁率")), "硬件锁率独立说明");
            require(query(test, () -> {
                SignalChainData data = SignalChainData.from(player.state());
                TextView result = decor.findViewWithTag("signal-node-label-result");
                return data.entries.get("result").tone == SignalChainTone.NO
                        && data.entries.get("source").tone == SignalChainTone.YES
                        && data.entries.get("decode").tone == SignalChainTone.YES
                        && data.entries.get("dsd").tone == SignalChainTone.NO
                        && result != null && result.getText().toString().equals(UiStrings.t("非逐位输出"))
                        && result.getCurrentTextColor() == SignalChainTone.NO.textColor(activity.signalPalette().lightTheme)
                        && (player.state().processingFacts.gpuDispatchBlocks > 0
                        || data.entries.values().stream().noneMatch(entry -> entry.gpu));
            }), "共享输出的 DSD 转 PCM 显示改变样本，未派发的 GPU 不着色");
            AtomicReference<Integer> offset = new AtomicReference<>(0);
            test.runOnMainSync(() -> {
                scroll.scrollTo(0, 105);
                offset.set(scroll.getScrollY());
                player.playPause();
            });
            require(offset.get() > 0, "横屏真实可滚动");
            await(() -> query(test, () -> banner.getText().toString().contains("已暂停")), "暂停实时横幅");
            require(query(test, () -> {
                String chain = path.getText().toString();
                return chain.contains(MainActivity.rate(first.sampleRate) + " PCM → DSD64")
                        && chain.contains(MainActivity.rate(player.state().monitorRate) + " PCM → Android");
            }), "横幅含源、实际 DSD 调制与 Android PCM 路径");
            require(query(test, () -> scroll.getScrollY() > 0 && dialog.isShowing()), "暂停保留滚动及窗口");
            test.runOnMainSync(() -> scroll.scrollTo(0, 0));
            boolean capture = options != null && "1".equals(options.getString("signal_chain_capture"));
            if (capture && tf) {
                test.runOnMainSync(player::playPause);
                awaitLiveRoute(test, player, first, decor, banner);
            }
            String landscape = capture ? capture(test, activity, dialog, true) : "";

            orient(test, activity, false);
            await(() -> query(test, () -> (dialog.getWindow().getAttributes().gravity & Gravity.VERTICAL_GRAVITY_MASK)
                    == Gravity.BOTTOM), "竖屏底部圆角卡");
            if (capture && tf) awaitLiveRoute(test, player, first, decor, banner);
            String portrait = capture ? capture(test, activity, dialog, false) : "";
            test.runOnMainSync(() -> player.playQueueItem(1, "", 1, new JSONObject()));
            await(() -> query(test, () -> text(decor, "source").contains(second.title)
                    && decor.findViewWithTag("signal-node-dsd").getVisibility() == View.GONE
                    && SignalChainData.from(player.state()).entries.get("result").tone == SignalChainTone.UNKNOWN),
                    "同一窗口换曲并切回 PCM，系统接收不能核验硬件逐位");
            require(dialog.isShowing() && decor.findViewWithTag("signal-chain-scroll") == scroll, "live 更新保留滚动组件");
            click(test, decor, "关闭信号链");
            require(!dialog.isShowing(), "关闭按钮可用");
            return "SIGNAL_CHAIN_PASS waiting, DSD64 and AudioTrack evidence, pause retaining scroll, same-window PCM switch, sheet/card and close"
                    + (tf ? "\nSIGNAL_CHAIN_TF_SOURCE=" + first.title : "")
                    + (capture ? "\nSIGNAL_CHAIN_LANDSCAPE=" + landscape + "\nSIGNAL_CHAIN_PORTRAIT=" + portrait : "");
        } finally {
            try {
                if (diagnostic && connected.get() != null) isolation.restoreBeforeUnbind(test, connected.get());
            } finally {
                try {
                    if (bound) context.unbindService(binding);
                    if (opened != null) {
                        MainActivity activity = opened;
                        int rotation = original;
                        test.runOnMainSync(() -> { activity.setRequestedOrientation(rotation); activity.finish(); });
                    }
                    test.waitForIdleSync();
                    if (diagnostic) isolation.saveAndVerify();
                } finally {
                    Files.deleteIfExists(source.toPath());
                    Files.deleteIfExists(artwork.toPath());
                }
            }
        }
    }

    private static void verifyTones(Context context) {
        require(SignalChainTone.NORMAL.color(false) == 0xff78849a && SignalChainTone.NORMAL.color(true) == 0xff5f6f86
                && SignalChainTone.NORMAL.color(false) != SignalChainTone.UNKNOWN.color(false)
                && SignalChainTone.YES.color(true) == 0xff059669,
                "桌面普通环节用中性灰，区分待核验结果，浅色直通绿");
        require(SignalChainTone.GPU.color(false) == 0xfffbbf24 && SignalChainTone.NO.color(false) == 0xffef4444
                && SignalChainTone.YES.color(false) == 0xff34d399 && SignalChainTone.DIRECT.color(false) == 0xffa78bfa
                && SignalChainTone.LOSSY.color(false) == 0xff38bdf8 && SignalChainTone.UNKNOWN.color(false) == 0xff94a3b8,
                "桌面结果颜色与 GPU 标签互不覆盖");
        for (boolean light : new boolean[]{false, true}) {
            int background = new PlayerUi(context, false, light).panel;
            for (SignalChainTone tone : SignalChainTone.values()) {
                float ink = android.graphics.Color.luminance(tone.textColor(light));
                float paper = android.graphics.Color.luminance(background);
                require((Math.max(ink, paper) + .05f) / (Math.min(ink, paper) + .05f) >= 4.5f,
                        "信号链文字至少保持 4.5∶1 对比度 " + tone);
            }
        }
        MobileRtaNet.State unchangedWire = new MobileRtaNet.State(MobileRtaNet.Phase.PAUSED, 100, 100, 200, 0,
                null, 16, 0, null, true, "", 44100, 16, 2, 0, 44100, 16, 0);
        SignalChainData unknown = SignalChainData.phoneCast(null, unchangedWire, "PCM", "RLNet");
        require(unknown.banner.equals(UiStrings.t("已暂停")) && unknown.entries.get("result").tone == SignalChainTone.UNKNOWN,
                "网络已播和同采样率不能证明接收端逐位，暂停仍可辨认");
        MobileRtaNet.State convertedWire = new MobileRtaNet.State(MobileRtaNet.Phase.STREAMING, 100, 100, 200, 0,
                null, 24, 0, null, true, "", 176400, 24, 2, 0, 44100, 16, 0);
        require(SignalChainData.phoneCast(null, convertedWire, "PCM", "RLNet").entries.get("result").tone == SignalChainTone.NO,
                "网络投放用实际线上采样率证明手机已转换");
        require(SignalChainData.upnp(null, "UPnP · PCM").entries.get("result").tone == SignalChainTone.UNKNOWN,
                "UPnP 声明格式不能证明接收端逐位");
        SignalChainTone flac = SignalChainData.sourceTone("audio/flac", "RLPlayer", true);
        SignalChainTone mp3 = SignalChainData.sourceTone("audio/mpeg", "Android MediaPlayer", false);
        SignalChainTone unknownMp4 = SignalChainData.sourceTone("audio/mp4", "Android MediaPlayer", true);
        SignalChainTone knownAac = SignalChainData.sourceTone("audio/mp4", "c2.android.aac.decoder", true);
        SignalChainTone knownOpus = SignalChainData.sourceTone("audio/ogg", "c2.android.opus.decoder", true);
        require(flac == SignalChainTone.YES && SignalChainData.decodeTone(flac, true, false) == SignalChainTone.YES
                && SignalChainData.sourceTone("audio/flac", "", false) == SignalChainTone.NORMAL,
                "只有实证 FLAC 源与未改样本解码显示绿");
        require(mp3 == SignalChainTone.LOSSY && SignalChainData.decodeTone(mp3, true, false) == SignalChainTone.LOSSY
                && SignalChainData.verifiedOutputTone(mp3) == SignalChainTone.LOSSY
                && SignalChainData.decodeTone(mp3, false, false) == SignalChainTone.NORMAL,
                "MP3 源和实际解码显示有损，链路确证逐位时有损来源仍有专属色");
        require(unknownMp4 == SignalChainTone.NORMAL
                && SignalChainData.sourceTone("audio/ogg", "", true) == SignalChainTone.NORMAL
                && knownAac == SignalChainTone.LOSSY && knownOpus == SignalChainTone.LOSSY,
                "M4A 和 OGG 容器只在实测解码器识别 AAC 或 Opus 时显示有损");
        require(SignalChainData.processingTone(true, false, true) == SignalChainTone.YES
                && SignalChainData.processingTone(true, true, true) == SignalChainTone.NO
                && SignalChainData.processingTone(false, true, true) == SignalChainTone.NORMAL
                && SignalChainData.decodeTone(flac, true, true) == SignalChainTone.NO,
                "实测绕过绿色，证实样本改变红色，未报告保持中性");
    }

    private static void awaitLiveRoute(Instrumentation test, PlaybackService player, MusicLibrary.Track track,
                                       View decor, TextView banner) {
        AtomicReference<PlaybackService.State> initial = new AtomicReference<>();
        test.runOnMainSync(() -> initial.set(player.state()));
        long positionMs = initial.get().positionMs;
        await(() -> query(test, () -> {
            PlaybackService.State state = player.state();
            return state.track != null && state.track.id.equals(track.id) && state.playing && !state.buffering
                    && state.presentedFrames > 0 && state.positionMs > positionMs
                    && !state.outputDevice.isEmpty() && text(decor, "route").contains(state.outputDevice)
                    && banner.getText().toString().contains("正在播放");
        }), "同一首 TF 曲目真实播放推进且 Android 已报告输出设备");
    }

    private static String text(View decor, String id) {
        TextView label = decor.findViewWithTag("signal-node-value-" + id);
        return label == null ? "" : label.getText().toString();
    }

    static Dialog dialog(MainActivity activity) throws Exception {
        Field field = MainActivity.class.getDeclaredField("signalCard"); field.setAccessible(true);
        Field window = SignalChainCard.class.getDeclaredField("dialog"); window.setAccessible(true);
        return (Dialog) window.get(field.get(activity));
    }

    static void orient(Instrumentation test, MainActivity activity, boolean wide) {
        test.runOnMainSync(() -> activity.setRequestedOrientation(wide
                ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT));
        int expected = wide ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
        await(() -> activity.getResources().getConfiguration().orientation == expected, "旋转到" + (wide ? "横屏" : "竖屏"));
        test.waitForIdleSync();
    }

    static String capture(Instrumentation test, MainActivity activity, Dialog dialog, boolean wide) throws Exception {
        try { test.getUiAutomation().waitForIdle(300, 3000); } catch (java.util.concurrent.TimeoutException ignored) {}
        SystemClock.sleep(450);
        View card = dialog.findViewById(android.R.id.content);
        int consecutive = 0;
        Integer previous = null;
        for (int i = 0; i < 35; i++) {
            AtomicReference<Rect> bounds = new AtomicReference<>();
            test.runOnMainSync(() -> {
                Rect rect = new Rect();
                if (card != null && card.hasWindowFocus() && card.getGlobalVisibleRect(rect)) {
                    int[] xy = new int[2]; card.getLocationOnScreen(xy);
                    bounds.set(new Rect(xy[0], xy[1], xy[0] + card.getWidth(), xy[1] + card.getHeight()));
                }
            });
            Bitmap image = test.getUiAutomation().takeScreenshot();
            try {
                Rect rect = bounds.get();
                boolean valid = image != null && rect != null && (image.getWidth() > image.getHeight()) == wide
                        && rect.left >= 0 && rect.right <= image.getWidth() && rect.top >= 0 && rect.bottom <= image.getHeight();
                if (valid) {
                    int color = image.getPixel(rect.left + 14, rect.top + 16);
                    int fingerprint = java.util.Objects.hash(rect, image.getWidth(), image.getHeight(), color);
                    consecutive = previous != null && previous == fingerprint ? consecutive + 1 : 1;
                    previous = fingerprint;
                    if (consecutive >= 3) {
                        File file = File.createTempFile(wide ? "signal-chain-landscape-" : "signal-chain-portrait-", ".png", activity.getCacheDir());
                        boolean saved = false;
                        try (FileOutputStream out = new FileOutputStream(file)) {
                            saved = image.compress(Bitmap.CompressFormat.PNG, 100, out);
                            require(saved, "真实屏幕截图编码");
                            return file.getAbsolutePath();
                        } finally { if (!saved) file.delete(); }
                    }
                } else { consecutive = 0; previous = null; }
            } finally { if (image != null) image.recycle(); }
            SystemClock.sleep(190);
        }
        throw new AssertionError("未能等到稳定的真实信号链合成帧");
    }

    private static void click(Instrumentation test, View root, String description) {
        test.runOnMainSync(() -> {
            View found = action(root, description);
            require(found != null && found.performClick(), "点击 " + description);
        });
        test.waitForIdleSync();
    }

    private static View action(View view, String description) {
        if (view.isClickable() && description.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = action(group.getChildAt(i), description);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean query(Instrumentation test, BooleanSupplier supplier) {
        AtomicReference<Boolean> value = new AtomicReference<>(false);
        test.runOnMainSync(() -> value.set(supplier.getAsBoolean()));
        return value.get();
    }

    private static void await(BooleanSupplier condition, String step) {
        long deadline = SystemClock.elapsedRealtime() + 24000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(45);
        require(condition.getAsBoolean(), step);
    }

    private static MusicLibrary.Track track(File file, String title) {
        return new MusicLibrary.Track("chain-" + UUID.randomUUID(), Uri.fromFile(file), title, "Instrumentation",
                "Signal chain", 8000, 44100, 16, "audio/wav", null);
    }

    private static MusicLibrary.Track authorizedTrack(Context context, File artwork) {
        LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
        MusicLibrary.Track selected = null;
        int highest = -1;
        java.util.List<MusicLibrary.Track> library = MusicLibrary.get(context).tracks();
        for (Uri uri : TfReadChecks.authorizedWaves(context)) {
            String file = TfReadChecks.documentName(uri);
            MusicLibrary.Track match = null;
            for (MusicLibrary.Track track : library) {
                if (DocumentsContract.isDocumentUri(context, track.uri) && uri.getAuthority().equals(track.uri.getAuthority())
                        && DocumentsContract.getDocumentId(uri).equals(DocumentsContract.getDocumentId(track.uri))) {
                    match = track;
                    break;
                }
            }
            String names = (file + " " + (match == null ? "" : match.title)).toLowerCase(Locale.ROOT);
            int priority = names.contains("kanon") && (names.contains("d-dur") || names.contains("d dur")) ? 3
                    : names.contains("vltava") || names.contains("伏尔塔瓦") ? 2 : match != null ? 1 : 0;
            if (priority <= highest) continue;
            LocalAudio.PcmSource format = audio.sourcePcm(uri);
            if (format == null || format.channels != 2 || (format.rate != 44100 && format.rate != 48000)
                    || format.frames < format.rate * 12L) continue;
            if (match != null && match.sampleRate == format.rate) selected = match;
            else {
                AudioMetadata metadata = AudioMetadata.read(context, uri, file, "audio/wav", artwork);
                selected = new MusicLibrary.Track("chain-tf-" + UUID.randomUUID(), uri, metadata.title, metadata.artist,
                        metadata.album, 1000L * format.frames / format.rate, format.rate, format.bits,
                        "audio/wav", metadata.artwork.isEmpty() ? null : Uri.fromFile(artwork));
            }
            highest = priority;
        }
        require(selected != null, "已授权 TF 音乐目录没有适合 DSD64 截图的 WAV");
        return selected;
    }

    private static void fixture(File file) throws Exception {
        int frames = 44100 * 8, bytes = frames * 4;
        ByteBuffer data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(44100).putInt(44100 * 4)
                .putShort((short) 4).putShort((short) 16).putInt(0x61746164).putInt(bytes);
        for (int i = 0; i < frames; i++) {
            short sample = (short) Math.round(40 * Math.sin(i * 2 * Math.PI * 330 / 44100));
            data.putShort(sample).putShort(sample);
        }
        Files.write(file.toPath(), data.array());
    }

    private static void require(boolean fact, String detail) { if (!fact) throw new AssertionError(detail); }
}
