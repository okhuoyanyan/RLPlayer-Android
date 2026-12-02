package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class NetworkDirectoryChecks {
    static String run(Instrumentation test, Bundle arguments) throws Exception {
        Context context = test.getTargetContext();
        String protocol = arguments.getString("network_folder_ui");
        String endpoint = required(arguments, "network_folder_endpoint");
        String folder = required(arguments, "network_folder_child");
        String file = required(arguments, "network_folder_file");
        String flac = arguments.getString("network_folder_flac", "");
        String lyric = required(arguments, "network_folder_lyric");
        String domain = arguments.getString("network_folder_domain", "");
        String user = arguments.getString("network_folder_user", "");
        String password = arguments.getString("network_folder_password", "");
        require(NetworkMusicSource.SMB.equals(protocol) || NetworkMusicSource.WEBDAV.equals(protocol), "协议应为 SMB 或 WebDAV");
        require(ListeningMode.current(context) != ListeningMode.REMOTE, "从本机聆听模式运行");
        Set<String> originalSources = new HashSet<>();
        for (NetworkMusicSource.Saved source : NetworkMusicSource.list(context)) originalSources.add(source.id());
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        MusicLibrary library = MusicLibrary.get(context);
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        PlaybackService player = null;
        boolean isolated = false;
        try {
            await(() -> activity.outputService() != null && !library.scanState().running, "等待本机播放服务和原扫描");
            player = activity.outputService();
            PlaybackService active = player;
            isolation.begin(test, player);
            isolated = true;
            StudioListenChecks.press(test, activity, UiStrings.t("设置"));
            select(test, UiStrings.t("管理本机音乐库"));
            select(test, UiStrings.t("添加网络目录"));
            select(test, protocol);
            RemoteModeUiChecks.field(test, UiStrings.t("服务器地址"), endpoint);
            if (!domain.isEmpty()) RemoteModeUiChecks.field(test, UiStrings.t("域（可选）"), domain);
            if (!user.isEmpty()) RemoteModeUiChecks.field(test, UiStrings.t("用户名（可留空）"), user);
            if (!password.isEmpty()) RemoteModeUiChecks.field(test, UiStrings.t("密码"), password);
            select(test, UiStrings.t("连接"));
            selectDirectory(test, folder, "连接后浏览子目录", password);
            selectDirectory(test, UiStrings.t("选择此文件夹"), "子目录读取完成后保存", password);
            await(() -> !library.scanState().running && target(library, context, file) != null, "普通界面导入网络曲目");
            MusicLibrary.Track track = target(library, context, file);
            String id = NetworkMusicSource.location(track.uri).id();
            require(!originalSources.contains(id), "只允许在隔离的网络测试目录运行");
            NetworkMusicSource.Saved selected = NetworkMusicSource.read(context, id);
            require(selected.path().size() == 1 && selected.path().get(0).equals(folder), "实际保存了子目录而非父目录");
            require(track.durationMs > 2500 && track.sampleRate > 0, "网络音频已读取真实 WAV 元数据");
            Bitmap cover = track.artwork == null ? null : CoverBitmap.read(context.getContentResolver(), track.artwork, 32);
            require(cover != null, "同目录封面已存入正常曲库");
            cover.recycle();
            MetadataProvider.Hit sidecar = MetadataLocalLyrics.readSidecar(context, track);
            require(sidecar != null && LocalLyrics.parse(sidecar.text).timed && sidecar.text.contains(lyric),
                    "真实网络 LRC 同目录匹配、读取和解析");
            require(track.uri.getUserInfo() == null && !track.uri.toString().contains(endpoint), "曲库 URI 只含本机标识");
            String stored = context.getSharedPreferences("network-music-directories", Context.MODE_PRIVATE).getString(id, "");
            require(!stored.isEmpty() && !stored.contains(endpoint)
                            && (password.length() < 8 || !stored.contains(password)),
                    "持久化记录采用 Android Keystore 加密");
            try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(track.uri, "r");
                 ParcelFileDescriptor.AutoCloseInputStream raw = new ParcelFileDescriptor.AutoCloseInputStream(
                         ParcelFileDescriptor.dup(fd.getFileDescriptor()))) {
                ByteBuffer verify = ByteBuffer.allocate(4);
                require(raw.getChannel().read(verify, 0) == 4 && new String(verify.array(), StandardCharsets.US_ASCII).equals("RIFF"),
                        "实际网络文件 WAV 头");
                verify.clear();
                require(raw.getChannel().read(verify, raw.getChannel().size() - 8) == 4, "网络文件支持随机读取尾部");
            }
            test.runOnMainSync(() -> activity.play(java.util.Collections.singletonList(track), 0));
            await(() -> playerPosition(test, active, track.id, 180), "实际播放网络 WAV");
            test.runOnMainSync(() -> active.seekTo(1800));
            await(() -> playerPosition(test, active, track.id, 1840), "网络播放可定位并继续");
            if (!flac.isEmpty()) {
                MusicLibrary.Track lossless = target(library, context, flac);
                require(lossless != null && id.equals(NetworkMusicSource.location(lossless.uri).id())
                                && "audio/flac".equals(lossless.mimeType) && lossless.durationMs >= 3000,
                        "同一目录中的真实 FLAC 已入库且读取元数据");
                test.runOnMainSync(() -> activity.play(java.util.Collections.singletonList(lossless), 0));
                await(() -> playerPosition(test, active, lossless.id, 180), "实际播放网络 FLAC");
                test.runOnMainSync(() -> active.seekTo(1800));
                await(() -> playerPosition(test, active, lossless.id, 1840), "网络 FLAC 可定位并继续");
            }
            test.runOnMainSync(() -> active.setQueue(java.util.Collections.emptyList(), 0, "", 1, new org.json.JSONObject()));
            if (!user.isEmpty() && !password.isEmpty() && "1".equals(arguments.getString("network_folder_auth_retry"))) {
                NetworkMusicSource.Saved source = NetworkMusicSource.read(context, id);
                NetworkMusicSource.Connection wrong = NetworkMusicSource.connection(protocol, endpoint, domain, user, password + "-invalid");
                NetworkMusicSource.remember(context, wrong, source.path());
                library.scanNetworkDirectory(id);
                await(() -> !library.scanState().running, "失败扫描结束");
                require(library.scanState().imported == 0 && target(library, context, file) != null
                                && (flac.isEmpty() || target(library, context, flac) != null),
                        "认证失败时保留之前的曲目关联");
                NetworkMusicSource.remember(context, source.connection(), source.path());
            }
            test.runOnMainSync(() -> activity.navigate(MainActivity.LIBRARY));
            StudioListenChecks.press(test, activity, UiStrings.t("设置"));
            select(test, UiStrings.t("管理本机音乐库"));
            select(test, UiStrings.t("已添加的网络目录"));
            selectDirectory(test, folder, "从已保存列表打开目标目录", password);
            select(test, UiStrings.t("移除此网络目录"));
            select(test, UiStrings.t("确认"));
            await(() -> target(library, context, file) == null && !NetworkMusicSource.exists(context, id), "移除本机索引和凭据");
            return "NETWORK_DIRECTORY_PASS " + protocol + " UI add/browse, existing library, actual WAV seek, artwork, LRC, encrypted credentials and removal"
                    + (flac.isEmpty() ? "" : ", actual FLAC playback and seek");
        } finally {
            try {
                if (isolated && player != null) isolation.restoreBeforeUnbind(test, player);
                for (NetworkMusicSource.Saved source : NetworkMusicSource.list(context)) {
                    if (originalSources.contains(source.id())) continue;
                    AtomicReference<Boolean> removed = new AtomicReference<>();
                    library.removeNetworkDirectory(source.id(), removed::set);
                    await(() -> Boolean.TRUE.equals(removed.get()), "清理本次隔离网络目录");
                }
            } finally {
                test.runOnMainSync(activity::finish);
                test.waitForIdleSync();
                if (isolated) isolation.saveAndVerify();
            }
        }
    }

    private static MusicLibrary.Track target(MusicLibrary library, Context context, String sourceName) {
        List<MusicLibrary.Track> tracks = library.tracks();
        for (MusicLibrary.Track track : tracks) {
            if (NetworkMusicSource.owns(context, track.uri) && track.sourceName.equals(sourceName)) return track;
        }
        return null;
    }

    private static boolean playerPosition(Instrumentation test, PlaybackService player, String id, long minimum) {
        AtomicReference<Boolean> playing = new AtomicReference<>();
        test.runOnMainSync(() -> {
            PlaybackService.State state = player.state();
            playing.set(state.playing && state.positionMs >= minimum && state.track != null && state.track.id.equals(id));
        });
        return Boolean.TRUE.equals(playing.get());
    }

    private static void select(Instrumentation test, String label) throws Exception {
        ExperienceUiChecks.selectSheetOption(test, label);
    }

    private static void selectDirectory(Instrumentation test, String label, String step, String password) throws Exception {
        try {
            select(test, label);
        } catch (AssertionError unavailable) {
            Set<String> visible = new LinkedHashSet<>();
            visibleText(test.getUiAutomation().getRootInActiveWindow(), visible, password);
            throw new AssertionError(step + " · 未找到「" + label + "」 · 当前页面 " + visible);
        }
    }

    private static void visibleText(AccessibilityNodeInfo node, Set<String> visible, String password) {
        if (node == null || visible.size() >= 24) return;
        if (node.isVisibleToUser() && !node.isEditable() && !node.isPassword()) {
            CharSequence text = node.getText() == null ? node.getContentDescription() : node.getText();
            if (text != null && text.length() > 0) {
                String safe = password.isEmpty() ? text.toString() : text.toString().replace(password, "<REDACTED>");
                visible.add(safe.length() > 120 ? safe.substring(0, 120) : safe);
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) visibleText(node.getChild(i), visible, password);
    }

    private static String required(Bundle arguments, String key) {
        String value = arguments.getString(key, "");
        require(!value.isEmpty(), "缺少验收参数 " + key);
        return value;
    }

    private static void await(BooleanSupplier condition, String detail) {
        long until = SystemClock.elapsedRealtime() + 35_000;
        while (SystemClock.elapsedRealtime() < until) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(100);
        }
        throw new AssertionError(detail);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
