package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;
import java.util.function.BooleanSupplier;

final class RemoteModeUiChecks {
    static String run(Instrumentation test, Bundle arguments) throws Exception {
        boolean readOnly = "1".equals(arguments.getString("remote_live_readonly"));
        check(readOnly || "1".equals(arguments.getString("remote_ui_isolated")), "写入测试仅可对隔离 PC 实例运行");
        String enteredAddress = arguments.getString("remote_ui_address");
        String address = RemoteModeTransport.address(enteredAddress);
        String code = arguments.getString("remote_ui_code", "");
        String song = arguments.getString("remote_ui_track", "");
        boolean capture = "1".equals(arguments.getString("remote_ui_capture"));
        boolean media = "1".equals(arguments.getString("remote_library_media_ui"));
        boolean nowActions = "1".equals(arguments.getString("remote_now_actions_ui"));
        boolean hardware = "1".equals(arguments.getString("remote_hardware_064"));
        boolean wideSignal = nowActions && "1".equals(arguments.getString("remote_ui_wide_signal"));
        boolean wideCatalog = "1".equals(arguments.getString("remote_catalog_ui"))
                && "1".equals(arguments.getString("remote_catalog_landscape"));
        boolean lyricsFollow = "1".equals(arguments.getString("remote_lyrics_follow_ui"));
        boolean home = "1".equals(arguments.getString("remote_home_061"));
        boolean legacy = "1".equals(arguments.getString("remote_ui_legacy"));
        boolean portrait = "1".equals(arguments.getString("remote_ui_portrait"));
        check((code.isEmpty() || code.matches("[0-9]{6}")) && (readOnly || !song.trim().isEmpty()),
                "提供曲库夹具名称，旧版可同时提供短效配对码");
        Context context = test.getTargetContext();
        SharedPreferences listening = context.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        SharedPreferences userHistory = context.getSharedPreferences("remote-listening-history", Context.MODE_PRIVATE);
        java.util.Map<String, ?> originalHistory = userHistory.getAll();
        String testVault = "pc-remote-ui-" + UUID.randomUUID();
        String testHistory = testVault + "-history";
        String originalMode = listening.getString("mode", null);
        check(ListeningMode.current(context) != ListeningMode.REMOTE, "先回到本机聆听模式");
        PlaybackTestIsolation isolation = readOnly ? null : new PlaybackTestIsolation(context);
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        PlaybackService service = null;
        boolean isolated = false;
        RemoteModeCredentials credentials = new RemoteModeCredentials(context, testVault);
        JSONObject fixture = null;
        String profileName = "Android QA " + UUID.randomUUID().toString().substring(0, 7);
        String previousRate = null, previousName = null;
        String previousFilter = null;
        JSONObject previousPeq = null;
        JSONObject previousPlayback = null;
        RemoteListeningHistory isolatedHistory = new RemoteListeningHistory(context, testHistory);
        Throwable testFailure = null;
        try {
            java.lang.reflect.Field controller = MainActivity.class.getDeclaredField("remoteController");
            java.lang.reflect.Field vault = RemoteModeController.class.getDeclaredField("credentials");
            controller.setAccessible(true);
            vault.setAccessible(true);
            java.util.concurrent.FutureTask<Void> setup = new java.util.concurrent.FutureTask<>(() -> {
                if (capture) {
                    activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (android.os.Build.VERSION.SDK_INT >= 27) activity.setTurnScreenOn(true);
                }
                vault.set(controller.get(activity), credentials);
                RemoteHome061Checks.useHistory(activity, isolatedHistory);
                return null;
            });
            test.runOnMainSync(setup);
            setup.get();
            if (wideSignal || wideCatalog || hardware) SignalChainChecks.orient(test, activity, true);
            else if (portrait) SignalChainChecks.orient(test, activity, false);
            await(() -> StudioListenChecks.activityIsBound(test, activity), 8000, "播放服务未连接");
            service = activity.outputService();
            PlaybackService.State state = StudioListenChecks.read(test, service);
            check(!state.playing && !state.preparing, "请先暂停或停止本机音乐");
            if (isolation != null) {
                isolation.begin(test, service);
                isolated = true;
            }
            navigate(test, activity, MainActivity.LISTEN);
            StudioListenChecks.press(test, activity, UiStrings.t("设置"));
            if (home) {
                ExperienceUiChecks.selectSheetOption(test, UiStrings.t("输出与设备"));
                StudioListenChecks.press(test, activity, UiStrings.t("RLNet · 遥控电脑"));
            } else {
                ExperienceUiChecks.selectSheetOption(test, UiStrings.t("聆听模式"));
                ExperienceUiChecks.selectSheetOption(test, "遥控模式");
            }
            await(() -> ExperienceUiChecks.has(test, "连接电脑播放器"), 5000, "连接面板未显示");
            if (code.isEmpty()) {
                JSONObject hello = RemoteModeTransport.json(address, "GET", "/hello", null, null);
                check(hello.optBoolean("pairApproval"), "电脑夹具未提供 RLNet 本机确认");
                String computer = hello.getString("name");
                ExperienceUiChecks.selectSheetOption(test, "重新扫描");
                await(() -> ExperienceUiChecks.has(test, computer), 10000, "未发现指定的隔离电脑");
                check(!ExperienceUiChecks.has(test, "电脑地址") && !ExperienceUiChecks.has(test, "电脑配对码"), "新版呈现了手动输入项");
                ExperienceUiChecks.selectSheetOption(test, computer);
                await(() -> ExperienceUiChecks.contains(test, "点「允许」") || ListeningMode.current(context) == ListeningMode.REMOTE,
                        10000, "手机未发出电脑授权请求");
            } else {
                test.runOnMainSync(() -> {
                    try {
                        ((RemoteModeController) controller.get(activity)).pair(address, code, (value, error) -> {
                            if (value != null) activity.acceptRemoteMode();
                        });
                    } catch (IllegalAccessException failure) { throw new AssertionError(failure); }
                });
                test.getUiAutomation().performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
            }
            await(() -> ListeningMode.current(context) == ListeningMode.REMOTE,
                    code.isEmpty() ? 60000 : 14000, "配对后未保存遥控聆听模式");
            RemoteModeController paired = (RemoteModeController) controller.get(activity);
            await(() -> {
                java.util.concurrent.atomic.AtomicBoolean online = new java.util.concurrent.atomic.AtomicBoolean();
                test.runOnMainSync(() -> {
                    RemoteModeController.Snapshot linked = paired.snapshot();
                    online.set(linked != null && linked.online);
                });
                return online.get();
            }, 8000, "遥控模式已保存，但电脑状态未上线");
            fixture = credentials.read();
            check(fixture != null && address.equals(fixture.optString("address")), "未安全保存预期电脑的隔离连接");
            String onlineHome = UiStrings.t("聆听") + " · " + UiStrings.t("远程播放");
            await(() -> ExperienceUiChecks.contains(test, onlineHome)
                            && ExperienceUiChecks.has(test, UiStrings.t("最近播放")),
                    8000, "电脑已上线，但当前页面无法访问在线遥控聆听首页");

            if (readOnly) return readOnlyUi(test, activity, address, fixture);
            if (home) {
                previousPlayback = RemoteLyricsFollowChecks.status(address, fixture);
                return RemoteHome061Checks.run(test, activity, isolatedHistory, address, fixture, song);
            }
            if ("1".equals(arguments.getString("remote_catalog_ui"))) {
                return catalogUi(test, activity, address, fixture, wideCatalog);
            }
            if (hardware) {
                previousPlayback = RemoteLyricsFollowChecks.status(address, fixture);
                return RemoteHardware064Checks.run(test, activity, address, fixture, song, capture);
            }
            navigate(test, activity, MainActivity.LIBRARY);
            await(() -> ExperienceUiChecks.has(test, song), 8000, "电脑曲库夹具未显示");
            if (lyricsFollow || nowActions || media) previousPlayback = RemoteLyricsFollowChecks.status(address, fixture);
            if (remoteLandscapeGrid(test, activity) != null) pressGridTrack(test, activity, song);
            else pressPortraitTrack(test, activity, song);
            JSONObject playing = null;
            for (int attempt = 0; attempt < 40; attempt++) {
                playing = request(address, fixture, "GET", "/status", null);
                if (playing.optBoolean("playing") && song.equals(playing.optString("title"))) break;
                SystemClock.sleep(100);
            }
            check(playing != null && playing.optBoolean("playing") && song.equals(playing.optString("title")), "电脑未实际点播所选曲目");
            check(!StudioListenChecks.read(test, service).playing, "电脑点播误启动本机");

            if (nowActions) {
                StudioListenChecks.press(test, activity, UiStrings.t("展开电脑正在播放"));
                java.util.concurrent.atomic.AtomicBoolean aligned = new java.util.concurrent.atomic.AtomicBoolean();
                await(() -> {
                    test.runOnMainSync(() -> aligned.set(
                            StudioModeChecks.nowActionsShareTransportAxis(activity.getWindow().getDecorView())));
                    return aligned.get() && ExperienceUiChecks.has(test, UiStrings.t("电脑歌词"))
                            && ExperienceUiChecks.has(test, UiStrings.t("信号链"))
                            && ExperienceUiChecks.has(test, UiStrings.t("电脑播放设置"));
                }, 8000, "电脑播放页显示三个与运输控制共用中轴的操作");
                if (wideSignal) return wideSignal(test, activity, context, address, fixture, playing, capture);
                if (capture) screenshot(test, context, "remote-now-actions");
                return "REMOTE_NOW_ACTIONS_PASS actual PC track and three aligned playback actions";
            }
            if (lyricsFollow) return RemoteLyricsFollowChecks.run(test, activity, arguments, address, fixture, playing, capture);
            if (media) return RemoteLibraryMediaChecks.run(test, activity, arguments, address, fixture, playing);
            if (legacy) return legacy(test, activity, address, fixture, playing, capture);

            navigate(test, activity, MainActivity.STUDIO);
            JSONObject profiles = request(address, fixture, "GET", "/studio", null);
            JSONArray slots = profiles.getJSONArray("slots");
            for (String slot : new String[]{"A", "B", "C", "D"}) {
                String row = slot + " · " + profile(slots, slot).getString("name");
                await(() -> ExperienceUiChecks.has(test, row), 6000, "未显示电脑参数组 " + slot);
            }
            if (capture) screenshot(test, context, "studio");
            JSONObject old = profile(slots, "B");
            previousName = old.getString("name");
            previousRate = old.getJSONObject("settings").getString("rate");
            previousFilter = old.getJSONObject("settings").getString("filter");
            StudioListenChecks.press(test, activity, "B · " + previousName);
            field(test, "参数组名称", profileName);
            ExperienceUiChecks.selectSheetOption(test, "重命名");
            await(() -> ExperienceUiChecks.has(test, "B · " + profileName), 8000, "编辑后未从电脑刷新参数组");
            StudioListenChecks.press(test, activity, "B · " + profileName);
            String newFilter = "poly-sinc-short-mp".equals(previousFilter) ? "poly-sinc-short-lp" : "poly-sinc-short-mp";
            remoteFilterPreview(test, newFilter, false, false, capture ? () -> screenshot(test, context, "filter") : null);
            check(!ExperienceUiChecks.has(test, "PCM 滤波 · " + newFilter), "取消预览不改变待保存滤波");
            remoteFilterPreview(test, newFilter, false, true, null);
            await(() -> ExperienceUiChecks.has(test, "PCM 滤波 · " + newFilter), 5000, "确认更新表单中的滤波");
            String beforeSave = profile(request(address, fixture, "GET", "/studio", null)
                    .getJSONArray("slots"), "B").getJSONObject("settings").getString("filter");
            check(previousFilter.equals(beforeSave), "确认预览不提前写入电脑");
            remoteFilterPreview(test, newFilter, true, false, null);
            remoteFilterPreview(test, "自动", true, false, null);
            String newRate = "88200".equals(previousRate) ? "44100" : "88200";
            field(test, "PCM 输出率（Hz 或 src）", newRate);
            ExperienceUiChecks.selectSheetOption(test, "保存电脑参数");
            await(() -> ExperienceUiChecks.has(test, "B · " + profileName), 8000, "保存后未回到参数列表");
            JSONObject saved = profile(request(address, fixture, "GET", "/studio", null).getJSONArray("slots"), "B");
            check(profileName.equals(saved.getString("name")) && newRate.equals(saved.getJSONObject("settings").getString("rate"))
                            && newFilter.equals(saved.getJSONObject("settings").getString("filter")),
                    "电脑实际未存入新名称、采样率或滤波");
            previousPeq = saved.getJSONObject("peq");
            double oldPreamp = previousPeq.getDouble("preamp");
            double newPreamp = oldPreamp == -3 ? -6 : -3;
            StudioListenChecks.press(test, activity, "B · " + profileName);
            editPeq(test, newPreamp, false);
            JSONObject canceled = profile(request(address, fixture, "GET", "/studio", null).getJSONArray("slots"), "B").getJSONObject("peq");
            check(previousPeq.toString().equals(canceled.toString()), "取消覆盖改动了电脑 PEQ");
            editPeq(test, newPreamp, true);
            await(() -> ExperienceUiChecks.has(test, "B · " + profileName), 8000, "保存 PEQ 后未回到参数列表");
            JSONObject actualPeq = profile(request(address, fixture, "GET", "/studio", null).getJSONArray("slots"), "B").getJSONObject("peq");
            check(actualPeq.getDouble("preamp") == newPreamp && actualPeq.getBoolean("bypass") == previousPeq.getBoolean("bypass")
                    && actualPeq.getJSONArray("bands").toString().equals(previousPeq.getJSONArray("bands").toString()),
                    "电脑实际未存入新前级或改动了原频段");
            navigate(test, activity, MainActivity.LISTEN);
            await(() -> ExperienceUiChecks.contains(test, "远程播放"), 5000, "遥控顶栏未显示在线状态");
            test.runOnMainSync(activity::chooseListeningMode);
            ExperienceUiChecks.selectSheetOption(test, "均衡");
            await(() -> ListeningMode.current(context) == ListeningMode.BALANCED, 5000, "未从遥控退出到本机");
            check(!StudioListenChecks.read(test, service).playing, "退出遥控误启动本机");
            return "REMOTE_MODE_UI_PASS paired mode, actual PC play, four remote slots, PCM/SDM filter preview, persisted rename/rate/filter/PEQ, cancel PEQ replacement, return to local";
        } catch (Exception | Error originalFailure) {
            testFailure = originalFailure;
            throw originalFailure;
        } finally {
            try {
                try {
                    if (fixture == null) fixture = credentials.read();
                    if (fixture != null) {
                        try {
                            if (lyricsFollow || home || nowActions || hardware || media) {
                                if (previousPlayback != null) RemoteLyricsFollowChecks.restore(address, fixture, previousPlayback);
                            } else if (!readOnly) {
                                request(address, fixture, "POST", "/command", new JSONObject().put("action", "stop"));
                            }
                            if (previousName != null) request(address, fixture, "POST", "/studio",
                                    new JSONObject().put("action", "rename").put("slot", "B").put("name", previousName));
                            if (previousRate != null) request(address, fixture, "POST", "/studio",
                                    new JSONObject().put("action", "save").put("slot", "B").put("rate", previousRate));
                            if (previousFilter != null) request(address, fixture, "POST", "/studio",
                                    new JSONObject().put("action", "save").put("slot", "B").put("filter", previousFilter));
                            if (previousPeq != null) request(address, fixture, "POST", "/studio",
                                    new JSONObject().put("action", "save").put("slot", "B").put("peq", previousPeq.toString()));
                        } finally { request(address, fixture, "POST", "/revoke", new JSONObject()); }
                    }
                } finally {
                    try {
                        if (isolated) isolation.restoreBeforeUnbind(test, service);
                    } finally {
                        try {
                            test.runOnMainSync(activity::finish);
                            test.waitForIdleSync();
                            SharedPreferences.Editor restoreMode = listening.edit();
                            if (originalMode == null) restoreMode.remove("mode");
                            else restoreMode.putString("mode", originalMode);
                            check(restoreMode.commit() && java.util.Objects.equals(originalMode, listening.getString("mode", null)),
                                    "未能恢复原来的聆听模式");
                            if (isolated) isolation.saveAndVerify();
                            check(originalHistory.equals(userHistory.getAll()), "用户的遥控播放记录应保持原样");
                        } finally {
                            try {
                                credentials.clear();
                            } finally {
                                boolean historyDeleted = context.deleteSharedPreferences(testHistory);
                                boolean vaultDeleted = context.deleteSharedPreferences(testVault);
                                check(historyDeleted && vaultDeleted, "未能删除本次验收的隔离记录或配对文件");
                            }
                        }
                    }
                }
            } catch (Exception | Error cleanup) {
                if (testFailure == null) throw cleanup;
                testFailure.addSuppressed(cleanup);
            }
        }
    }

    private static String readOnlyUi(Instrumentation test, MainActivity activity, String address, JSONObject access) throws Exception {
        JSONObject page = request(address, access, "GET", "/library?offset=0&limit=30", null);
        JSONArray items = page.getJSONArray("items");
        check(page.getInt("total") == 4 && items.length() == 4 && !page.optBoolean("hasMore"), "真实 PC 曲库应有 4 首");
        navigate(test, activity, MainActivity.LIBRARY);
        java.util.ArrayList<String> tracks = new java.util.ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            String title = items.getJSONObject(i).getString("title");
            await(() -> ExperienceUiChecks.has(test, title), 5000, "实际 PC 曲名未与手机显示一致");
            tracks.add(title);
        }
        JSONArray slots = request(address, access, "GET", "/studio", null).getJSONArray("slots");
        navigate(test, activity, MainActivity.STUDIO);
        java.util.ArrayList<String> profiles = new java.util.ArrayList<>();
        for (String slot : new String[]{"A", "B", "C", "D"}) {
            String name = slot + " · " + profile(slots, slot).getString("name");
            await(() -> ExperienceUiChecks.has(test, name), 5000, "实际 PC 参数组未与手机显示一致 " + slot);
            profiles.add(name);
        }
        return "REMOTE_LIVE_READ_ONLY_PASS tracks=" + new JSONArray(tracks) + " profiles=" + new JSONArray(profiles);
    }

    private static String wideSignal(Instrumentation test, MainActivity activity, Context context, String address,
                                     JSONObject fixture, JSONObject playing, boolean capture) throws Exception {
        java.util.concurrent.atomic.AtomicBoolean wide = new java.util.concurrent.atomic.AtomicBoolean();
        test.runOnMainSync(() -> wide.set(activity.wide()));
        check(wide.get(), "需要实际横屏窗口");
        if (capture) screenshot(test, context, "remote-now-landscape");
        StudioListenChecks.press(test, activity, UiStrings.t("信号链"));
        JSONObject current = request(address, fixture, "GET", "/status", null);
        check(playing.optString("id").equals(current.optString("id")), "核对信号链时电脑已换曲");
        boolean idle = Boolean.FALSE.equals(current.opt("playing")) && Boolean.FALSE.equals(current.opt("paused"));
        String fact = idle ? "" : current.optString("bitPerfect");
        String label = switch (fact) {
            case "direct" -> UiStrings.t("1-bit 逐位直通");
            case "yes" -> UiStrings.t("逐位直通");
            case "lossy" -> UiStrings.t("链路逐位 · 源有损");
            case "no" -> UiStrings.t("否");
            default -> UiStrings.t("待核验");
        };
        await(() -> ExperienceUiChecks.has(test, "Bit-perfect · " + label), 6000, "手机结论与实际电脑状态一致");
        String reason = idle ? "" : current.optString("bitPerfectWhy").trim();
        if (!reason.isEmpty())
            await(() -> ExperienceUiChecks.has(test, reason), 6000, "电脑实际结论原因可见");
        if (capture) screenshot(test, context, "remote-signal-landscape");
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("电脑歌词"))
                && ExperienceUiChecks.has(test, UiStrings.t("信号链")), 6000, "关闭信号链后返回正在播放");
        return "REMOTE_WIDE_SIGNAL_PASS bitPerfect=" + (fact.isEmpty() ? "unknown" : fact);
    }

    private static String catalogUi(Instrumentation test, MainActivity activity, String address, JSONObject fixture,
                                    boolean landscape) throws Exception {
        JSONObject firstPage = request(address, fixture, "GET", "/library?offset=0&limit=30", null);
        check(firstPage.optJSONArray("items") != null && firstPage.getJSONArray("items").length() == 30
                && firstPage.optBoolean("hasMore"), "电脑首批分页须只返回 30 首，并允许继续翻页");
        JSONObject lastPage = request(address, fixture, "GET", "/library?offset=10079&limit=1", null);
        JSONObject first = firstPage.getJSONArray("items").optJSONObject(0);
        JSONObject last = lastPage.getJSONArray("items").optJSONObject(0);
        check(firstPage.optInt("total") == 10080 && lastPage.optInt("total") == 10080
                        && first != null && last != null
                        && "Compact QA 00000".equals(first.optString("title"))
                        && "Compact QA 10079".equals(last.optString("title")),
                "须使用 Windows 独立 10080 曲夹具");
        check("QA Album 000".equals(first.optString("album")) && "QA Artist 000".equals(first.optString("artist"))
                        && "QA Album 839".equals(last.optString("album")) && "QA Artist 119".equals(last.optString("artist")),
                "Windows 万曲夹具的专辑或艺人标签未就绪，请检查索引是否被重新扫描");
        long begin = SystemClock.elapsedRealtime();
        navigate(test, activity, MainActivity.LIBRARY);
        await(() -> ExperienceUiChecks.has(test, "Compact QA 00000"), 6000, "万曲首屏未加载");
        long cold = SystemClock.elapsedRealtime() - begin;

        begin = SystemClock.elapsedRealtime();
        StudioListenChecks.press(test, activity, UiStrings.t("下一页"));
        await(() -> ExperienceUiChecks.has(test, "Compact QA 00030"), 6000, "下一页未加载第一首正确歌曲");
        long next = SystemClock.elapsedRealtime() - begin;
        begin = SystemClock.elapsedRealtime();
        StudioListenChecks.press(test, activity, UiStrings.t("上一页"));
        await(() -> ExperienceUiChecks.has(test, "Compact QA 00000"), 6000, "上一页未返回原歌曲");
        long back = SystemClock.elapsedRealtime() - begin;

        StudioListenChecks.press(test, activity, UiStrings.t("专辑"));
        begin = SystemClock.elapsedRealtime();
        navigate(test, activity, MainActivity.LISTEN);
        long leaveGrouping = SystemClock.elapsedRealtime() - begin;
        check(leaveGrouping < 1500, "后台整理曲库时主线程导航超过 1.5 秒");
        navigate(test, activity, MainActivity.LIBRARY);
        begin = SystemClock.elapsedRealtime();
        StudioListenChecks.press(test, activity, UiStrings.t("专辑"));
        await(() -> ExperienceUiChecks.has(test, "QA Album 000"), 15000, "万曲专辑分组未加载");
        long albums = SystemClock.elapsedRealtime() - begin;
        if (landscape) openFirstAlbumWithDpad(test, activity);
        else StudioListenChecks.press(test, activity, "QA Album 000");
        await(() -> ExperienceUiChecks.has(test, "Compact QA 00000"), 5000, "专辑曲目与 PC 不一致");
        begin = SystemClock.elapsedRealtime();
        StudioListenChecks.press(test, activity, UiStrings.t("艺人"));
        await(() -> ExperienceUiChecks.has(test, "QA Artist 000"), 5000, "万曲艺人分组未加载");
        long artists = SystemClock.elapsedRealtime() - begin;

        StudioListenChecks.press(test, activity, UiStrings.t("搜索音乐"));
        String searchLabel = UiStrings.t("搜索曲名、艺人或专辑");
        field(test, searchLabel, "QA Album 00");
        begin = SystemClock.elapsedRealtime();
        field(test, searchLabel, "Compact QA 10079");
        await(() -> songResult(test.getUiAutomation().getRootInActiveWindow(), "Compact QA 10079"), 6500, "末页歌曲搜索无结果");
        long search = SystemClock.elapsedRealtime() - begin;
        check(!songResult(test.getUiAutomation().getRootInActiveWindow(), "Compact QA 00000"), "过期搜索结果覆盖了新查询");
        return "REMOTE_CATALOG_UI_PASS tracks=10080 coldMs=" + cold + " nextMs=" + next + " backMs=" + back
                + " navigateDuringGroupingMs=" + leaveGrouping + " albumsMs=" + albums + " artistsMs=" + artists
                + " exactSearchMs=" + search + " landscapeDpad=" + landscape;
    }

    private static android.widget.GridView remoteLandscapeGrid(Instrumentation test, MainActivity activity) {
        java.util.concurrent.atomic.AtomicReference<android.widget.GridView> result = new java.util.concurrent.atomic.AtomicReference<>();
        test.runOnMainSync(() -> result.set(activity.getWindow().getDecorView().findViewWithTag("remote-library-grid-landscape")));
        return result.get();
    }

    private static void pressPortraitTrack(Instrumentation test, MainActivity activity, String title) {
        await(() -> PhysicalRemote064Checks.onMain(test, () -> {
            View root = activity.getWindow().getDecorView();
            View row = portraitTrack(root, title);
            if (row == null || !row.isShown() || !row.isEnabled() || !row.isClickable()) return false;
            row.requestRectangleOnScreen(new android.graphics.Rect(0, 0, row.getWidth(), row.getHeight()), true);
            android.graphics.Rect visible = new android.graphics.Rect();
            return row.getGlobalVisibleRect(visible) && visible.height() > 0
                    && row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null);
        }), 8500, "已找到曲名，但未找到该录音可点击的电脑曲库行 " + title);
    }

    private static View portraitTrack(View view, String title) {
        if (view.getTag() instanceof String tag && tag.startsWith("remote-track-row:") && tileText(view, title)) return view;
        if (view instanceof android.view.ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                View found = portraitTrack(group.getChildAt(index), title);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void pressGridTrack(Instrumentation test, MainActivity activity, String label) {
        await(() -> {
            android.widget.GridView grid = remoteLandscapeGrid(test, activity);
            if (grid == null) return false;
            java.util.concurrent.atomic.AtomicBoolean pressed = new java.util.concurrent.atomic.AtomicBoolean();
            test.runOnMainSync(() -> {
                for (int i = 0; i < grid.getChildCount(); i++) {
                    View tile = grid.getChildAt(i);
                    if (tileText(tile, label)) {
                        int position = grid.getFirstVisiblePosition() + i;
                        pressed.set(grid.performItemClick(tile, position, grid.getItemIdAtPosition(position)));
                        return;
                    }
                }
            });
            return pressed.get();
        }, 5000, "找不到横屏电脑曲库中的实际曲目");
    }

    private static boolean tileText(View view, String title) {
        if (view instanceof android.widget.TextView text && title.contentEquals(text.getText())) return true;
        if (view instanceof android.view.ViewGroup body)
            for (int i = 0; i < body.getChildCount(); i++) if (tileText(body.getChildAt(i), title)) return true;
        return false;
    }

    private static void openFirstAlbumWithDpad(Instrumentation test, MainActivity activity) {
        android.widget.GridView grid = remoteLandscapeGrid(test, activity);
        check(grid != null, "横屏保持可虚拟化的电脑专辑网格");
        java.util.concurrent.atomic.AtomicInteger direction = new java.util.concurrent.atomic.AtomicInteger();
        test.runOnMainSync(() -> {
            check(grid.getNumColumns() >= 2 && grid.getCount() >= 2, "横屏至少两列真实专辑");
            grid.requestFocusFromTouch();
            grid.setSelection(1);
            direction.set(grid.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                    ? android.view.KeyEvent.KEYCODE_DPAD_RIGHT : android.view.KeyEvent.KEYCODE_DPAD_LEFT);
        });
        await(() -> gridSelection(test, grid) == 1, 5000, "聚焦第二张电脑专辑");
        test.sendKeyDownUpSync(direction.get());
        await(() -> gridSelection(test, grid) == 0, 5000, "方向键回到第一张电脑专辑");
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER);
    }

    private static int gridSelection(Instrumentation test, android.widget.GridView grid) {
        java.util.concurrent.atomic.AtomicInteger result = new java.util.concurrent.atomic.AtomicInteger();
        test.runOnMainSync(() -> result.set(grid.getSelectedItemPosition()));
        return result.get();
    }

    private static boolean songResult(AccessibilityNodeInfo node, String title) {
        if (node == null) return false;
        if (!node.isEditable() && node.isVisibleToUser() && android.text.TextUtils.equals(title, node.getText())) return true;
        for (int i = 0; i < node.getChildCount(); i++) if (songResult(node.getChild(i), title)) return true;
        return false;
    }

    private static JSONObject profile(JSONArray slots, String id) throws Exception {
        for (int i = 0; i < slots.length(); i++) if (id.equals(slots.getJSONObject(i).optString("id"))) return slots.getJSONObject(i);
        throw new AssertionError("缺少电脑参数组 " + id);
    }

    private static String legacy(Instrumentation test, MainActivity activity, String address, JSONObject fixture,
                                 JSONObject playing, boolean capture) throws Exception {
        String id = playing.getString("id");
        String title = playing.getString("title");
        expectUnsupported(address, fixture, "/playlists");
        expectUnsupported(address, fixture, "/lyrics?id=" + RemoteModeTransport.encode(id));
        test.runOnMainSync(() -> activity.navigate(MainActivity.NOW));
        StudioListenChecks.press(test, activity, "暂停");
        await(() -> ExperienceUiChecks.has(test, "播放"), 9000, "旧电脑的暂停状态未更新");
        JSONObject paused = request(address, fixture, "GET", "/status", null);
        check(paused.optBoolean("paused") && id.equals(paused.optString("id")), "旧电脑未实际暂停选中的曲目");
        StudioListenChecks.press(test, activity, "电脑歌词");
        expectUpgrade(test, "正在读取电脑歌词");
        if (capture) screenshot(test, test.getTargetContext(), "legacy-lyrics");
        ExperienceUiChecks.selectSheetOption(test, "收起歌词");
        navigate(test, activity, MainActivity.LIBRARY);
        await(() -> ExperienceUiChecks.has(test, title), 8000, "关闭缺词提示后未回到旧电脑曲库");
        StudioListenChecks.press(test, activity, "电脑歌单 ›");
        expectUpgrade(test, "正在读取电脑资料");
        check(!ExperienceUiChecks.has(test, "新建电脑歌单"), "旧电脑歌单错误显示可编辑空列表");
        if (capture) screenshot(test, test.getTargetContext(), "legacy-playlists");
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        navigate(test, activity, MainActivity.STUDIO);
        JSONArray slots = request(address, fixture, "GET", "/studio", null).getJSONArray("slots");
        for (String slot : new String[]{"A", "B", "C", "D"}) {
            String name = slot + " · " + profile(slots, slot).getString("name");
            await(() -> ExperienceUiChecks.has(test, name), 6000, "旧电脑参数组未显示 " + slot);
        }
        test.runOnMainSync(() -> activity.navigate(MainActivity.NOW));
        StudioListenChecks.press(test, activity, "播放");
        await(() -> ExperienceUiChecks.has(test, "暂停"), 9000, "旧电脑继续播放状态未更新");
        JSONObject resumed = request(address, fixture, "GET", "/status", null);
        check(resumed.optBoolean("playing") && id.equals(resumed.optString("id")), "旧电脑版恢复没有继续原曲");
        test.runOnMainSync(activity::chooseListeningMode);
        ExperienceUiChecks.selectSheetOption(test, "均衡");
        await(() -> ListeningMode.current(test.getTargetContext()) == ListeningMode.BALANCED, 5000, "未返回本机聆听");
        return "REMOTE_UI_LEGACY_PASS paired old PC library play/pause/resume A-D with two unsupported feature messages and restored local session";
    }

    private static void expectUnsupported(String address, JSONObject fixture, String path) throws Exception {
        try {
            request(address, fixture, "GET", path, null);
            throw new AssertionError("此测试使用的电脑已提供新端点，请使用实际旧版隔离电脑");
        } catch (RemoteModeTransport.Failure failure) {
            check(failure.status == 404, "旧端点应明确返回 404");
        }
    }

    private static void expectUpgrade(Instrumentation test, String loading) {
        await(() -> ExperienceUiChecks.contains(test, "升级电脑版"), 8000, "未说明升级电脑版");
        long until = SystemClock.elapsedRealtime() + 4100;
        while (SystemClock.elapsedRealtime() < until) {
            check(ExperienceUiChecks.contains(test, "升级电脑版") && !ExperienceUiChecks.contains(test, loading),
                    "旧版提示在定时刷新时消失或重复显示加载");
            SystemClock.sleep(275);
        }
    }

    static JSONObject request(String address, JSONObject fixture, String method, String path, JSONObject form) throws Exception {
        JSONObject result = RemoteModeTransport.json(address, method, path, fixture.getString("token"), form);
        check(result.optBoolean("ok"), "隔离电脑请求失败 " + path);
        return result;
    }

    static void navigate(Instrumentation test, MainActivity activity, int tab) {
        java.util.concurrent.FutureTask<Boolean> click = new java.util.concurrent.FutureTask<>(() -> {
            View item = activity.getWindow().getDecorView().findViewWithTag("navigation-" + tab);
            return item != null && item.performClick();
        });
        test.runOnMainSync(click);
        try {
            check(click.get(), "找不到真实导航 " + tab);
        } catch (java.util.concurrent.ExecutionException failure) {
            throw new AssertionError("点击真实导航失败 " + tab, failure.getCause());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("等待真实导航中断 " + tab, failure);
        }
    }

    static void field(Instrumentation test, String label, String value) {
        await(() -> enter(test.getUiAutomation().getRootInActiveWindow(), label, value), 6000, "无法填写 " + label);
    }

    private static void editPeq(Instrumentation test, double preamp, boolean apply) throws Exception {
        ExperienceUiChecks.selectSheetOption(test, "电脑参数均衡器");
        ExperienceUiChecks.selectSheetOption(test, "编辑电脑 PEQ");
        field(test, "前级增益 dB", Double.toString(preamp));
        ExperienceUiChecks.selectSheetOption(test, "保存到 电脑 B 组");
        await(() -> ExperienceUiChecks.has(test, "保存到电脑 B 组？"), 5000, "PEQ 覆盖确认未显示");
        ExperienceUiChecks.selectSheetOption(test, apply ? "确认" : "取消");
    }

    private interface Capture { void run() throws Exception; }

    private static void remoteFilterPreview(Instrumentation test, String choice, boolean sdm, boolean accept, Capture capture)
            throws Exception {
        ExperienceUiChecks.selectSheetOption(test, sdm ? "选择电脑SDM 滤波" : "选择电脑PCM 滤波");
        String term = "自动".equals(choice) ? "auto" : choice.substring("poly-sinc-".length());
        field(test, "搜索滤波器", term);
        ExperienceUiChecks.selectSheetOption(test, choice);
        if ("自动".equals(choice)) {
            await(() -> ExperienceUiChecks.contains(test, "采用电脑端的自动滤波设置"), 5000, "SDM 自动的目录说明");
        } else {
            await(() -> ExperienceUiChecks.has(test, "滤波参考图") && ExperienceUiChecks.contains(test, "目录参考脉冲")
                            && ExperienceUiChecks.contains(test, "目标阻带衰减")
                            && !ExperienceUiChecks.contains(test, "当前音源 ·"),
                    6000, "电脑滤波查看目录曲线，未混入手机音源测量");
        }
        if (capture != null) capture.run();
        ExperienceUiChecks.selectSheetOption(test, accept ? "采用此滤波" : "关闭");
    }

    static void screenshot(Instrumentation test, Context context, String label) throws Exception {
        try { test.getUiAutomation().waitForIdle(250, 1500); }
        catch (java.util.concurrent.TimeoutException ignored) { }
        SystemClock.sleep(300);
        android.graphics.Bitmap image;
        try (java.io.InputStream pixels = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                test.getUiAutomation().executeShellCommand("screencap -p"))) {
            image = android.graphics.BitmapFactory.decodeStream(pixels);
        } catch (java.io.IOException unavailable) {
            image = null;
        }
        if (image == null) image = test.getUiAutomation().takeScreenshot();
        check(image != null, "无法截取遥控音乐台");
        if (!hasVisibleFrame(image)) {
            Bundle info = new Bundle();
            info.putString("stream", "\nREMOTE_UI_CAPTURE_UNUSABLE_" + label.toUpperCase(java.util.Locale.ROOT)
                    + "=" + image.getWidth() + "x" + image.getHeight() + " 黑帧\n");
            test.sendStatus(0, info);
            image.recycle();
            return;
        }
        java.io.File file = java.io.File.createTempFile("remote-ui-" + label + "-", ".png", context.getCacheDir());
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out), "无法写入遥控音乐台截图");
        } finally { image.recycle(); }
        Bundle info = new Bundle();
        info.putString("stream", "\nREMOTE_UI_CAPTURE_" + label.toUpperCase(java.util.Locale.ROOT)
                + "=" + file.getAbsolutePath() + "\n");
        test.sendStatus(0, info);
    }

    private static boolean hasVisibleFrame(android.graphics.Bitmap image) {
        int lit = 0;
        for (int row = 0; row < 12; row++) for (int col = 0; col < 16; col++) {
            int color = image.getPixel((2 * col + 1) * image.getWidth() / 32, (2 * row + 1) * image.getHeight() / 24);
            if ((color & 255) > 22 || ((color >>> 8) & 255) > 22 || ((color >>> 16) & 255) > 22) lit++;
        }
        return lit >= 32;
    }

    private static boolean enter(AccessibilityNodeInfo node, String label, String value) {
        if (node == null) return false;
        if (node.isEditable() && label.equals(String.valueOf(node.getContentDescription()))) {
            if (!node.isVisibleToUser()) {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId());
                return false;
            }
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        }
        for (int i = 0; i < node.getChildCount(); i++) if (enter(node.getChild(i), label, value)) return true;
        return false;
    }

    private static void await(BooleanSupplier condition, int timeout, String message) {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        do {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(45);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(message);
    }

    private static void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
