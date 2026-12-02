package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class MobileRefinementChecks {
    private static final String STUDIO_PREFS = "player-ui";
    private static final String LISTEN_PREFS = "rlplayer_listening";
    private static final String PICKER = "选择滤波预设";
    private static final String PCM_CANDIDATE = "poly-sinc-short-mp";
    private static final List<String> NAV = Arrays.asList("我的最爱", "聆听", "曲库", "音乐台");
    private static final String[] NAMES = {"晨间测试", "夜色测试", "人声测试", "弦乐测试"};

    static String run(Instrumentation test, Bundle args) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29) throw new AssertionError("QA window inspection requires Android 10+");
        Context target = test.getTargetContext();
        Map<String, ?> baselineStudio = new HashMap<>(target.getSharedPreferences(STUDIO_PREFS, 0).getAll());
        Map<String, ?> baselineListening = new HashMap<>(target.getSharedPreferences(LISTEN_PREFS, 0).getAll());
        String visual = args == null ? "" : args.getString("refinement_visual", "");
        String orientation = args == null ? "" : args.getString("refinement_orientation", "");
        ListeningMode current = ListeningMode.current(target);
        require(current != ListeningMode.REMOTE, "校验需要本机聆听模式");
        boolean studioActive = current == ListeningMode.CUSTOM;
        require(!studioActive || baselineStudio.containsKey("live_studio"),
                "正式参数组尚未完成一次性迁移，请先正常启动应用");
        if (!visual.isEmpty() && !visual.equals("studio") && !visual.equals("favorites"))
            require(studioActive, "从设置明确启用音乐台后，才可验收滤波和均衡截图");
        String prefix = "refinement-qa-" + UUID.randomUUID();
        Context prefsContext = isolated(target, prefix);
        SharedPreferences prefs = prefsContext.getSharedPreferences(STUDIO_PREFS, 0);
        require(ListeningMode.current(prefsContext) == ListeningMode.BIT_PERFECT, "fresh listening default is BIT_PERFECT");
        ListeningMode.WARM.save(prefsContext);
        require(ListeningMode.current(isolated(target, prefix)) == ListeningMode.WARM, "explicit choice persisted on reopening");
        StudioBank active = new StudioBank(2, "poly-sinc-gauss-medium", new JSONObject());
        active.saveActive(prefs, 0);
        StudioBank working = new StudioBank(2, "poly-sinc-short-lp", new JSONObject());
        for (int slot = 0; slot < 4; slot++) working.save(prefs, slot);
        if (!visual.isEmpty()) {
            prefs.edit().putInt("bank", 2).commit();
            if (visual.equals("sdm")) working.withDsd(true, 64).save(prefs, 2);
        }
        File study = File.createTempFile("refinement-silent-source-", ".wav", target.getCacheDir());
        CastFormatChecks.writeSource(study);

        MainActivity activity = null;
        try {
            activity = launch(test, prefs, study);
            if (!visual.isEmpty()) {
                boolean landscape = orientation.equals("current")
                        ? activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
                        : !orientation.equals("portrait");
                if (!orientation.equals("current")) orient(test, activity, landscape);
                if (visual.equals("favorites")) {
                    favorites(test, activity, landscape);
                } else {
                    studio(test, activity);
                    require(activity.bank() == 2 && activity.appliedBank() == 0, "截图只查看测试参数组");
                    if (visual.equals("sdm")) openPicker(test, "SDM 滤波");
                    else if (visual.equals("studio")) verifyLiveControls(test, activity);
                    else if (visual.equals("eq")) {
                        clickWindow(test, "均衡器");
                        require(ExperienceUiChecks.has(test, "参数均衡器（PEQ）") && ExperienceUiChecks.has(test, "导入耳机 EQ")
                                && ExperienceUiChecks.has(test, "导入 PEQ"), "EQ 三个入口");
                    }
                    else {
                        openPcmPicker(test, activity);
                        if (visual.equals("pcm-detail-pair")) {
                            long openedAt = selectCandidate(test, PCM_CANDIDATE);
                            return screenshotPair(test, target, activity, landscape, openedAt);
                        }
                        if (visual.equals("pcm-detail")) candidate(test, PCM_CANDIDATE);
                        else require(visual.equals("pcm"), "visual must be favorites, studio, eq, pcm, pcm-detail, or sdm");
                    }
                }
                String name = "refinement-" + visual + "-" + (landscape ? "landscape" : "portrait") + ".png";
                screenshot(test, target, name);
                return "MOBILE_REFINEMENT_VISUAL files/" + name + " savedListeningUnchanged=true savedStudioUnchanged=true";
            }

            orient(test, activity, true);
            favorites(test, activity, true);
            orient(test, activity, false);
            favorites(test, activity, false);
            studio(test, activity);
            verifyLiveControls(test, activity);
            if (!studioActive) {
                require(activity.activeSettings().sameSettings(active), "普通模式浏览音乐台不应用隔离参数组");
                MainActivity previous = activity;
                close(test, previous);
                activity = launch(test, prefs, study);
                studio(test, activity);
                verifyLiveControls(test, activity);
                require(ListeningMode.current(target) == current && activity.activeSettings().sameSettings(active),
                        "普通聆听模式和保存的参数在重开后保持");
                close(test, activity);
                activity = null;
                return "MOBILE_REFINEMENT_LOCKED_PASS " + StudioModeChecks.run(test, false);
            }
            for (int slot = 0; slot < NAMES.length; slot++) {
                setEditing(test, activity, slot);
                clickWindow(test, "参数组");
                clickWindow(test, "重命名当前组");
                setText(test, "参数组名称", NAMES[slot]);
                clickWindow(test, "保存名称");
                require(NAMES[slot].equals(prefs.getString("studio_name_" + slot, "")), "saved name for slot " + slot);
            }
            MainActivity closed = activity;
            close(test, closed);
            activity = launch(test, prefsContext.getSharedPreferences(STUDIO_PREFS, 0), study);
            require(activity != closed, "new Activity after closing the editor");
            require(activity.bank() == 3 && activity.appliedBank() == 3, "显式音乐台模式下，重开仍选中并使用 D 组");
            for (int slot = 0; slot < NAMES.length; slot++) {
                require(NAMES[slot].equals(activity.bankName(slot)), "A-D persisted after relaunch");
            }
            require(activity.activeSettings().sameSettings(StudioBank.load(prefs, 3)), "恢复已应用的隔离 D 组");
            setEditing(test, activity, 2);
            studio(test, activity);
            StudioBank before = activity.studioSettings(2);
            openPicker(test, "PCM 滤波");
            candidate(test, PCM_CANDIDATE);
            require(activity.studioSettings(2).sameSettings(before), "candidate details do not save during preview");
            clickWindow(test, "关闭");
            require(activity.studioSettings(2).sameSettings(before), "closing candidate discards it");
            if (!hasList(test)) openPicker(test, "PCM 滤波");
            candidate(test, PCM_CANDIDATE);
            clickWindow(test, "采用此滤波");
            require(PCM_CANDIDATE.equals(activity.studioSettings(2).preset)
                            && activity.activeSettings().sameSettings(activity.studioSettings(2)),
                    "候选只在确认后保存并应用到隔离 C 组");
            setEditing(test, activity, 3);
            int sdm = openSdm(test, activity);
            StudioBank draft = activity.studioSettings(3);
            int expectedSdm = NativeDsp.supportedSdmPresetNamesForSource(44100, draft.dsdMultiple, 2,
                    draft.effects.optInt("twoStage", 0)).length;
            require(sdm >= 8 && sdm == expectedSdm,
                    "picker exposes the verified native SDM catalog, shown " + sdm);
            verifySdmStagePreview(test, activity, draft);
            require(activity.appliedBank() == 3 && activity.activeSettings().sameSettings(activity.studioSettings(3)),
                    "分级与滤波组合只在确认后应用到隔离 D 组");
            return "MOBILE_REFINEMENT favoritesFirst=landscape+portrait independentPage=true bitPerfectDefault=true "
                    + "savedListeningRetained=true fourNamesAfterRelaunch=true explicitStudioAppliesBank=true "
                    + "filterPreviewWithoutCommit=true confirmedOnlyC=true sdmStageReplacementPreview=true sdmChoices=" + sdm;
        } finally {
            if (activity != null) close(test, activity);
            study.delete();
            target.deleteSharedPreferences(prefix + "-" + STUDIO_PREFS);
            target.deleteSharedPreferences(prefix + "-" + LISTEN_PREFS);
            require(baselineStudio.equals(target.getSharedPreferences(STUDIO_PREFS, 0).getAll())
                            && baselineListening.equals(target.getSharedPreferences(LISTEN_PREFS, 0).getAll()),
                    "real user preferences must remain untouched");
        }
    }

    private static Context isolated(Context context, String prefix) {
        return new ContextWrapper(context) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(prefix + "-" + name, mode);
            }
        };
    }

    private static MainActivity launch(Instrumentation test, SharedPreferences prefs, File study) throws Exception {
        MainActivity opened = (MainActivity) test.startActivitySync(new Intent(test.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try {
            long deadline = SystemClock.elapsedRealtime() + 8000;
            while (!StudioListenChecks.activityIsBound(test, opened) && SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(40);
            require(StudioListenChecks.activityIsBound(test, opened), "等候本机播放服务连接");
            java.util.concurrent.FutureTask<Void> fixture = new java.util.concurrent.FutureTask<>(() -> {
                PlaybackService original = opened.outputService();
                original.removeListener((Runnable) field("onPlaybackChange").get(opened));
                opened.unbindService((android.content.ServiceConnection) field("connection").get(opened));
                field("bound").setBoolean(opened, false);
                PlaybackService detached = new PlaybackService();
                playbackField("destroyed").setBoolean(detached, true);
                MusicLibrary.Track track = new MusicLibrary.Track("mobile-refinement-source", android.net.Uri.fromFile(study),
                        "滤波验收音源", "", "", 5000, 44100, 16, "audio/wav", null);
                playbackField("queue").set(detached, java.util.Collections.singletonList(track));
                playbackField("index").setInt(detached, 0);
                playbackField("duration").setLong(detached, track.durationMs);
                playbackField("restoredPause").setBoolean(detached, true);
                field("service").set(opened, detached);
                field("preferences").set(opened, prefs);
                field("bank").setInt(opened, prefs.getInt("bank", 0));
                field("appliedBank").setInt(opened, prefs.getInt("applied_bank", 0));
                opened.navigate(MainActivity.LISTEN);
                return null;
            });
            test.runOnMainSync(fixture);
            fixture.get();
            test.waitForIdleSync();
            return opened;
        } catch (Exception | AssertionError failure) {
            close(test, opened);
            throw failure;
        }
    }

    private static Field playbackField(String name) throws NoSuchFieldException {
        Field field = PlaybackService.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field field = MainActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void close(Instrumentation test, MainActivity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        test.runOnMainSync(() -> {
            activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            activity.finish();
        });
        test.waitForIdleSync();
    }

    private static void orient(Instrumentation test, MainActivity activity, boolean landscape) {
        int request = landscape ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        int expected = landscape ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
        test.runOnMainSync(() -> activity.setRequestedOrientation(request));
        long deadline = SystemClock.elapsedRealtime() + 7000;
        while (activity.getResources().getConfiguration().orientation != expected) {
            require(SystemClock.elapsedRealtime() < deadline, "orientation requested=" + expected
                    + " actual=" + activity.getResources().getConfiguration().orientation
                    + " display=" + activity.getWindowManager().getDefaultDisplay().getDisplayId());
            SystemClock.sleep(60);
        }
        test.waitForIdleSync();
    }

    private static void favorites(Instrumentation test, MainActivity activity, boolean landscape) {
        test.runOnMainSync(() -> activity.navigate(MainActivity.LISTEN));
        awaitView(test, v -> ("navigation-" + MainActivity.FAVORITES).equals(v.getTag()) && v.getWidth() > 0,
                "laid out favorites navigation");
        test.runOnMainSync(() -> {
            View decor = activity.getWindow().getDecorView();
            require(decor.findViewWithTag("navigation-" + MainActivity.DEVICES) == null, "设备不占导航栏");
            int previous = Integer.MIN_VALUE;
            for (String label : NAV) {
                View item = scan(decor, node -> label.contentEquals(description(node)) && node.getTag() instanceof String
                        && ((String) node.getTag()).startsWith("navigation-"));
                require(item != null && item.isShown(), "visible navigation " + label);
                int[] screen = new int[2];
                item.getLocationOnScreen(screen);
                int coordinate = screen[landscape ? 1 : 0];
                require(coordinate > previous, "ordered visible navigation starts with 我的最爱");
                previous = coordinate;
            }
            View favorite = decor.findViewWithTag("navigation-" + MainActivity.FAVORITES);
            require(favorite.performClick(), "favorites open action");
            View shown = activity.getWindow().getDecorView();
            require(shown.findViewWithTag("navigation-" + MainActivity.FAVORITES).isSelected()
                            && !shown.findViewWithTag("navigation-" + MainActivity.LIBRARY).isSelected()
                            && scan(shown, node -> node instanceof TextView && "我的最爱".contentEquals(((TextView) node).getText())
                                && ((TextView) node).getTextSize() > activity.ui().dp(18)) != null,
                    "favorites has its own surface and selected tab");
        });
        test.waitForIdleSync();
    }

    private static void studio(Instrumentation test, MainActivity activity) {
        AtomicReference<Boolean> opened = new AtomicReference<>(false);
        test.runOnMainSync(() -> {
            View nav = activity.getWindow().getDecorView().findViewWithTag("navigation-" + MainActivity.STUDIO);
            opened.set(nav != null && nav.performClick());
        });
        require(opened.get(), "studio navigation");
        test.waitForIdleSync();
        String expected = UiStrings.t(activity.studioModeActive() ? "参数组" : "选择聆听模式");
        activityControl(test, activity, node -> expected.equals(text(node)), expected);
    }

    private static void verifyLiveControls(Instrumentation test, MainActivity activity) {
        AtomicReference<String> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            if (scan(root, node -> UiStrings.t("输出设备").equals(text(node))) != null) {
                failure.set("音乐台不应重复输出设备入口");
                return;
            }
            boolean active = activity.studioModeActive();
            boolean bank = scan(root, node -> UiStrings.t("参数组").equals(text(node))) != null;
            boolean switchEntry = scan(root, node -> UiStrings.t("选择聆听模式").equals(text(node))) != null;
            if (bank != active || switchEntry == active
                    || !active && scan(root, node -> UiStrings.t("选择滤波预设").equals(description(node))) != null) {
                failure.set("只有显式启用音乐台时才显示参数组与滤波控制");
                return;
            }
            for (String obsolete : new String[]{"播放试听", "应用至播放", "选择或命名参数组", "命名参数组",
                    "响度一致（ReplayGain）", "滤波 A/B 试听"}) {
                if (scan(root, node -> obsolete.equals(text(node)) || obsolete.equals(description(node))) != null) {
                    failure.set("音乐台首层不应显示 " + obsolete);
                    return;
                }
            }
            if (active && !activity.activeSettings().bypass) {
                String[] exposed = activity.activeSettings().dsdMode
                        ? new String[]{"调制器 / 噪声整形", "调制器抖动"}
                        : new String[]{"抖动", "噪声整形"};
                for (String required : exposed) {
                    String expectedLabel = UiStrings.t(required);
                    if (scan(root, node -> expectedLabel.equals(text(node)) || expectedLabel.equals(description(node))) == null) {
                        failure.set("音乐台首层应直接外置显示 " + required);
                        return;
                    }
                }
            }
        });
        require(failure.get() == null, failure.get());
    }

    private static void setEditing(Instrumentation test, MainActivity activity, int slot) {
        studio(test, activity);
        clickWindow(test, "参数组");
        clickWindow(test, activity.bankLabel(slot));
        test.waitForIdleSync();
        require(activity.bank() == slot, "通过菜单选择参数组 " + (char) ('A' + slot));
    }

    private static void openPicker(Instrumentation test, String title) {
        clickWindow(test, PICKER);
        awaitView(test, node -> node instanceof TextView && text(node).contains(title), title);
        awaitView(test, node -> "filter-list".equals(node.getTag()) && node instanceof AdapterView, "filter list");
    }

    private static void openPcmPicker(Instrumentation test, MainActivity activity) {
        test.runOnMainSync(() -> activity.setDsfMode(false));
        clickActivityControl(test, activity, node -> PICKER.equals(description(node))
                || "PCM 滤波".equals(text(node)), PICKER);
        awaitView(test, node -> "filter-list".equals(node.getTag()) && node instanceof AdapterView, "PCM filter list");
    }

    private static void clickActivityControl(Instrumentation test, MainActivity activity, Predicate<View> rule, String label) {
        View control = activityControl(test, activity, rule, label);
        test.runOnMainSync(() -> control.requestRectangleOnScreen(new android.graphics.Rect(0, 0,
                control.getWidth(), control.getHeight()), true));
        test.waitForIdleSync();
        test.runOnMainSync(() -> {
            require(control.getGlobalVisibleRect(new android.graphics.Rect()), "control visible after scrolling: " + label);
            for (View candidate = control; candidate != null; candidate = candidate.getParent() instanceof View
                    ? (View) candidate.getParent() : null) {
                if (candidate.isClickable() && candidate.performClick()) return;
            }
            throw new AssertionError("control is not clickable: " + label);
        });
        test.waitForIdleSync();
    }

    private static View activityControl(Instrumentation test, MainActivity activity, Predicate<View> rule, String label) {
        AtomicReference<View> control = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            test.runOnMainSync(() -> control.set(scan(activity.getWindow().getDecorView(), rule.and(node -> node.getWidth() > 0))));
            if (control.get() != null) return control.get();
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("control on current activity: " + label);
    }

    private static int openSdm(Instrumentation test, MainActivity activity) {
        test.runOnMainSync(() -> activity.setDsfMode(true));
        openPicker(test, "SDM 滤波");
        AtomicReference<Integer> count = new AtomicReference<>(0);
        test.runOnMainSync(() -> count.set(((AdapterView<?>) search(node -> "filter-list".equals(node.getTag()))).getCount()));
        return count.get();
    }

    private static void setDsdStages(Instrumentation test, String stage) {
        clickWindow(test, "高级音频设置");
        clickWindow(test, "两段升频");
        clickWindow(test, stage);
    }

    private static void verifySdmStagePreview(Instrumentation test, MainActivity activity, StudioBank draft) {
        List<String> automatic = Arrays.asList(NativeDsp.supportedSdmPresetNamesForSource(44100, draft.dsdMultiple, 2, 0));
        String twoOnly = Arrays.stream(NativeDsp.supportedSdmPresetNamesForSource(44100, draft.dsdMultiple, 2, 2))
                .filter(name -> !automatic.contains(name)).findFirst().orElseThrow(AssertionError::new);
        clickWindow(test, "关闭");
        setDsdStages(test, "两级");
        openPicker(test, "SDM 滤波");
        candidate(test, twoOnly);
        clickWindow(test, "采用此滤波");
        StudioBank previous = activity.studioSettings(3);
        require(previous.effects.optInt("twoStage") == 2 && twoOnly.equals(StudioBank.dsdPreset(previous.effects)),
                "two-stage-only candidate selected");
        String alternative = automatic.get(0);
        setDsdStages(test, "自动");
        candidate(test, alternative);
        clickWindow(test, "关闭");
        require(previous.sameSettings(activity.studioSettings(3)), "closing compatible-filter preview retains both parameters");
        setDsdStages(test, "自动");
        candidate(test, alternative);
        clickWindow(test, "采用此滤波");
        StudioBank applied = activity.studioSettings(3);
        require(applied.effects.optInt("twoStage") == 0 && alternative.equals(StudioBank.dsdPreset(applied.effects)),
                "confirming compatible-filter preview saves both parameters together");
    }

    private static long selectCandidate(Instrumentation test, String name) {
        AtomicReference<Long> openedAt = new AtomicReference<>();
        setText(test, "搜索滤波器", name);
        test.runOnMainSync(() -> {
            AdapterView<?> list = (AdapterView<?>) search(node -> "filter-list".equals(node.getTag()));
            require(list != null && list.getCount() > 0, "filtered candidate");
            int row = 0;
            for (int i = 0; i < list.getCount(); i++) {
                if (name.equals(String.valueOf(list.getItemAtPosition(i)))) { row = i; break; }
            }
            openedAt.set(SystemClock.uptimeMillis());
            require(list.performItemClick(list.getChildAt(Math.max(0, row - list.getFirstVisiblePosition())), row,
                    list.getItemIdAtPosition(row)), "candidate detail opens");
        });
        return openedAt.get();
    }

    private static void candidate(Instrumentation test, String name) {
        selectCandidate(test, name);
        awaitView(test, node -> text(node).contains("相位") || description(node).contains("相位"), "candidate phase");
        awaitView(test, node -> description(node).contains("滤波参考图") || "filter-reference-curve".equals(node.getTag())
                        || node.getClass().getSimpleName().equals("Curve"), "candidate reference chart");
        awaitView(test, node -> text(node).equals("采用此滤波"), "explicit confirmation");
    }

    private static boolean hasList(Instrumentation test) {
        AtomicReference<Boolean> found = new AtomicReference<>(false);
        test.runOnMainSync(() -> found.set(search(node -> "filter-list".equals(node.getTag())) != null));
        return found.get();
    }

    private static void setText(Instrumentation test, String label, String value) {
        awaitView(test, node -> node instanceof EditText && description(node).equals(label), label);
        test.runOnMainSync(() -> ((EditText) search(node -> node instanceof EditText && description(node).equals(label))).setText(value));
        test.waitForIdleSync();
    }

    private static void clickWindow(Instrumentation test, String label) {
        Predicate<View> matches = node -> label.equals(text(node)) || label.equals(description(node));
        awaitView(test, matches, label);
        test.runOnMainSync(() -> {
            View node = search(matches);
            for (View clickable = node; clickable != null; clickable = clickable.getParent() instanceof View
                    ? (View) clickable.getParent() : null) {
                if (clickable.isClickable() && clickable.performClick()) return;
            }
            throw new AssertionError("visible control is not clickable: " + label);
        });
        test.waitForIdleSync();
    }

    private static void awaitView(Instrumentation test, Predicate<View> rule, String label) {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        AtomicReference<View> found = new AtomicReference<>();
        do {
            test.runOnMainSync(() -> found.set(search(rule)));
            if (found.get() != null) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("visible control: " + label);
    }

    private static View search(Predicate<View> rule) {
        List<View> windows = new ArrayList<>(WindowInspector.getGlobalWindowViews());
        for (int index = windows.size() - 1; index >= 0; index--) {
            View found = scan(windows.get(index), rule);
            if (found != null) return found;
        }
        return null;
    }

    private static View scan(View node, Predicate<View> rule) {
        if (!node.isShown()) return null;
        if (rule.test(node)) return node;
        if (node instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) node;
            for (int index = 0; index < group.getChildCount(); index++) {
                View found = scan(group.getChildAt(index), rule);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String description(View node) {
        CharSequence value = node.getContentDescription();
        return value == null ? "" : value.toString();
    }

    private static String text(View node) { return node instanceof TextView ? ((TextView) node).getText().toString() : ""; }

    private static String screenshotPair(Instrumentation test, Context target, MainActivity activity,
                                         boolean landscape, long openedAt) throws Exception {
        String id = "filter-detail-pair-" + (landscape ? "landscape-" : "portrait-") + UUID.randomUUID();
        Field pickerField = StudioScreen.class.getDeclaredField("filterPicker");
        pickerField.setAccessible(true);
        Field dialogField = FilterPicker.class.getDeclaredField("dialog");
        dialogField.setAccessible(true);
        android.app.Dialog dialog = (android.app.Dialog) dialogField.get(pickerField.get(field("studio").get(activity)));
        android.view.Window window = dialog.getWindow();
        require(window != null && dialog.isShowing(), "actual filter dialog window");
        int[] schedule = {300, 1200, 1700};
        int[] previous = null;
        StringBuilder result = new StringBuilder("MOBILE_FILTER_DETAIL_PAIR orientation=")
                .append(landscape ? "landscape" : "portrait");
        for (int deadline : schedule) {
            SystemClock.sleep(Math.max(0, openedAt + deadline - SystemClock.uptimeMillis()));
            long requested = SystemClock.uptimeMillis() - openedAt;
            Bitmap picture = copyWindow(test, window);
            try {
                int width = picture.getWidth(), height = picture.getHeight();
                int[] pixels = new int[width * height];
                picture.getPixels(pixels, 0, width, 0, 0, width, height);
                long changed = 0, error = 0, lum = 0;
                for (int i = 0; i < pixels.length; i++) {
                    int pixel = pixels[i];
                    lum += (54 * ((pixel >>> 16) & 255) + 183 * ((pixel >>> 8) & 255) + 19 * (pixel & 255));
                    if (previous != null && i < previous.length) {
                        int before = previous[i];
                        if (before != pixel) changed++;
                        for (int shift = 0; shift <= 16; shift += 8) {
                            error += Math.abs(((before >>> shift) & 255) - ((pixel >>> shift) & 255));
                        }
                    }
                }
                require(lum > 0, "filter dialog produced all-black pixels");
                String name = id + "-" + deadline + "ms.png";
                try (FileOutputStream output = new FileOutputStream(new File(target.getCacheDir(), name))) {
                    require(picture.compress(Bitmap.CompressFormat.PNG, 100, output), "write comparison PNG");
                }
                result.append(" cache/").append(name).append(" elapsed=").append(requested)
                        .append("ms ").append(width).append("x").append(height)
                        .append(" avgLuma=").append(lum / (256.0 * pixels.length));
                if (previous != null) result.append(" changed=").append(changed)
                        .append(" avgRgbDelta=").append(error / (3.0 * pixels.length));
                previous = pixels;
            } finally {
                picture.recycle();
            }
        }
        awaitView(test, node -> text(node).equals("采用此滤波"), "stable candidate details");
        awaitView(test, node -> description(node).equals("滤波参考图") && node.getWidth() > 0
                && node.getHeight() > 0 && node.getGlobalVisibleRect(new android.graphics.Rect()), "visible reference curve");
        awaitView(test, node -> text(node).contains("相位"), "readable phase description");
        result.append(" curveVisible=true phaseVisible=true");
        return result.toString();
    }

    static Bitmap copyWindow(Instrumentation test, android.view.Window window) throws Exception {
        AtomicReference<Bitmap> picture = new AtomicReference<>();
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger outcome = new java.util.concurrent.atomic.AtomicInteger(-1);
        test.runOnMainSync(() -> {
            View decor = window.getDecorView();
            Bitmap rendered = Bitmap.createBitmap(decor.getWidth(), decor.getHeight(), Bitmap.Config.ARGB_8888);
            picture.set(rendered);
            android.view.PixelCopy.request(window, rendered, status -> {
                outcome.set(status);
                ready.countDown();
            }, new android.os.Handler(android.os.Looper.getMainLooper()));
        });
        if (ready.await(4, java.util.concurrent.TimeUnit.SECONDS) && outcome.get() == android.view.PixelCopy.SUCCESS)
            return picture.get();
        throw new AssertionError("cannot capture the shown filter window: " + outcome.get());
    }

    private static void screenshot(Instrumentation test, Context target, String name) throws Exception {
        test.waitForIdleSync();
        SystemClock.sleep(300);
        Bitmap picture = test.getUiAutomation().takeScreenshot();
        require(picture != null, "real device screenshot");
        try (FileOutputStream output = new FileOutputStream(new File(target.getFilesDir(), name))) {
            require(picture.compress(Bitmap.CompressFormat.PNG, 100, output), "write screenshot");
        } finally {
            picture.recycle();
        }
    }

    private static void require(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}

