package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class RealLyricsChecks {
    static String verifyEmptyUi(Instrumentation test, Bundle arguments) throws Exception {
        Context context = test.getTargetContext();
        String storage = "lyrics-real-" + UUID.randomUUID();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<String> response = new AtomicReference<>("missing");
        MetadataProvider fake = new MetadataProvider((url, limit) -> {
            if (url.contains(MetadataQqLyrics.CATALOG_PATH)) return MetadataChecks.emptyQqCatalog();
            if (!url.contains("lrclib.net/api/get")) return null;
            if (!release.await(12, java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException();
            String mode = response.get();
            if (mode.equals("missing")) return null;
            if (mode.equals("error")) throw new java.io.IOException();
            JSONObject exact = new JSONObject().put("trackName", "Lyrics test recording")
                    .put("artistName", "Test Artist").put("albumName", "Test Album")
                    .put("duration", url.contains("duration=123") ? 123 : url.contains("duration=122") ? 122 : url.contains("duration=121") ? 121 : 120);
            if (mode.equals("instrumental")) exact.put("instrumental", true);
            else if (mode.equals("plain")) exact.put("plainLyrics", "First plain line\nSecond plain line");
            else exact.put("syncedLyrics", "[00:01.00]First fixture line\n[00:04.00]Second fixture line");
            return exact.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        });
        MetadataRepository repository = new MetadataRepository(context, fake, storage);
        Field singleton = field(MetadataRepository.class, "instance");
        Object previous = singleton.get(null);
        singleton.set(null, repository);
        MainActivity activity = null;
        try {
            MainActivity opened = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            activity = opened;
            await(() -> onMain(test, opened::hasWindowFocus), 8000, "歌词测试页面未处于前台");
            LyricsScreen screen = (LyricsScreen) field(MainActivity.class, "lyrics").get(opened);
            Field empty = field(LyricsScreen.class, "empty");
            Field rows = field(LyricsScreen.class, "rows");
            String missing = UiStrings.t("未找到与这首曲目匹配的歌词");
            test.runOnMainSync(() -> opened.showLyrics(emptyFixture(context, storage, 0)));
            awaitMessage(test, screen, empty, rows, UiStrings.t("正在读取歌词…"));
            release.countDown();
            awaitMessage(test, screen, empty, rows, missing);
            if ("1".equals(arguments.getString("lyrics_empty_capture")))
                RemoteModeUiChecks.screenshot(test, context, "lyrics-empty-plain");
            require(ExperienceUiChecks.has(test, UiStrings.t("选择歌词")), "无词页仍能打开真实候选入口");
            response.set("timed");
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("歌词选项"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("重试"));
            await(() -> onMain(test, () -> {
                TextView status = get(empty, screen, TextView.class);
                ListView list = get(rows, screen, ListView.class);
                return status.getVisibility() == View.GONE && list.isShown() && list.getCount() == 2;
            }), 8000, "重试取得同步歌词后显示两行并隐藏空状态");
            response.set("instrumental");
            test.runOnMainSync(() -> opened.showLyrics(emptyFixture(context, storage, 1)));
            awaitMessage(test, screen, empty, rows, UiStrings.t("此版本被标记为纯器乐"));
            response.set("error");
            test.runOnMainSync(() -> opened.showLyrics(emptyFixture(context, storage, 2)));
            awaitMessage(test, screen, empty, rows, UiStrings.t("暂时无法读取歌词，请稍后重试。"));
            response.set("plain");
            test.runOnMainSync(() -> opened.showLyrics(emptyFixture(context, storage, 3)));
            await(() -> onMain(test, () -> {
                TextView status = get(empty, screen, TextView.class);
                ListView list = get(rows, screen, ListView.class);
                return status.getVisibility() == View.GONE && list.isShown() && list.getCount() == 2
                        && !list.getAdapter().isEnabled(0);
            }) && ExperienceUiChecks.has(test, UiStrings.t("歌词没有时间标签，无法同步")),
                    8000, "纯文本保留两行并明确不能按时间跳转");
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("收起歌词"));
            verifyRemoteEmptyUi(test, opened);
            return "LYRICS_EMPTY_UI_PASS local loading, no match, instrumental, error, retry with timed rows, plain rows;"
                    + " remote loading, no match, retry with visible plain rows";
        } finally {
            release.countDown();
            if (activity != null) { MainActivity closed = activity; test.runOnMainSync(closed::finish); }
            test.waitForIdleSync();
            singleton.set(null, previous);
            cleanupRepository(context, repository, storage);
        }
    }

    private static void verifyRemoteEmptyUi(Instrumentation test, MainActivity activity) throws Exception {
        String id = "isolated-lyrics-empty";
        var release = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<String> response = new AtomicReference<>("{\"ok\":true}");
        try (var server = new java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
            var replies = new java.util.concurrent.FutureTask<Void>(() -> {
                while (!server.isClosed()) {
                    try (var socket = server.accept()) {
                        socket.setSoTimeout(3000);
                        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),
                                java.nio.charset.StandardCharsets.US_ASCII));
                        String request = reader.readLine();
                        for (String line; (line = reader.readLine()) != null && !line.isEmpty();) { }
                        boolean lyric = request != null && request.startsWith("GET /api/mobile/v1/lyrics?id=" + id + " ");
                        if (lyric && !release.await(12, java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException();
                        byte[] body = (lyric ? response.get() : "{}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        var stream = socket.getOutputStream();
                        stream.write(((lyric ? "HTTP/1.1 200 OK" : "HTTP/1.1 404 Not Found")
                                + "\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: "
                                + body.length + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        stream.write(body);
                    } catch (java.net.SocketException closed) { if (!server.isClosed()) throw closed; }
                }
                return null;
            });
            Thread fixture = new Thread(replies, "lyrics-empty-loopback");
            fixture.start();
            var controller = new RemoteModeController(activity);
            var view = new RemoteLyricsView(activity, controller,
                    new RemoteMediaChoices(activity, controller, (track, cover) -> {}, (parent, track) -> {}),
                    (position, at) -> {}, state -> 0, () -> {});
            try {
                var endpoint = new RemoteModeController.Endpoint("http://127.0.0.1:" + server.getLocalPort(), "Lyrics fixture");
                JSONObject playing = new JSONObject().put("id", id).put("title", "Remote lyrics fixture");
                field(RemoteModeController.class, "state").set(controller,
                        new RemoteModeController.Snapshot(endpoint, playing, new JSONObject(), true, ""));
                field(RemoteModeController.class, "token").set(controller, "fake-fixture-only");
                test.runOnMainSync(() -> view.open(id, "Remote lyrics fixture", false));
                await(() -> ExperienceUiChecks.has(test, UiStrings.t("正在读取电脑歌词…")), 4000, "遥控歌词加载文案");
                release.countDown();
                await(() -> ExperienceUiChecks.has(test, UiStrings.t("电脑没有可用的歌词")), 5000, "遥控缺词文案");
                response.set(new JSONObject().put("ok", true).put("text", "First plain line\nSecond plain line").toString());
                ExperienceUiChecks.selectSheetOption(test, UiStrings.t("歌词选项"));
                ExperienceUiChecks.selectSheetOption(test, UiStrings.t("重试"));
                Field list = field(RemoteLyricsView.class, "list");
                await(() -> onMain(test, () -> {
                    ListView rows = get(list, view, ListView.class);
                    return rows.isShown() && rows.getCount() == 2;
                }) && ExperienceUiChecks.has(test, UiStrings.t("歌词没有时间标签，无法同步")),
                        5000, "遥控纯文本歌词提示与正文同时出现");
            } finally {
                release.countDown();
                test.runOnMainSync(() -> { view.close(); controller.close(); });
                server.close();
                replies.get(4000, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
    }

    private static MusicLibrary.Track emptyFixture(Context context, String storage, int number) {
        return new MusicLibrary.Track(storage + "-" + number,
                android.net.Uri.fromFile(new java.io.File(context.getCacheDir(), storage + "-" + number + ".wav")),
                "Lyrics test recording", "Test Artist", "Test Album",
                120000 + 1000L * number, 44100, 16, "audio/wav", null);
    }

    private static void awaitMessage(Instrumentation test, LyricsScreen screen, Field empty, Field rows, String expected)
            throws Exception {
        await(() -> onMain(test, () -> {
            TextView status = get(empty, screen, TextView.class);
            ListView list = get(rows, screen, ListView.class);
            android.view.ViewGroup reader = (android.view.ViewGroup) status.getParent();
            return status.isShown() && !status.isClickable() && !status.isFocusable()
                    && expected.contentEquals(status.getText()) && list.getVisibility() == View.GONE
                    && reader.getChildCount() == 2;
        }), 8000, "歌词正文区域仅显示状态文字 " + expected);
    }

    static String verifyQqCatalog() throws Exception {
        MetadataProvider.Transport publicTransport = MetadataProvider.publicTransport();
        MetadataProvider.Transport observed = new MetadataProvider.Transport() {
            @Override public byte[] read(String url, int maximum) throws Exception {
                return publicTransport.read(url, maximum);
            }
            @Override public byte[] post(String url, byte[] body, int maximum) throws Exception {
                require(!new String(body, java.nio.charset.StandardCharsets.UTF_8).contains("DoSearchForQQMusicDesktop"),
                        "这项验收需要真实的 QQ 网页公开目录");
                return publicTransport.post(url, body, maximum);
            }
        };
        MetadataQqLyrics qq = new MetadataQqLyrics(observed);
        return "QQ_PUBLIC_CATALOG "
                + catalogSong(qq, "晴天", "周杰伦", "叶惠美", 269000, "0039MnYb0qxYhV") + " | "
                + catalogSong(qq, "十年", "陈奕迅", "黑白灰", 205000, "001OyHbk2MSIi4") + " | "
                + catalogSong(qq, "不由己", "陈彼得/游戏科学/8082Audio", "《黑神话：悟空》游戏音乐精选集",
                        284408, "003EMnVK25cUv8");
    }

    private static String catalogSong(MetadataQqLyrics qq, String title, String artist, String album,
                                      long durationMs, String expectedId) throws Exception {
        MetadataProvider.Hit hit = qq.lyrics(title, artist, album, durationMs);
        require(hit != null && hit.url.endsWith("/" + expectedId), "QQ 公开目录未锁定原始录音 " + title);
        LocalLyrics lyrics = LocalLyrics.parse(hit.text);
        require(lyrics.timed && lyrics.lines.size() > 20, "QQ 缺少足量同步歌词 " + title);
        return title + " " + statistics(lyrics) + " " + hit.url;
    }

    static String run(Instrumentation test, Bundle arguments) throws Exception {
        stage(test, "track");
        Context context = test.getTargetContext();
        require(ListeningMode.current(context) != ListeningMode.REMOTE, "真曲歌词测试请从本机模式开始");
        String title = arguments.getString("lyrics_real_title", "不由己");
        MusicLibrary.Track track = MusicLibrary.get(context).tracks().stream()
                .filter(item -> title.equals(item.title) && (!title.equals("不由己")
                        || item.displayArtist().contains("陈彼得") && Math.abs(item.durationMs - 284408) < 3000))
                .findFirst().orElseThrow(() -> new AssertionError("本机曲库缺少指定的真实歌词验收音源"));
        MetadataProvider provider = new MetadataProvider(MetadataProvider.publicTransport());
        if (arguments.containsKey("lyrics_real_sources")) return sources(test, context, provider, track);
        String storage = "lyrics-real-" + UUID.randomUUID();
        MetadataRepository repo = new MetadataRepository(context, provider, storage);
        Field singleton = field(MetadataRepository.class, "instance");
        Object originalRepository = singleton.get(null);
        singleton.set(null, repo);
        MainActivity activity = null;
        PlaybackService player = null;
        boolean isolated = false;
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        try {
            stage(test, "activity");
            MainActivity opened = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            activity = opened;
            await(() -> StudioListenChecks.activityIsBound(test, opened), 8000, "实际播放服务未连接");
            await(() -> onMain(test, opened::hasWindowFocus), 8000, "真实播放页面未处于前台");
            player = opened.outputService();
            PlaybackService output = player;
            require(!StudioListenChecks.read(test, output).playing, "先暂停原本机播放");
            isolation.begin(test, output);
            isolated = true;
            // The renderer accepts down to -60 dB of volume and 24 dB of headroom.
            JSONObject muted = new JSONObject().put("volumeDb", -60).put("headroomDb", 24);
            stage(test, "start-playback");
            test.runOnMainSync(() -> output.setQueue(Collections.singletonList(track), 0, "", 1, muted));
            awaitPlayback(test, output, track);
            stage(test, "render");
            test.runOnMainSync(() -> opened.navigate(MainActivity.NOW));
            StudioListenChecks.press(test, opened, UiStrings.t("歌词"));
            LyricsScreen screen = (LyricsScreen) field(MainActivity.class, "lyrics").get(opened);
            Field documentField = field(LyricsScreen.class, "document");
            Field sourceField = field(LyricsScreen.class, "source");
            Field activeField = field(LyricsScreen.class, "active");
            Field rowsField = field(LyricsScreen.class, "rows");
            await(() -> {
                LocalLyrics doc = onMain(test, () -> get(documentField, screen, LocalLyrics.class));
                return doc != null && doc.timed && MetadataQqLyrics.SOURCE.equals(onMain(test, () -> get(sourceField, screen, String.class)));
            }, 35000, "真实歌词未显示时轴版 QQ 音乐候选");
            stage(test, "natural");
            LocalLyrics displayed = onMain(test, () -> get(documentField, screen, LocalLyrics.class));
            List<Integer> window = shortWindow(displayed);
            long start = displayed.lines.get(window.get(0)).timeMs;
            test.runOnMainSync(() -> output.seekTo(Math.max(0, start - 150)));
            Set<Integer> seen = new LinkedHashSet<>();
            StringBuilder timing = new StringBuilder();
            await(() -> {
                int index = onMain(test, () -> get(activeField, screen, Integer.class));
                if (!window.contains(index)) return false;
                long position = StudioListenChecks.read(test, output).positionMs;
                if (seen.add(index)) timing.append(index + 1).append('@').append(position).append("ms ");
                return seen.size() == 3;
            }, (int) (displayed.lines.get(window.get(2)).timeMs - start) + 14000, "实际播放读头未自然跨过两条歌词边界");
            stage(test, "pause-seek");
            int initialVisible = onMain(test, () -> get(rowsField, screen, ListView.class).getFirstVisiblePosition());
            int target = Math.max(window.get(2) + 1, displayed.lines.size() - 4);
            long at = displayed.lines.get(target).timeMs + 90;
            test.runOnMainSync(() -> { output.playPause(); output.seekTo(at); });
            await(() -> onMain(test, () -> {
                ListView rows = get(rowsField, screen, ListView.class);
                int from = rows.getFirstVisiblePosition();
                int index = get(activeField, screen, Integer.class);
                View cell = rows.getChildAt(index - from);
                return index == target && from > initialVisible && cell instanceof TextView text
                        && text.getContentDescription() != null;
            }), 12000, "暂停跳转后当前真实歌词行未滚入屏幕");
            await(() -> StudioListenChecks.read(test, output).paused, 5000, "定位后未保持真实暂停");
            if ("1".equals(arguments.getString("lyrics_real_capture")))
                RemoteModeUiChecks.screenshot(test, context, "lyrics-real");
            int finalVisible = onMain(test, () -> get(rowsField, screen, ListView.class).getFirstVisiblePosition());
            if ("1".equals(arguments.getString("lyrics_real_choose"))) {
                stage(test, "choices");
                chooseVersions(test, opened, screen, sourceField);
            }
            return "REAL_LYRICS_PASS natural=" + timing
                    + " paused=" + at + "ms line=" + (target + 1) + " firstVisible=" + initialVisible + "->" + finalVisible;
        } finally {
            try {
                if (isolated && player != null) isolation.restoreBeforeUnbind(test, player);
            } finally {
                if (activity != null) { MainActivity closed = activity; test.runOnMainSync(closed::finish); }
                test.waitForIdleSync();
                singleton.set(null, originalRepository);
                try {
                    cleanupRepository(context, repo, storage);
                } finally {
                    if (isolated) isolation.saveAndVerify();
                }
            }
        }
    }

    static void cleanupRepository(Context context, MetadataRepository repository, String storage) throws Exception {
        require(storage.matches("lyrics-real-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"),
                "cleanup only accepts this test's UUID paths");
        List<java.util.concurrent.ThreadPoolExecutor> workers = new java.util.ArrayList<>();
        for (String name : new String[]{"work", "covers", "coverOptions", "coverEdits", "artists"}) {
            java.util.concurrent.ThreadPoolExecutor worker =
                    (java.util.concurrent.ThreadPoolExecutor) field(MetadataRepository.class, name).get(repository);
            worker.shutdownNow();
            workers.add(worker);
        }
        long deadline = SystemClock.elapsedRealtime() + 10000;
        for (java.util.concurrent.ThreadPoolExecutor worker : workers) {
            require(worker.awaitTermination(Math.max(0, deadline - SystemClock.elapsedRealtime()),
                    java.util.concurrent.TimeUnit.MILLISECONDS), "test metadata worker did not stop before cleanup");
        }
        deleteTestDirectory(context.getCacheDir(), storage);
        deleteTestDirectory(context.getFilesDir(), storage + "-choices");
        deleteTestDirectory(context.getFilesDir(), storage + "-covers");
        for (String name : new String[]{storage, storage + "-choices", storage + "-covers"})
            context.deleteSharedPreferences(name);
    }

    private static void deleteTestDirectory(java.io.File parent, String name) throws java.io.IOException {
        java.nio.file.Path directory = parent.getCanonicalFile().toPath().resolve(name);
        if (!java.nio.file.Files.exists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        java.nio.file.Files.walkFileTree(directory, new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            @Override public java.nio.file.FileVisitResult visitFile(java.nio.file.Path file,
                                                                     java.nio.file.attribute.BasicFileAttributes attributes)
                    throws java.io.IOException {
                java.nio.file.Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override public java.nio.file.FileVisitResult postVisitDirectory(java.nio.file.Path path, java.io.IOException failure)
                    throws java.io.IOException {
                if (failure != null) throw failure;
                java.nio.file.Files.delete(path);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    private static void awaitPlayback(Instrumentation test, PlaybackService output, MusicLibrary.Track track) {
        long deadline = SystemClock.elapsedRealtime() + 22000;
        PlaybackService.State state;
        do {
            state = StudioListenChecks.read(test, output);
            if (state.track != null && track.id.equals(state.track.id) && state.playing && state.positionMs > 0) return;
            if (!state.error.isEmpty()) break;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("真实隔离曲目未开始播放"
                + " track=" + (state.track == null ? "none" : state.track.title)
                + " positionMs=" + state.positionMs + " durationMs=" + state.durationMs
                + " playing=" + state.playing + " preparing=" + state.preparing + " paused=" + state.paused
                + " targetRate=" + state.targetRate + " message=" + state.message + " error=" + state.error);
    }

    private static String sources(Instrumentation test, Context context, MetadataProvider provider,
                                  MusicLibrary.Track track) throws Exception {
        stage(test, "embedded-sidecar-bound");
        MetadataProvider.Hit bound = MetadataLocalLyrics.readBound(context, track);
        MetadataProvider.Hit sidecar = MetadataLocalLyrics.readSidecar(context, track);
        LocalLyrics embedded = LocalLyrics.parse(AudioMetadata.embeddedLyrics(context, track.uri));
        String local = "bound=" + local(bound) + " sidecar=" + local(sidecar)
                + " embedded=" + statistics(embedded);
        long started = SystemClock.elapsedRealtime();
        MetadataProvider.LyricReport reports = provider.lyricCandidates(track.title, track.displayArtist(),
                track.displayAlbum(), track.durationMs, name -> stage(test, "start " + name), partial -> {
                    MetadataProvider.LyricAvailability entry = partial.sources().get(partial.sources().size() - 1);
                    stage(test, "done " + entry.source() + " " + entry.status() + " after "
                            + (SystemClock.elapsedRealtime() - started) + "ms");
                });
        StringBuilder online = new StringBuilder();
        for (MetadataProvider.LyricAvailability entry : reports.sources())
            online.append(entry.source()).append('=').append(entry.status()).append(' ');
        for (MetadataProvider.Hit item : reports.candidates())
            online.append(item.source).append(':').append(statistics(LocalLyrics.parse(item.text))).append(' ');
        return "REAL_LYRICS_SOURCES " + local + " online=" + online;
    }

    private static void stage(Instrumentation test, String name) {
        Bundle status = new Bundle();
        status.putString("stream", "\nREAL_LYRICS_STAGE " + name + "\n");
        test.sendStatus(1, status);
    }

    private static void chooseVersions(Instrumentation test, MainActivity activity, LyricsScreen screen, Field source) throws Exception {
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("选择歌词"));
        await(() -> ExperienceUiChecks.has(test, "LRCLIB"), 30000, "候选页未显示真实纯文本来源");
        ExperienceUiChecks.selectSheetOption(test, "LRCLIB");
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("歌词预览")), 7000, "实际候选预览未打开");
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        require(MetadataQqLyrics.SOURCE.equals(onMain(test, () -> get(source, screen, String.class))), "预览返回误覆盖自动同步来源");
        ExperienceUiChecks.selectSheetOption(test, "LRCLIB");
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("使用这版歌词"));
        await(() -> "LRCLIB".equals(onMain(test, () -> get(source, screen, String.class)))
                && ExperienceUiChecks.has(test, UiStrings.t("歌词没有时间标签，无法同步")), 10000, "手选纯文本后未显示独立无时轴状态");
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("收起歌词"));
        StudioListenChecks.press(test, activity, UiStrings.t("歌词"));
        await(() -> "LRCLIB".equals(onMain(test, () -> get(source, screen, String.class))), 10000, "关闭并重开歌词未保留手选");
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("选择歌词"));
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("自动")), 30000, "候选页自动入口未加载");
        ExperienceUiChecks.selectSheetOption(test, UiStrings.t("自动"));
        await(() -> MetadataQqLyrics.SOURCE.equals(onMain(test, () -> get(source, screen, String.class))),
                10000, "恢复自动后没回到真实有轴源");
    }

    private static String local(MetadataProvider.Hit hit) { return hit == null ? "absent" : statistics(LocalLyrics.parse(hit.text)); }

    private static String statistics(LocalLyrics document) {
        if (!document.hasBody()) return "absent";
        return document.lines.size() + "lines/" + (document.timed ? document.lines.size() : 0) + "timestamps";
    }

    private static List<Integer> shortWindow(LocalLyrics document) {
        for (long earliest : new long[]{40000, 501}) {
            for (int index = 0; index + 2 < document.lines.size(); index++) {
                LocalLyrics.Line first = document.lines.get(index);
                LocalLyrics.Line second = document.lines.get(index + 1);
                LocalLyrics.Line third = document.lines.get(index + 2);
                if (first.timeMs < earliest || second.timeMs <= first.timeMs || third.timeMs <= second.timeMs
                        || third.timeMs - first.timeMs > 18000) continue;
                if (LocalLyrics.isBodyLine(first.text) && LocalLyrics.isBodyLine(second.text)
                        && LocalLyrics.isBodyLine(third.text)) {
                    return java.util.Arrays.asList(index, index + 1, index + 2);
                }
            }
        }
        throw new AssertionError("录音无合适的三个自然衔接歌词行");
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static <T> T get(Field field, Object object, Class<T> type) {
        try { return type.cast(field.get(object)); }
        catch (ReflectiveOperationException inaccessible) { throw new AssertionError(inaccessible); }
    }

    private static <T> T onMain(Instrumentation test, java.util.function.Supplier<T> read) {
        AtomicReference<T> result = new AtomicReference<>();
        test.runOnMainSync(() -> result.set(read.get()));
        return result.get();
    }

    private static void await(BooleanSupplier condition, int timeout, String detail) {
        long end = SystemClock.elapsedRealtime() + timeout;
        do {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(65);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError(detail);
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
