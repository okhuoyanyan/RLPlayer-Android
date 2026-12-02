package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;

final class StudioModeChecks {
    private StudioModeChecks() {}

    static String remodulateHighPcm(Instrumentation driver) throws Exception {
        Context app = driver.getTargetContext();
        LocalAudio audio = new LocalAudio(app.getContentResolver(), app.getCacheDir());
        StringBuilder evidence = new StringBuilder("DSD_HIGH_PCM_PASS");
        for (int rate : new int[]{96000, 192000, 352800, 384000}) {
            int frames = rate / 10, bytes = frames * 6;
            java.nio.ByteBuffer wav = java.nio.ByteBuffer.allocate(44 + bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            wav.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157)
                    .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2)
                    .putInt(rate).putInt(rate * 6).putShort((short) 6).putShort((short) 24)
                    .putInt(0x61746164).putInt(bytes);
            for (int frame = 0; frame < frames; frame++) {
                for (int frequency : new int[]{317, 431}) {
                    int value = (int) Math.round(80000 * Math.sin(2 * Math.PI * frequency * frame / rate));
                    wav.put((byte) value).put((byte) (value >> 8)).put((byte) (value >> 16));
                }
            }
            for (String type : new String[]{"wav", "flac"}) {
                File source = File.createTempFile("studio-dsd-high-pcm-", "." + type, app.getCacheDir());
                LocalAudio.Rendered rendered = null;
                try {
                    if ("flac".equals(type)) {
                        try (java.io.InputStream fixture = driver.getContext().getAssets().open("studio-dsd-" + rate + ".flac")) {
                            java.nio.file.Files.copy(fixture, source.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        }
                    } else java.nio.file.Files.write(source.toPath(), wav.array());
                    rendered = audio.renderDsd(android.net.Uri.fromFile(source), 64, new JSONObject());
                    LocalAudio.DsdSource header = audio.sourceDsd(android.net.Uri.fromFile(rendered.wav));
                    int base = LocalAudio.dsdFamilyRate(rate);
                    require(header != null && header.level == 64 && header.dsdRate == base * 64 && header.channels == 2
                            && header.frames == rendered.facts.getLong("outputFrames") && header.frames >= base * 64L / 10
                            && rendered.facts.getInt("originalPcmRate") == rate && rendered.facts.getInt("inputRate") == base,
                            "24-bit " + type + " " + rate + " must produce actual same-family stereo DSD: " + rendered.facts);
                    evidence.append("\ninput=").append(type).append(" inputRate=").append(rate).append(" dsdRate=").append(header.dsdRate)
                            .append(" frames=").append(header.frames).append(" bytes=").append(rendered.wav.length());
                } finally {
                    if (rendered != null) java.nio.file.Files.deleteIfExists(rendered.wav.toPath());
                    java.nio.file.Files.deleteIfExists(source.toPath());
                }
            }
        }
        evidence.append("\n").append(verifyDsdDownmix(app, audio, 6, 0x3f));
        evidence.append("\n").append(verifyDsdDownmix(app, audio, 8, 0x63f));
        return evidence.toString();
    }

    private static String verifyDsdDownmix(Context app, LocalAudio audio, int channels, int layout) throws Exception {
        int rate = 48000, frames = rate / 10, block = channels * 2, size = frames * block;
        java.nio.ByteBuffer wav = java.nio.ByteBuffer.allocate(68 + size).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(60 + size).putInt(0x45564157).putInt(0x20746d66).putInt(40)
                .putShort((short) 0xfffe).putShort((short) channels).putInt(rate).putInt(rate * block)
                .putShort((short) block).putShort((short) 16).putShort((short) 22).putShort((short) 16).putInt(layout)
                .put(new byte[]{1, 0, 0, 0, 0, 0, 16, 0, (byte) 128, 0, 0, (byte) 170, 0, 56, (byte) 155, 113})
                .putInt(0x61746164).putInt(size);
        for (int frame = 0; frame < frames; frame++) {
            for (int channel = 0; channel < channels; channel++)
                wav.putShort((short) (frame == channels ? 32767 : frame == channel ? 16384 : 0));
        }
        File source = File.createTempFile("studio-dsd-layout-", ".wav", app.getCacheDir());
        File mixed = File.createTempFile("studio-dsd-matrix-", ".wav", app.getCacheDir());
        LocalAudio.Rendered rendered = null;
        try {
            java.nio.file.Files.write(source.toPath(), wav.array());
            android.net.Uri uri = android.net.Uri.fromFile(source);
            LocalAudio.PcmSource original = audio.sourcePcm(uri);
            require(original != null && original.channels == channels && original.channelMask == layout, "已读取实际声明的 WAV 布局");
            int read = android.os.ParcelFileDescriptor.MODE_READ_ONLY, write = android.os.ParcelFileDescriptor.MODE_READ_WRITE;
            try (android.os.ParcelFileDescriptor in = android.os.ParcelFileDescriptor.open(source, read);
                 android.os.ParcelFileDescriptor out = android.os.ParcelFileDescriptor.open(mixed, write)) {
                NativeDsp.downmixStereoPcm(in.getFd(), out.getFd(), false);
            }
            double coefficient = Math.sqrt(.5), gain = 1 / (1 + coefficient * (channels == 6 ? 2 : 3));
            try (RandomAccessFile input = new RandomAccessFile(mixed, "r")) {
                PcmTrackOutput.Wave stereo = PcmTrackOutput.Wave.readInput(input);
                require(stereo.channels == 2 && stereo.frames == frames, "矩阵不改变声道外的 PCM 时间范围");
                input.seek(stereo.offset);
                for (int channel = 0; channel <= channels; channel++) {
                    for (int side = 0; side < 2; side++) {
                        double expected = channel == channels ? 32767.0 / 32768 : channel == side ? .5 * gain
                                : channel == 2 || channel >= 4 && (channel & 1) == side ? .5 * gain * coefficient : 0;
                        double actual = Integer.reverseBytes(input.readInt()) / 2147483648.0;
                        require(Math.abs(actual - expected) < 0.000000002,
                                "独立声道脉冲、LFE 和满幅防削顶 channel=" + channel + " side=" + side + " actual=" + actual);
                    }
                }
            }
            try (android.os.ParcelFileDescriptor in = android.os.ParcelFileDescriptor.open(source, read);
                 android.os.ParcelFileDescriptor out = android.os.ParcelFileDescriptor.open(mixed, write)) {
                JSONObject slice = new JSONObject(NativeDsp.renderDsdCuePcm(in.getFd(), out.getFd(),
                        1, channels, rate, false, ignored -> {}));
                require(slice.getLong("outputFrames") == channels - 1, "多声道 CUE 精确截取");
            }
            try (RandomAccessFile input = new RandomAccessFile(mixed, "r")) {
                PcmTrackOutput.Wave slice = PcmTrackOutput.Wave.readInput(input);
                input.seek(slice.offset);
                require(slice.frames == channels - 1 && input.readInt() == 0
                        && Math.abs(Integer.reverseBytes(input.readInt()) / 2147483648.0 - .5 * gain) < 0.000000002,
                        "多声道 CUE 剪掉左声道首个脉冲，从右声道脉冲起始");
            }
            rendered = audio.renderDsd(uri, 64, new JSONObject());
            LocalAudio.DsdSource header = audio.sourceDsd(android.net.Uri.fromFile(rendered.wav));
            require(header != null && header.channels == 2 && header.dsdRate == 3072000
                    && rendered.facts.getInt("originalPcmChannels") == channels, "已知布局实际产生双声道 DSF " + rendered.facts);
            return "layout=" + channels + "->2 channels, independentPulses=true fullScaleHeadroom=true cueBoundary=true dsdRate=" + header.dsdRate
                    + " frames=" + header.frames + " bytes=" + rendered.wav.length();
        } finally {
            if (rendered != null) java.nio.file.Files.deleteIfExists(rendered.wav.toPath());
            java.nio.file.Files.deleteIfExists(source.toPath());
            java.nio.file.Files.deleteIfExists(mixed.toPath());
        }
    }

    static String remodulateHigher(Instrumentation driver) throws Exception {
        Context app = driver.getTargetContext();
        File source = File.createTempFile("studio-dsd-family-", ".wav", app.getCacheDir());
        LocalAudio.Rendered dsd128 = null, dsd256 = null;
        try {
            int base = 44100, frames = base / 10;
            java.nio.ByteBuffer wav = java.nio.ByteBuffer.allocate(44 + frames * 2)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            wav.putInt(0x46464952).putInt(36 + frames * 2).putInt(0x45564157)
                    .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1)
                    .putInt(base).putInt(base * 2).putShort((short) 2).putShort((short) 16)
                    .putInt(0x61746164).putInt(frames * 2);
            for (int frame = 0; frame < frames; frame++)
                wav.putShort((short) Math.round(1100 * Math.sin(2 * Math.PI * 317 * frame / base)));
            java.nio.file.Files.write(source.toPath(), wav.array());
            LocalAudio audio = new LocalAudio(app.getContentResolver(), app.getCacheDir());
            dsd128 = audio.renderDsd(android.net.Uri.fromFile(source), 128, new JSONObject());
            LocalAudio.DsdSource first = audio.sourceDsd(android.net.Uri.fromFile(dsd128.wav));
            require(first != null && first.level == 128 && first.frames >= frames * 128L
                            && first.frames == dsd128.facts.getLong("outputFrames"),
                    "DSD128 文件头与调制器帧数一致（离线滤波保留尾部） "
                            + "header=" + (first == null ? "unreadable" : first.dsdRate + "/" + first.frames)
                            + " bytes=" + dsd128.wav.length() + " native=" + dsd128.facts);
            require(LocalAudio.higherDsdLevel(first.level, 64) == 256
                    && LocalAudio.higherDsdLevel(1024, 1024) == 0, "目标必须真正高于输入");
            dsd256 = audio.renderDsd(android.net.Uri.fromFile(dsd128.wav), 256, new JSONObject());
            LocalAudio.DsdSource result = audio.sourceDsd(android.net.Uri.fromFile(dsd256.wav));
            require(result != null && result.level == 256 && result.dsdRate == base * 256
                    && result.channels == 1 && result.frames >= first.frames * 2
                    && result.frames == dsd256.facts.getLong("outputFrames")
                    && dsd256.facts.getInt("sourceDsdLevel") == 128 && dsd256.facts.getInt("decodedPcmRate") == base,
                    "真实 DSD128 → 44.1 kHz → DSD256 产物与实际文件头一致 "
                            + "header=" + (result == null ? "unreadable" : result.dsdRate + "/" + result.frames)
                            + " bytes=" + dsd256.wav.length() + " native=" + dsd256.facts);
            return "STUDIO_DSD_HIGHER_PASS inputLevel=128 intermediateRate=" + base
                    + " outputLevel=256 dsdRate=" + result.dsdRate + " frames=" + result.frames
                    + " bytes=" + dsd256.wav.length();
        } finally {
            if (dsd256 != null) java.nio.file.Files.deleteIfExists(dsd256.wav.toPath());
            if (dsd128 != null) java.nio.file.Files.deleteIfExists(dsd128.wav.toPath());
            java.nio.file.Files.deleteIfExists(source.toPath());
        }
    }

    static String run(Instrumentation driver, boolean capture) throws Exception {
        Context target = driver.getTargetContext();
        String name = "studio-modes-" + java.util.UUID.randomUUID();
        java.util.Set<String> fixtureNames = new java.util.HashSet<>();
        FixtureContext context = new FixtureContext(target, name, fixtureNames);
        java.util.concurrent.FutureTask<String> fixture = new java.util.concurrent.FutureTask<>(
                () -> exercise(driver, context, capture));
        try {
            driver.runOnMainSync(fixture);
            try {
                return fixture.get();
            } catch (java.util.concurrent.ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof Exception exception) throw exception;
                if (cause instanceof Error error) throw error;
                throw failure;
            }
        } finally {
            for (String preferences : fixtureNames) target.deleteSharedPreferences(preferences);
            UiStrings.synchronize(target);
        }
    }

    private static String exercise(Instrumentation driver, FixtureContext context, boolean capture) throws Exception {
        SharedPreferences settings = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        String legacy = new JSONObject().put("multiplier", 8).put("preset", "poly-sinc-short-2s")
                .put("effects", new JSONObject().put("volumeDb", -4.5).put("validBits", 24)
                        .put("sdmPreset", "poly-sinc-short-2s").put("eqPreampDb", -2)).toString();
        require(settings.edit().putInt("bank", 0).putString("studio_0", legacy).commit(), "隔离 A 组夹具");
        ListeningMode.BIT_PERFECT.save(context);
        Intent intent = new Intent(context, MainActivity.class);
        ActivityInfo info = context.getPackageManager().getActivityInfo(intent.getComponent(), 0);
        MainActivity activity = (MainActivity) driver.newActivity(MainActivity.class, context, new android.os.Binder(),
                (android.app.Application) driver.getTargetContext().getApplicationContext(), intent, info,
                "RLPlayer", null, null, null);
        activity.setTheme(info.getThemeResource());
        StudioScreen studio = new StudioScreen(activity);
        try {
            set(activity, "preferences", settings);
            set(activity, "studio", studio);
            set(activity, "ui", new PlayerUi(activity, true, false));
            java.lang.reflect.Constructor<org.rlplayer.android.cast.CastSession> cast =
                    org.rlplayer.android.cast.CastSession.class.getDeclaredConstructor(Context.class);
            cast.setAccessible(true);
            set(activity, "casting", cast.newInstance(context));
            require(activity.studioSettings(0).multiplier == 8, "旧格式 PCM 倍率可读");
            StudioBank before = StudioBank.load(settings, 0);
            for (ListeningMode preset : new ListeningMode[]{ListeningMode.BIT_PERFECT, ListeningMode.WARM,
                    ListeningMode.BALANCED, ListeningMode.SHARP}) {
                preset.save(context);
                StudioBank previousSound = activity.listeningSettings();
                verifyInactive(layout(activity, studio, false), preset);
                activity.selectStudioMode(before.withDsd(true, 512));
                activity.setDsfMode(true);
                activity.setDsfMultiple(512);
                activity.applyStudio();
                activity.playStudio();
                verifyInactive(layout(activity, studio, true), preset);
                require(ListeningMode.current(context) == preset && before.sameSettings(StudioBank.load(settings, 0))
                                && previousSound.sameSettings(activity.listeningSettings()),
                        "非音乐台时，进入、重画及绕过界面的调用均保留预设声音与参数组");
            }
            verifyNowActions(activity);

            ListeningMode.CUSTOM.save(context);
            View root = layout(activity, studio, false);
            clickMode(root, "原音直通");
            root = layout(activity, studio, false);
            verifyDirect(root);
            clickMode(root, "PCM 升频");
            root = layout(activity, studio, false);
            verifySelected(root, "PCM 升频");
            require(clickable(root, "选择升频倍率") && clickable(root, "选择滤波预设"), "PCM 提供倍率和滤波入口");
            clickMode(root, "DSD 升频");
            root = layout(activity, studio, false);
            verifySelected(root, "DSD 升频");
            require(clickable(root, "选择升频倍率"), "DSD 提供倍率入口");
            activity.setDsfMultiple(512);
            root = layout(activity, studio, false);
            require(find(root, "DSD512") != null && find(root, "输出设备") == null, "显示 DSD512，无重复设备行");
            String portrait = capture ? capture(root, context, "portrait") : "";
            root = layout(activity, studio, true);
            verifySelected(root, "DSD 升频");
            String landscape = capture ? capture(root, context, "landscape") : "";

            StudioBank saved = StudioBank.load(settings, 0);
            require(saved.dsdMode && saved.dsdMultiple == 512 && saved.multiplier == 8
                    && saved.preset.equals("poly-sinc-short-2s"), "DSD 切换保留 PCM 参数");
            JSONObject dsd = saved.playbackEffects(), pcm = saved.withDsd(false, 512).playbackEffects();
            require(dsd.optInt("dsdMultiple") == 512 && dsd.optDouble("volumeDb") == -4.5
                    && dsd.optDouble("eqPreampDb") == -2 && dsd.optString("sdmPreset").equals("poly-sinc-short-2s")
                    && !dsd.has("validBits") && !pcm.has("dsdMultiple") && pcm.optInt("validBits") == 24,
                    "DSD 与 PCM 保留各自适用的处理参数");
            clickMode(root, "PCM 升频");
            root = layout(activity, studio, true);
            verifySelected(root, "PCM 升频");
            StudioBank restored = StudioBank.load(settings, 0);
            require(!restored.dsdMode && restored.multiplier == 8 && restored.dsdMultiple == 512,
                    "回到 PCM 保留两种独立倍率");
            clickMode(root, "原音直通");
            root = layout(activity, studio, true);
            verifyDirect(root);
            StudioBank direct = StudioBank.load(settings, 0);
            require(direct.bypass && direct.multiplier == 1 && !direct.hasEffects()
                    && "bit_perfect".equals(direct.playbackEffects().optString("playbackMode")), "隔离参数确实走原音设置");
            clickMode(root, "PCM 升频");
            require(restored.sameSettings(StudioBank.load(settings, 0)), "从原音切回已保存的 PCM 参数");
            return "STUDIO_MODES_PASS isolated preferences, preset gate, direct/PCM/DSD, local and remote toolbar geometry"
                    + (capture ? "\nSTUDIO_FIXTURE_CAPTURE_LANDSCAPE=" + landscape + "\nSTUDIO_FIXTURE_CAPTURE_PORTRAIT=" + portrait : "");
        } finally {
            set(activity, "closed", true);
            studio.close();
            for (String name : new String[]{"images", "worker", "analysis"})
                ((java.util.concurrent.ExecutorService) field(name).get(activity)).shutdownNow();
        }
    }

    private static void verifyInactive(View root, ListeningMode mode) {
        require(find(root, UiStrings.f("当前聆听 · %1$s", mode.label())) != null
                && clickable(root, "选择聆听模式")
                && find(root, "PCM 升频") == null && find(root, "DSD 升频") == null
                && !clickable(root, "选择滤波预设"), "只有显式切换入口，模式和滤波控制不可用");
    }

    private static void verifyNowActions(MainActivity activity) {
        for (int widthDp : new int[]{320, 720}) {
            for (String lastLabel : new String[]{"投放", "Configuración de reproducción del ordenador conectado"}) {
                android.widget.LinearLayout stack = activity.ui().stack();
                int[] clicks = {0};
                activity.addNowActions(stack,
                        new MainActivity.NowAction("lyrics", "Lyrics", () -> clicks[0] |= 1),
                        new MainActivity.NowAction("chain", "Signal chain", () -> clicks[0] |= 2),
                        new MainActivity.NowAction("cast", lastLabel, () -> clicks[0] |= 4));
                int width = activity.ui().dp(widthDp);
                stack.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                stack.layout(0, 0, width, stack.getMeasuredHeight());
                ViewGroup row = stack.findViewWithTag("now-actions");
                require(row.getChildCount() == 3 && row.getLeft() == 0 && row.getRight() == width,
                        "三键使用传输控件同一行宽");
                int baseline = -1;
                for (int i = 0; i < 3; i++) {
                    ViewGroup cell = (ViewGroup) row.getChildAt(i);
                    View icon = cell.getChildAt(0);
                    TextView caption = (TextView) cell.getChildAt(1);
                    int center = cell.getWidth() / 2;
                    require(Math.abs(icon.getLeft() + icon.getWidth() / 2 - center) <= 1
                                    && Math.abs(caption.getLeft() + caption.getWidth() / 2 - center) <= 1,
                            "图标与标题组居中，不仅容器等宽");
                    int textBaseline = cell.getTop() + caption.getTop() + caption.getBaseline();
                    require(baseline < 0 || baseline == textBaseline, "普通或长标签的第一行基线对齐");
                    baseline = textBaseline;
                    require(cell.getHeight() >= activity.ui().dp(48) && cell.getHeight() == row.getHeight(),
                            "三个触控目标等高，至少 48dp");
                    require(cell.performClick(), "三键各走自己的动作");
                }
                require(clicks[0] == 7, "三键均绑定实际动作");
            }
        }
    }

    static boolean nowActionsShareTransportAxis(View root) {
        View toolbar = root.findViewWithTag("now-actions");
        View transport = root.findViewWithTag("now-transport");
        if (toolbar == null || transport == null || toolbar.getWidth() == 0 || transport.getWidth() == 0) return false;
        int[] tools = new int[2], controls = new int[2];
        toolbar.getLocationOnScreen(tools);
        transport.getLocationOnScreen(controls);
        return tools[1] > controls[1]
                && Math.abs(2 * tools[0] + toolbar.getWidth() - 2 * controls[0] - transport.getWidth()) <= 2;
    }

    private static View layout(MainActivity activity, StudioScreen studio, boolean wide) throws Exception {
        set(activity, "wide", wide);
        android.widget.LinearLayout root = new android.widget.LinearLayout(activity);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundColor(activity.ui().bg);
        studio.render(root);
        int width = activity.ui().dp(wide ? 800 : 400), height = activity.ui().dp(wide ? 420 : 800);
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
        return root;
    }

    private static String capture(View root, Context context, String orientation) throws IOException {
        Bitmap image = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
        File file = File.createTempFile("studio-dsd-fixture-" + orientation + "-", ".png", context.getCacheDir());
        boolean saved = false;
        try (FileOutputStream bytes = new FileOutputStream(file)) {
            root.draw(new android.graphics.Canvas(image));
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, bytes)) throw new IOException("写入隔离布局截图失败");
            saved = true;
        } finally {
            image.recycle();
            if (!saved) file.delete();
        }
        return file.getAbsolutePath();
    }

    private static void verifyDirect(View root) {
        verifySelected(root, "原音直通");
        View mode = find(root, "原音直通");
        View bankView = find(root, "参数组");
        require(mode != null && bankView != null && topInTree(mode) < topInTree(bankView),
                "三个处理模式位于参数组之前");
        require(find(root, "音源") != null && find(root, "输出设备") == null && find(root, "PCM 滤波") == null
                && !clickable(root, "选择滤波预设") && !clickable(root, "选择升频倍率")
                && find(root, "均衡器") == null && find(root, "高级音频设置") == null,
                "原音显示源规格，隐藏重复设备与不适用的编辑入口");
    }

    private static int topInTree(View view) {
        int top = view.getTop();
        while (view.getParent() instanceof View parent) {
            top += parent.getTop() - parent.getScrollY();
            view = parent;
        }
        return top;
    }

    private static void verifySelected(View root, String expected) {
        for (String label : new String[]{"原音直通", "PCM 升频", "DSD 升频"}) {
            View item = find(root, label);
            require(item != null && item.isSelected() == label.equals(expected), "三态互斥，选中 " + expected);
        }
    }

    private static void clickMode(View root, String label) {
        View mode = find(root, label);
        require(mode != null && mode.isClickable() && mode.performClick(), "真实模式控件可点击 " + label);
    }

    private static boolean clickable(View root, String label) {
        View item = find(root, label);
        return item != null && item.isClickable();
    }

    private static View find(View view, String key) {
        String label = UiStrings.t(key);
        if (label.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())
                || (view instanceof TextView text && label.contentEquals(text.getText()))) return view;
        if (view instanceof ViewGroup children) {
            for (int index = 0; index < children.getChildCount(); index++) {
                View found = find(children.getChildAt(index), key);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static java.lang.reflect.Field field(String name) throws Exception {
        java.lang.reflect.Field field = MainActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void set(MainActivity activity, String name, Object value) throws Exception {
        field(name).set(activity, value);
    }

    private static final class FixtureContext extends android.content.ContextWrapper {
        private final String name;
        private final java.util.Set<String> preferences;

        FixtureContext(Context context, String name, java.util.Set<String> preferences) {
            super(context);
            this.name = name;
            this.preferences = preferences;
        }

        @Override public Context createConfigurationContext(Configuration config) {
            return new FixtureContext(super.createConfigurationContext(config), name, preferences);
        }

        @Override public SharedPreferences getSharedPreferences(String file, int mode) {
            String fixture = name + "-" + file;
            preferences.add(fixture);
            return super.getSharedPreferences(fixture, mode);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
