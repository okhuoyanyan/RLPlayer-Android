package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.TrafficStats;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class RemoteLinkedPlaybackChecks {
    static String run(Instrumentation test, Bundle args) throws Exception {
        stage(test, "ARGS");
        String title = args.getString("remote_link_fixture", ""), mode = args.getString("remote_link_mode", "probe");
        String requestedId = args.getString("remote_link_track_id", ""), sourceName = args.getString("remote_link_source_name", "");
        String expectedAddress = RemoteModeTransport.address(args.getString("remote_link_origin", ""));
        String expectedDigest = args.getString("remote_link_source_sha256", "").toLowerCase(Locale.ROOT);
        boolean prepared = mode.equals("phone-muted-prepared"), automatic = mode.equals("phone-muted-auto");
        boolean cloud = prepared || automatic || mode.equals("phone-muted-cloud"), phone = cloud || mode.equals("phone");
        boolean cacheFlow = prepared || automatic;
        long prepareTimeout = cacheFlow ? Long.parseLong(args.getString("remote_link_prepare_timeout_ms", "120000")) : 35000;
        require(prepareTimeout >= 30_000 && prepareTimeout <= 600_000, "缓存准备等待须为 30 到 600 秒");
        boolean decode = mode.equals("decode"), byId = decode && RemoteLibraryAudio.validTrackId(requestedId)
                && NetworkMusicSource.validName(sourceName);
        require((byId || !title.isEmpty()) && (phone || mode.equals("probe") || decode),
                "需要指定唯一曲名或曲目 ID、电脑地址和验收模式");
        require(!mode.equals("phone") || expectedDigest.matches("[0-9a-f]{64}"), "实机播放需提供静音夹具的 SHA256");
        Context context = test.getTargetContext();
        var prefs = context.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        String originalMode = prefs.getString("mode", null), originalLocal = prefs.getString("local_mode", null);
        MainActivity activity = phone ? launchActivity(test, context) : null;
        RemoteModeController controller = activity != null ? field(activity, "remoteController", RemoteModeController.class)
                : new RemoteModeController(context);
        PlaybackService service = null;
        PlaybackTestIsolation isolation = null;
        PlaybackService.State preserved = null;
        try {
            if (activity != null) {
                stage(test, "BIND_PHONE");
                await(() -> activity.outputService() != null, 8000, "本机播放服务未连接");
                service = activity.outputService();
                checkPhoneIdle(test, service);
            }
            stage(test, "RECONNECT");
            CompletableFuture<RemoteModeController.Snapshot> paired = new CompletableFuture<>();
            onMain(() -> {
                controller.setForeground(false);
                controller.reconnect((state, error) -> {
                    if (state == null) paired.completeExceptionally(new AssertionError(error));
                    else paired.complete(state);
                });
            });
            RemoteModeController.Snapshot connection = paired.get(20, TimeUnit.SECONDS);
            require(connection.online && expectedAddress.equals(connection.endpoint.address), "已配对电脑地址或当前端口不符");

            JSONObject item = null;
            if (byId) {
                item = new JSONObject().put("id", requestedId).put("sourceName", sourceName).put("libraryAudio", true);
            } else {
                stage(test, "CATALOG");
                JSONObject listing = request(controller, "/library?limit=20&q=" + RemoteModeTransport.encode(title));
                JSONArray items = listing.getJSONArray("items");
                for (int i = 0; i < items.length(); i++) {
                    JSONObject candidate = items.getJSONObject(i);
                    if (!title.equals(candidate.optString("title"))
                            || !requestedId.isEmpty() && !requestedId.equals(candidate.optString("id"))) continue;
                    require(item == null, "测试曲名重复");
                    item = candidate;
                }
                require(item != null && !listing.optBoolean("hasMore"), "曲库中找不到指定的唯一测试曲");
            }
            String id = item.getString("id");
            String png = "";
            if (!"0".equals(args.getString("remote_link_cover", decode || cloud ? "0" : "1"))) {
                stage(test, "ANDROID_DECODE_COVER");
                CompletableFuture<Bitmap> artwork = new CompletableFuture<>();
                onMain(() -> controller.cover(id, (bitmap, error) -> {
                    if (bitmap == null) artwork.completeExceptionally(new AssertionError(error));
                    else artwork.complete(bitmap);
                }));
                Bitmap image = artwork.get(24, TimeUnit.SECONDS);
                File file = File.createTempFile("remote-link-", ".png", context.getCacheDir());
                try (var output = new FileOutputStream(file)) {
                    require(image.compress(Bitmap.CompressFormat.PNG, 100, output), "无法写出 Android 解码后的 PNG");
                } finally { image.recycle(); }
                png = " cover=" + file.getName() + " coverSha256=" + digest(file);
            }
            if (mode.equals("probe") && expectedDigest.isEmpty()) return "REMOTE_LINK_RECONNECT_COVER_PASS" + png;
            require(RemoteLibraryAudio.offered(connection.endpoint, item), "电脑未提供这首曲目的手机播放入口");
            MusicLibrary.Track track = RemoteLibraryAudio.track(context, connection.endpoint, item);
            if (decode) {
                stage(test, "OFFLINE_DECODE");
                long offset = Long.parseLong(args.getString("remote_link_offset_ms", "1000"));
                require(offset >= 0, "取样起点不能小于零");
                return RemoteLibraryDecodeChecks.run(context, track, offset) + png;
            }
            String sourceSha = "";
            long bytes = 0;
            if (cloud) {
                require("cloud".equals(item.optString("libraryAudioSource")), "静音实测必须点选电脑标记的真实云端音源");
                require(!cacheFlow || connection.endpoint.libraryAudioPrepare, "此电脑未开放曲库音源缓存任务");
                require(mutedSpeaker(context), "仅允许媒体音量归零的手机内置共享扬声器");
            } else {
                stage(test, "VERIFY_SOURCE_BYTES");
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (var source = context.getContentResolver().openInputStream(track.uri)) {
                    require(source != null, "Android 音源未打开");
                    byte[] block = new byte[65536];
                    for (int count; (count = source.read(block)) != -1;) {
                        bytes += count;
                        require(bytes <= 64L * 1024 * 1024, "只允许有限长度的静音测试夹具");
                        digest.update(block, 0, count);
                    }
                }
                sourceSha = hex(digest.digest());
                require(expectedDigest.equals(sourceSha) && bytes > 0, "网络音源字节与已核对的静音夹具不符");
                if (mode.equals("probe")) return "REMOTE_LINK_SOURCE_PASS source=" + track.sourceName + " bytes=" + bytes + png;
                require(track.durationMs >= 10000, "需要至少十秒的静音夹具，以确保未走到后续曲目");
            }

            JSONObject before = status(request(controller, "/status"));
            require(!before.optBoolean("playing") && !before.optBoolean("paused"), "电脑上已有播放任务");
            preserved = checkPhoneIdle(test, service);
            if (preserved.paused) {
                MusicLibrary.PlaybackCheckpoint saved = MusicLibrary.get(context).restoration();
                require(saved != null && saved.selected >= 0 && saved.selected < saved.tracks.size() && preserved.track != null
                        && preserved.track.id.equals(saved.tracks.get(saved.selected).id) && preserved.positionMs == saved.position,
                        "恢复的暂停位置与持久化快照不一致，保留用户队列");
            }
            PlaybackTestIsolation diagnostic = new PlaybackTestIsolation(context);
            PlaybackService guarded = service;
            onMain(() -> {
                PlaybackService.State current = guarded.state();
                require(!current.playing && !current.preparing, "手机开始新的播放任务，保留用户队列");
                guarded.beginDiagnosticQueue();
                guarded.setRepeat(PlaybackService.REPEAT_OFF);
            });
            isolation = diagnostic;
            RemotePlaybackViews views = field(activity, "remoteViews", RemotePlaybackViews.class);
            var search = RemotePlaybackViews.class.getDeclaredMethod("openLibrarySearch", String.class);
            search.setAccessible(true);
            stage(test, "OPEN_TRACK_MENU");
            onMain(() -> {
                activity.acceptRemoteMode();
                try { search.invoke(views, title); }
                catch (ReflectiveOperationException problem) { throw new AssertionError(problem); }
            });
            String menu = UiStrings.f("%1$s · 更多操作", title);
            ExperienceUiChecks.selectSheetOption(test, menu);
            PlaybackService player = service;
            Handler main = new Handler(Looper.getMainLooper());
            Runnable emergencyStop = player::stop;
            long started = SystemClock.elapsedRealtime(), firstFrames = 0, advancedFrames = 0;
            long firstAt = 0, firstRx = -1, initialRx = receivedBytes();
            long observedAudioMs = 0;
            PlaybackService.State output = null;
            var cacheSeen = new java.util.concurrent.atomic.AtomicBoolean();
            String[] watchdogReason = {""};
            Runnable watch = new Runnable() {
                private long openedAt;

                @Override public void run() {
                    PlaybackService.State state = player.state();
                    long now = SystemClock.elapsedRealtime();
                    if (state.presentedFrames > 0 && openedAt == 0) openedAt = now;
                    if (!mutedSpeaker(context) || state.presentedFrames > 0
                            && (state.processingFacts.usbExclusive || state.processingFacts.androidRouteType != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
                        watchdogReason[0] = "媒体静音或内置扬声器输出条件改变";
                    else if (openedAt == 0 && now - started >= prepareTimeout) watchdogReason[0] = "云端准备超过本次等待上限";
                    else if (openedAt > 0 && now - openedAt >= 6500) watchdogReason[0] = "到达测试停止时间";
                    if (watchdogReason[0].isEmpty()) main.postDelayed(this, 40);
                    else player.stop();
                }
            };
            try {
                if (cloud) main.post(watch); else main.postDelayed(emergencyStop, 7000);
                stage(test, prepared ? "PHONE_MUTED_PREPARE_CACHE" : automatic ? "PHONE_MUTED_DEFAULT_AUTO"
                        : cloud ? "PHONE_MUTED_CLOUD_PLAY" : "PHONE_PLAY");
                ExperienceUiChecks.selectSheetOption(test, prepared ? UiStrings.t("缓存后在手机播放") : UiStrings.t("在手机播放"));
                long nextProgress = started + 5000;
                while (SystemClock.elapsedRealtime() - started < (cloud ? prepareTimeout + 6500 : 6500)) {
                    if (cacheFlow && !cacheSeen.get()) {
                        onMain(() -> cacheSeen.set(views.preparingPhoneSource()));
                        if (cacheSeen.get()) stage(test, "CACHE_PANEL_OPEN elapsedMs=" + (SystemClock.elapsedRealtime() - started));
                    }
                    PlaybackService.State playing = StudioListenChecks.read(test, service);
                    if (playing.track != null && track.id.equals(playing.track.id) && !playing.error.isEmpty())
                        throw new AssertionError(playing.error);
                    if (playing.track != null && track.id.equals(playing.track.id) && playing.playing) {
                        long presented = playing.presentedFrames;
                        if (firstFrames == 0 && presented > 0) {
                            firstFrames = presented;
                            firstAt = SystemClock.elapsedRealtime();
                            firstRx = transferred(initialRx);
                            stage(test, "FIRST_AUDIO frames=" + firstFrames + " receivedByAppBytes=" + firstRx
                                    + " prepareMs=" + (firstAt - started));
                        } else if (firstFrames > 0 && presented > firstFrames + 500) {
                            long audioMs = SystemClock.elapsedRealtime() - firstAt;
                            int rate = playing.processingFacts.audioTrackRate;
                            if (!cloud || audioMs >= 2100 && rate > 0
                                    && presented - firstFrames >= audioMs * rate * 8 / 10_000) {
                                observedAudioMs = audioMs;
                                advancedFrames = presented;
                                output = playing;
                                break;
                            }
                        }
                    }
                    if (cacheFlow && firstAt == 0 && SystemClock.elapsedRealtime() >= nextProgress) {
                        stage(test, "WAITING_FOR_CACHE elapsedMs=" + (SystemClock.elapsedRealtime() - started));
                        nextProgress += 5000;
                    }
                    if (cloud && !watchdogReason[0].isEmpty()) throw new AssertionError(watchdogReason[0]);
                    if (cloud && firstAt > 0 && SystemClock.elapsedRealtime() - firstAt >= 6200) break;
                    SystemClock.sleep(50);
                }
            } finally {
                main.removeCallbacks(watch);
                if (cacheFlow) onMain(views::closePhoneSourcePreparation);
                onMain(emergencyStop);
                main.removeCallbacks(emergencyStop);
            }
            long elapsed = SystemClock.elapsedRealtime() - started;
            long observedAt = SystemClock.elapsedRealtime() - firstAt;
            require(output != null && advancedFrames > firstFrames && firstFrames > 0
                            && (cloud ? observedAt < 7000 : elapsed < 8000),
                    "手机未在限定时间内启动并持续输出真实音频帧");
            long received = transferred(initialRx);
            if (cloud) {
                require(mutedSpeaker(context) && watchdogReason[0].isEmpty()
                        && !output.processingFacts.usbExclusive
                        && output.processingFacts.androidRouteType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                        "未保持手机内置扬声器和真实共享 PCM 路径");
                if (AudioMetadata.dsdName(track.sourceName, track.mimeType)) {
                    require(output.processingFacts.streamingDsd && output.buffering == false,
                            "远程 DSD 必须在有界环形缓存中直接解出 PCM");
                    require(firstRx >= 0 && firstRx < 12L * 1024 * 1024 && received < 32L * 1024 * 1024,
                            "云端 DSD 首帧或观察段的实际接收字节超出有限预读");
                }
            }
            if (automatic) require(cacheSeen.get() == "1".equals(args.getString("remote_link_expect_auto_cache", "1")),
                    "默认点播的自动缓存分支与本次判据不一致");
            JSONObject after = readPcStatus(context, connection.endpoint);
            require(!after.optBoolean("playing") && !after.optBoolean("paused")
                    && before.optString("id").equals(after.optString("id")), "手机播放误启动或切换了电脑输出");
            return (prepared ? "REMOTE_LINK_PHONE_MUTED_PREPARED_PASS" : automatic ? "REMOTE_LINK_PHONE_MUTED_AUTO_PASS"
                    : cloud ? "REMOTE_LINK_PHONE_MUTED_CLOUD_PASS" : "REMOTE_LINK_PHONE_PASS") + " source=" + track.sourceName
                    + " sourceSha256=" + sourceSha + " bytes=" + bytes
                    + " presentedFrames=" + firstFrames + "->" + advancedFrames + " elapsedMs=" + elapsed
                    + " observedMs=" + observedAudioMs + " stoppedAfterFirstMs=" + observedAt
                    + " firstReceivedByAppBytes=" + firstRx + " receivedByAppBytes=" + received
                    + " ringUnderruns=" + output.processingFacts.monitorUnderruns
                    + " audioTrackUnderruns=" + (output.sharedOutputClock == null ? -1 : output.sharedOutputClock.underruns)
                    + " positionMs=" + output.positionMs + " cachePanel=" + cacheSeen.get()
                    + " ringFrames=" + output.processingFacts.bufferCapacityFrames + " cacheBytes=" + output.monitorCacheBytes
                    + " audioTrackRate=" + output.processingFacts.audioTrackRate + " sourceFormat=" + output.processingFacts.sourceFormat
                    + " output=" + output.outputDevice + png;
        } finally {
            if (activity == null) onMain(controller::close);
            else {
                try {
                    if (isolation != null) {
                        isolation.restoreBeforeUnbind(test, service);
                        PlaybackService.State restored = StudioListenChecks.read(test, service);
                        stage(test, "RESTORE_PHONE " + stateSummary(restored));
                        if (preserved != null && preserved.paused) {
                            require(restored.paused && restored.track != null && restored.track.id.equals(preserved.track.id)
                                    && restored.positionMs == preserved.positionMs, "未完整恢复用户此前的暂停位置");
                        }
                    }
                } finally {
                    onMain(activity::finish);
                    var restore = prefs.edit();
                    if (originalMode == null) restore.remove("mode"); else restore.putString("mode", originalMode);
                    if (originalLocal == null) restore.remove("local_mode"); else restore.putString("local_mode", originalLocal);
                    restore.commit();
                    if (isolation != null) isolation.saveAndVerify();
                }
            }
        }
    }

    private static boolean mutedSpeaker(Context context) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio == null || audio.getStreamVolume(AudioManager.STREAM_MUSIC) != 0 || android.os.Build.VERSION.SDK_INT < 33)
            return false;
        var devices = audio.getAudioDevicesForAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
        return devices.size() == 1 && devices.get(0).getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
    }

    private static long receivedBytes() { return TrafficStats.getUidRxBytes(android.os.Process.myUid()); }

    private static long transferred(long baseline) {
        long now = receivedBytes();
        return baseline < 0 || now < baseline ? -1 : now - baseline;
    }

    private static PlaybackService.State checkPhoneIdle(Instrumentation test, PlaybackService service) throws Exception {
        var snapshot = new java.util.concurrent.atomic.AtomicReference<PlaybackService.State>();
        var hasPreparedAudio = new java.util.concurrent.atomic.AtomicBoolean();
        var restoredPause = PlaybackService.class.getDeclaredField("restoredPause");
        var pcm = PlaybackService.class.getDeclaredField("pcm");
        var platform = PlaybackService.class.getDeclaredField("system");
        for (Field member : new Field[]{restoredPause, pcm, platform}) member.setAccessible(true);
        onMain(() -> {
            PlaybackService.State current = service.state();
            snapshot.set(current);
            try {
                hasPreparedAudio.set(pcm.get(service) != null || platform.get(service) != null
                        || current.paused && !restoredPause.getBoolean(service));
            } catch (IllegalAccessException inaccessible) { throw new AssertionError(inaccessible); }
        });
        PlaybackService.State current = snapshot.get();
        stage(test, "PHONE_IDLE " + stateSummary(current) + " preparedAudio=" + hasPreparedAudio.get());
        require(!current.playing && !current.preparing && !hasPreparedAudio.get(), "用户手机已有播放任务或仍持有音轨");
        return current;
    }

    private static String stateSummary(PlaybackService.State value) {
        return "playing=" + value.playing + " preparing=" + value.preparing + " paused=" + value.paused
                + " positionMs=" + value.positionMs + " presentedFrames=" + value.presentedFrames;
    }

    private static MainActivity launchActivity(Instrumentation test, Context context) throws Exception {
        stage(test, "LAUNCH_PHONE");
        var monitor = test.addMonitor(MainActivity.class.getName(), null, false);
        String command = "am start -f 0x18000000 -n " + context.getPackageName() + "/" + MainActivity.class.getName();
        try (var output = test.getUiAutomation().executeShellCommand(command)) {
            var activity = test.waitForMonitorWithTimeout(monitor, 8000);
            if (activity instanceof MainActivity player) return player;
            throw new AssertionError("八秒内未启动 RLPlayer，确认手机已解锁并保留前台");
        }
    }

    private static void onMain(Runnable action) throws Exception {
        var task = new FutureTask<Void>(action, null);
        Handler main = new Handler(Looper.getMainLooper());
        main.post(task);
        try { task.get(6000, TimeUnit.MILLISECONDS); }
        finally { if (!task.isDone()) { main.removeCallbacks(task); task.cancel(false); } }
    }

    private static void stage(Instrumentation test, String progress) {
        Bundle marker = new Bundle();
        marker.putString("stream", "\nREMOTE_LINK_STAGE " + progress + "\n");
        test.sendStatus(0, marker);
    }

    private static JSONObject status(JSONObject response) {
        JSONObject nested = response.optJSONObject("status");
        return nested == null ? response : nested;
    }

    private static JSONObject readPcStatus(Context context, RemoteModeController.Endpoint endpoint) throws Exception {
        JSONObject saved = new RemoteModeCredentials(context).findComputer(endpoint.computerId);
        var route = RemoteModeDiscovery.localNetwork(context, endpoint.address);
        RemoteModeApproval.verify(route, endpoint, saved);
        return status(RemoteModeTransport.json(route, endpoint.address, "GET", "/status", saved.getString("token"), null));
    }

    private static JSONObject request(RemoteModeController controller, String path) throws Exception {
        var reply = new CompletableFuture<JSONObject>();
        onMain(() -> controller.request("GET", path, null, (value, error) -> {
            if (value == null) reply.completeExceptionally(new AssertionError(error));
            else reply.complete(value);
        }));
        return reply.get(12, TimeUnit.SECONDS);
    }

    private static String digest(File file) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(file.toPath())));
    }

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder();
        for (byte b : bytes) value.append(String.format(Locale.ROOT, "%02x", b & 255));
        return value.toString();
    }

    private static <T> T field(MainActivity activity, String name, Class<T> type) throws Exception {
        Field field = MainActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(activity));
    }

    private static void await(BooleanSupplier condition, long duration, String error) {
        long deadline = SystemClock.elapsedRealtime() + duration;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(40);
        require(condition.getAsBoolean(), error);
    }

    private static void require(boolean valid, String detail) { if (!valid) throw new AssertionError(detail); }
}
