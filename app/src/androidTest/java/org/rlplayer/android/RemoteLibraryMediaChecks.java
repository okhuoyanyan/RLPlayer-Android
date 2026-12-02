package org.rlplayer.android;

import android.app.Instrumentation;
import android.os.Bundle;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;
import java.util.function.BooleanSupplier;

final class RemoteLibraryMediaChecks {
    static String run(Instrumentation test, MainActivity activity, Bundle args, String address,
                      JSONObject credentials, JSONObject playing) throws Exception {
        if ("1".equals(args.getString("remote_media_choices_064")))
            return checkChoices(test, activity, args, playing);
        String lyric = args.getString("remote_ui_lyric", "");
        String artist = args.getString("remote_ui_artist", "");
        require(!lyric.isEmpty() && !artist.isEmpty() && !playing.optString("id").isEmpty(),
                "提供隔离电脑夹具的已知歌词和艺人名");
        boolean capture = "1".equals(args.getString("remote_ui_capture"));
        String original = "歌单验收-" + UUID.randomUUID().toString().substring(0, 8);
        String renamed = original + "-已改名";
        Throwable failure = null;
        try {
            RemoteModeUiChecks.navigate(test, activity, MainActivity.LISTEN);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("我的歌单"))
                    && ExperienceUiChecks.has(test, UiStrings.t("新建电脑歌单")), "遥控首页显示我的歌单和创建入口");
            StudioListenChecks.press(test, activity, UiStrings.t("新建电脑歌单"));
            RemoteModeUiChecks.field(test, UiStrings.t("电脑歌单名称"), original);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("保存电脑歌单"));
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("电脑歌单"))
                    && ExperienceUiChecks.has(test, original), "电脑歌单页未回读新建歌单");
            JSONObject list = request(address, credentials, "GET", "/playlists", null);
            JSONObject created = find(list, original);
            require(created != null && created.optInt("count") == 0, "电脑未实际保存空歌单");
            String id = created.getString("id");
            ExperienceUiChecks.selectSheetOption(test, original);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("重命名"));
            RemoteModeUiChecks.field(test, UiStrings.t("电脑歌单名称"), renamed);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("保存电脑歌单"));
            await(() -> ExperienceUiChecks.has(test, renamed) && ExperienceUiChecks.has(test, UiStrings.t("歌单为空")), "改名后未回到新歌单");
            JSONObject updated = request(address, credentials, "GET", "/playlists", null);
            JSONObject saved = find(updated, renamed);
            require(saved != null && find(updated, original) == null, "电脑歌单改名未持久化");
            try {
                request(address, credentials, "POST", "/playlists", new JSONObject().put("action", "rename")
                        .put("id", id).put("name", original).put("ifRevision", list.getString("revision")));
                throw new AssertionError("电脑接受了旧歌单版本");
            } catch (RemoteModeTransport.Failure expected) {
                require(expected.status == 409, "旧歌单版本未返回409");
            }
            if (capture) RemoteModeUiChecks.screenshot(test, test.getTargetContext(), "media-playlist");
            back(test);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("我的歌单")), "关闭歌单后未回到遥控首页");
            RemoteModeUiChecks.navigate(test, activity, MainActivity.LIBRARY);
            String song = playing.getString("title");
            String trackActions = UiStrings.f("%1$s · 更多操作", song);
            await(() -> ExperienceUiChecks.has(test, trackActions), "电脑曲库未显示曲目操作");
            StudioListenChecks.press(test, activity, trackActions);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("加入电脑歌单"));
            ExperienceUiChecks.selectSheetOption(test, renamed);
            String savedId = saved.getString("id");
            JSONObject trackList = null;
            for (int attempt = 0; attempt < 20; attempt++) {
                trackList = request(address, credentials, "GET", "/playlists?id=" + RemoteModeTransport.encode(savedId), null);
                if (trackList.getJSONArray("tracks").length() == 1) break;
                SystemClock.sleep(150);
            }
            require(trackList != null && trackList.getJSONArray("tracks").length() == 1
                    && playing.getString("id").equals(trackList.getJSONArray("tracks").getJSONObject(0).getString("id")),
                    "所选电脑曲目未实际加入歌单");
            await(() -> ExperienceUiChecks.has(test, trackActions), "加入歌单后未返回电脑曲库");
            request(address, credentials, "POST", "/command", new JSONObject().put("action", "play").put("id", playing.getString("id")));
            SignalChainChecks.orient(test, activity, true);
            StudioListenChecks.press(test, activity, UiStrings.t("展开电脑正在播放"));
            StudioListenChecks.press(test, activity, UiStrings.t("电脑歌词"));
            java.util.concurrent.atomic.AtomicBoolean inline = new java.util.concurrent.atomic.AtomicBoolean();
            await(() -> {
                test.runOnMainSync(() -> {
                    android.view.View root = activity.getWindow().getDecorView();
                    inline.set(activity.showingNowLyrics() && root.findViewWithTag("now-inline-lyrics") != null
                            && root.findViewWithTag("shell-header") == null && root.findViewWithTag("now-transport") == null);
                });
                return inline.get();
            }, "电脑正在播放页原位歌词替换运输控制");
            await(() -> ExperienceUiChecks.has(test, lyric), "远端播放器未显示夹具歌词");
            JSONObject lyrics = request(address, credentials, "GET", "/lyrics?id=" + RemoteModeTransport.encode(playing.getString("id")), null);
            require(lyrics.getBoolean("timed") && lyrics.getString("text").contains(lyric), "电脑未返回对应时间轴歌词原文");
            await(() -> ExperienceUiChecks.has(test, UiStrings.f("当前歌词 · %1$s", lyric)), "远端歌词未显示真实播放位置对应的行");
            String nextLyric = args.getString("remote_ui_lyric_next", "");
            if (!nextLyric.isEmpty()) {
                LocalLyrics document = LocalLyrics.parse(lyrics.getString("text"));
                long target = document.lines.stream().filter(line -> line.text.equals(nextLyric)).findFirst()
                        .orElseThrow(() -> new AssertionError("夹具缺少第二个要验证的时间标签")).timeMs;
                JSONObject status = request(address, credentials, "GET", "/status", null);
                if (status.optJSONObject("status") != null) status = status.getJSONObject("status");
                RemoteSignalFacts.Position media = RemoteSignalFacts.position(status);
                require(media != null && media.id().equals(playing.getString("id")), "电脑当前曲目支持测试定位");
                double seconds = (target + 70) / 1000.0 - lyrics.optDouble("timeOffset", 0);
                require(seconds >= 0 && seconds < media.duration(), "第二句落在夹具实际音频时长内");
                JSONObject seek = new JSONObject().put("action", "seek").put("id", media.id())
                        .put("seconds", Double.toString(seconds));
                if (!media.revision().isEmpty()) seek.put("ifRevision", media.revision());
                request(address, credentials, "POST", "/command", seek);
                await(() -> ExperienceUiChecks.has(test, UiStrings.f("当前歌词 · %1$s", nextLyric)),
                        "电脑实际跳转后歌词仍停在旧句");
            }
            if (capture) RemoteModeUiChecks.screenshot(test, test.getTargetContext(), "media-lyrics");
            back(test);
            java.util.concurrent.atomic.AtomicBoolean artistOpened = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicBoolean actionsAligned = new java.util.concurrent.atomic.AtomicBoolean();
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                actionsAligned.set(StudioModeChecks.nowActionsShareTransportAxis(activity.getWindow().getDecorView()));
                android.view.View artistAction = activity.getWindow().getDecorView().findViewWithTag("remote-artist-entry");
                artistOpened.set(artistAction != null && artistAction.isClickable() && artistAction.performClick());
            });
            require(actionsAligned.get(), "遥控播放的三个底键与传输控制共用中轴");
            require(artistOpened.get(), "播放页电脑艺人信息仍可打开资料");
            await(() -> ExperienceUiChecks.has(test, artist) && ExperienceUiChecks.has(test, UiStrings.t("电脑艺人头像")),
                    "远端艺人未显示已解码的头像");
            if (capture) RemoteModeUiChecks.screenshot(test, test.getTargetContext(), "media-artist");
            back(test);
            back(test);
            StudioListenChecks.press(test, activity, UiStrings.t("设置"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("聆听模式"));
            ExperienceUiChecks.selectSheetOption(test, ListeningMode.BALANCED.label());
            await(() -> ListeningMode.current(test.getTargetContext()) == ListeningMode.BALANCED, "未从遥控返回本机");
            return "REMOTE_LIBRARY_MEDIA_PASS 真实电脑歌单新建/改名/追加及过期版本冲突、计时歌词及当前行、独立艺人头像、退出遥控";
        } catch (Exception | Error originalFailure) {
            failure = originalFailure;
            throw originalFailure;
        } finally {
            try {
                JSONObject list = request(address, credentials, "GET", "/playlists", null);
                JSONObject fixture = find(list, renamed);
                if (fixture == null) fixture = find(list, original);
                if (fixture != null) request(address, credentials, "POST", "/playlists", new JSONObject().put("action", "delete")
                        .put("id", fixture.getString("id")).put("ifRevision", list.getString("revision")));
            } catch (Exception | Error cleanup) {
                if (failure == null) throw cleanup;
                failure.addSuppressed(cleanup);
            }
        }
    }

    private static String checkChoices(Instrumentation test, MainActivity activity, Bundle args,
                                       JSONObject playing) throws Exception {
        require(!playing.optString("id").isEmpty(), "isolated PC plays a real fixture track");
        SignalChainChecks.orient(test, activity, false);
        StudioListenChecks.press(test, activity, UiStrings.t("展开电脑正在播放"));
        StudioListenChecks.press(test, activity, UiStrings.t("电脑歌词"));
        boolean capture = "1".equals(args.getString("remote_ui_capture"));
        boolean previewOpened = false;
        for (boolean cover : new boolean[]{true, false}) {
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("歌词选项"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t(cover ? "选择电脑封面" : "选择电脑歌词"));
            String first = UiStrings.f(cover ? "封面 %1$d" : "歌词 %1$d", 1);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("自动"))
                    || ExperienceUiChecks.has(test, UiStrings.t("暂时无法读取候选")), "PC choices resolve or report a generic error");
            for (String supplier : java.util.List.of("MusicBrainz", "Cover Art Archive", "iTunes", "LRCLIB",
                    "网易云音乐", "QQ 音乐", "TEAM Entertainment", "lrclib.net"))
                require(!ExperienceUiChecks.contains(test, supplier), "PC candidate sheet exposed a provider");
            if (capture) RemoteModeUiChecks.screenshot(test, test.getTargetContext(),
                    cover ? "remote-cover-choices-064" : "remote-lyric-choices-064");
            if (!cover && ExperienceUiChecks.has(test, first)) {
                ExperienceUiChecks.selectSheetOption(test, first);
                await(() -> ExperienceUiChecks.has(test, UiStrings.t("使用这版歌词")), "real PC candidate opens the preview");
                previewOpened = true;
                back(test);
                await(() -> ExperienceUiChecks.has(test, first)
                                && !ExperienceUiChecks.has(test, UiStrings.t("使用这版歌词")),
                        "关闭电脑歌词预览后，第一版歌词应重新出现在当前候选窗口");
            }
            back(test);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("歌词选项"))
                            && !ExperienceUiChecks.has(test, UiStrings.t("自动"))
                            && !ExperienceUiChecks.has(test, UiStrings.t("使用这版歌词")),
                    cover ? "关闭电脑封面候选后返回歌词页" : "关闭电脑歌词候选后返回歌词页");
        }
        back(test);
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("电脑歌词")), "关闭电脑歌词后返回正在播放");
        back(test);
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("展开电脑正在播放")), "退出正在播放后返回电脑曲库");
        return "REMOTE_MEDIA_CHOICES_064_PASS supplier-free cover and lyrics; PC lyric preview available=" + previewOpened;
    }

    private static JSONObject find(JSONObject list, String name) throws Exception {
        JSONArray items = list.getJSONArray("playlists");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            if (name.equals(item.optString("name"))) return item;
        }
        return null;
    }

    private static JSONObject request(String address, JSONObject credentials, String method, String path,
                                      JSONObject fields) throws Exception {
        return RemoteModeUiChecks.request(address, credentials, method, path, fields);
    }

    private static void back(Instrumentation test) {
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        test.waitForIdleSync();
    }

    private static void await(BooleanSupplier condition, String failure) {
        long end = SystemClock.elapsedRealtime() + 20000;
        while (SystemClock.elapsedRealtime() < end) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(150);
        }
        require(condition.getAsBoolean(), failure);
    }

    private static void require(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }
}
