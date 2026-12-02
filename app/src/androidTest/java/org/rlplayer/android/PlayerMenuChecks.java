package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.KeyEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

final class PlayerMenuChecks {
    static String run(Instrumentation test, Bundle args) throws Exception {
        return new PlayerMenuChecks(test, args).run();
    }

    private final Instrumentation test;
    private final Context target;
    private final String prefix;
    private final StringBuilder report = new StringBuilder();
    private MainActivity activity;
    private int effectiveScrolls;

    private PlayerMenuChecks(Instrumentation test, Bundle args) {
        this.test = test; target = test.getTargetContext();
        String requested = args == null ? "" : args.getString("menu_capture_prefix", "");
        String filename = requested.replaceAll("[^a-zA-Z0-9_-]", "");
        prefix = filename.length() < 3 ? "player-menu" : filename.substring(0, Math.min(24, filename.length()));
    }

    private String run() throws Exception {
        SharedPreferences prefs = target.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        Map<String, ?> before = prefs.getAll();
        List<String> playlists = playlists();
        List<String> resources = libraryResources();
        require(ListeningMode.current(target) != ListeningMode.REMOTE, "请先回到本机聆听模式");
        activity = (MainActivity) test.startActivitySync(new Intent(target, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        int originalOrientation = activity.getRequestedOrientation();
        try {
            orient(true);
            tab(MainActivity.LISTEN);
            require(onMain(() -> activity.getWindow().getDecorView()
                    .findViewWithTag("navigation-" + MainActivity.DEVICES) == null), "设备已移出底部导航");
            mainAction(UiStrings.t("设置"));
            option(UiStrings.t("输出与设备"));
            mainAction("外接 USB DAC");
            String deviceAnchor = awaitAny("USB 独占", "Android 系统输出", "外接 USB DAC");
            capture("dac-landscape", true, deviceAnchor);
            closeMenu();
            closeMenu();
            closeMenu();

            tab(MainActivity.STUDIO);
            boolean restoredBypass = false;
            if (onMain(() -> activity.studioModeActive() && activity.studioSettings(activity.bank()).bypass)) {
                restoredBypass = true;
                mainAction("PCM 升频");
            }
            try {
                boolean dsd = onMain(activity::dsfMode);
                String dither = dsd ? "调制器抖动" : "抖动";
                mainAction(dither);
                String ditherAnchor = dsd ? awaitAny("关闭", "自动") : awaitAny("TPDF");
                capture("dither-landscape", true, ditherAnchor);
                closeMenu();

                mainAction("均衡器");
                require(has("参数均衡器（PEQ）") && has("导入耳机 EQ") && has("导入 PEQ"), "均衡器三条入口可用");
                capture("eq-menu-landscape", true, "导入耳机 EQ");
                option("参数均衡器（PEQ）");
                String eqAnchor = awaitAny("前级增益", "添加滤波段", "参数均衡器");
                capture("peq-landscape", true, eqAnchor);
                closeMenu();

                orient(false);
                mainAction("均衡器");
                capture("eq-menu-portrait", false, "导入耳机 EQ");
                Instrumentation.ActivityMonitor picker = interceptDocumentPicker(test);
                try {
                    option("导入 PEQ");
                    waitFor(() -> picker.getHits() == 1, "导入 PEQ 打开文件选择，测试取消");
                } finally { test.removeMonitor(picker); }
                mainAction("均衡器");
                option("导入耳机 EQ");
                awaitAny("OPRA 耳机数据库");
                waitFor(() -> findList(root()) != null && !lastVisible(findList(root())).isEmpty(), "耳机库实际读取型号");
                int headphoneSteps = scrollToEnd();
                capture("headphones-list-end", false, "OPRA 耳机数据库");
                closeMenu();
                if (restoredBypass) {
                    UxRegressionChecks.restorePrefs(prefs, before);
                    onMain(() -> {
                        activity.refreshStudio();
                        return null;
                    });
                }

                tab(MainActivity.LIBRARY);
                mainAction("歌单");
                mainAction("新建歌单");
                option("保存");
                awaitAny("请输入歌单名称");
                capture("playlist-empty-portrait", false, "请输入歌单名称");
                require(playlists.equals(playlists()), "空值没有新建歌单");
                option("取消");

                mainAction("管理曲库");
                option("添加音乐文件");
                option("浏览已授权目录");
                checkAuthorizedDirectory();
                closeMenu();
                require(effectiveScrolls > 0, "至少一张实际长列表发生滚动并到达末端");
                require(playlists.equals(playlists()) && before.equals(prefs.getAll()) && resources.equals(libraryResources()),
                        "菜单浏览和取消未改动用户偏好、曲库、目录授权或歌单");
                return "PLAYER_MENU_PASS device read-only, studio dither, three EQ entries, empty playlist, existing SAF directory and list end"
                        + " headphoneScrollSteps=" + headphoneSteps + report;
            } finally {
                if (restoredBypass) UxRegressionChecks.restorePrefs(prefs, before);
            }
        } finally {
            test.runOnMainSync(() -> { activity.setRequestedOrientation(originalOrientation); activity.finish(); });
            test.waitForIdleSync();
        }
    }

    private void checkAuthorizedDirectory() throws Exception {
        Uri targetUri = null;
        for (Uri wav : TfReadChecks.authorizedWaves(target)) {
            if (DocumentsContract.isTreeUri(wav)) { targetUri = wav; break; }
        }
        require(targetUri != null, "真机现有授权 TF 目录有 WAV");
        String folderId = DocumentsContract.getTreeDocumentId(targetUri);
        String docId = DocumentsContract.getDocumentId(targetUri);
        int terminal = docId.lastIndexOf('/');
        String parent = terminal < 0 ? folderId : docId.substring(0, terminal);
        String rootName = documentName(DocumentsContract.buildDocumentUriUsingTree(targetUri, folderId));
        option(rootName);
        String prefix = folderId.endsWith(":") ? folderId : folderId + "/";
        require(parent.equals(folderId) || parent.startsWith(prefix), "目标文件在当前授权树内");
        String path = parent.equals(folderId) ? "" : parent.substring(prefix.length());
        String current = folderId;
        for (String part : path.split("/")) {
            if (part.isEmpty()) continue;
            current += (current.endsWith(":") ? "" : "/") + part;
            option(documentName(DocumentsContract.buildDocumentUriUsingTree(targetUri, current)));
        }
        String name = documentName(targetUri);
        waitFor(() -> findList(root()) != null, "目录真正返回可见音频行");
        AccessibilityNodeInfo file = find(root(), name, true);
        if (file == null) {
            for (int i = 0; i < 80 && file == null; i++) {
                if (!stepList(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break;
                file = find(root(), name, true);
            }
        }
        require(file != null, "已授权目录显示真实文件 " + name);
        capture("authorized-directory-portrait", false, "上一级");
        int steps = scrollToEnd();
        capture("authorized-directory-end", false, "上一级");
        report.append("\nPLAYER_MENU_DIRECTORY lastScrollSteps=").append(steps);
    }

    private String documentName(Uri uri) {
        try (android.database.Cursor row = target.getContentResolver().query(uri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) return row.getString(0);
        }
        return TfReadChecks.documentName(uri);
    }

    private int scrollToEnd() throws Exception {
        AccessibilityNodeInfo list = findList(root());
        require(list != null, "存在真实可滚动列表");
        int steps = 0;
        String oldLast = lastVisible(list);
        for (; steps < 80 && stepList(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); steps++) {}
        require(steps < 80, "有界滚动到列表末端");
        list = findList(root());
        require(list != null, "末端列表仍在同一窗口");
        String last = lastVisible(list);
        require(!last.isEmpty(), "列表末端有关联真实行");
        if (steps > 0) require(!last.equals(oldLast), "滚动真实改变末行");
        effectiveScrolls += steps;
        return steps;
    }

    private boolean stepList(int action) {
        AccessibilityNodeInfo list = findList(root());
        if (list == null || !list.performAction(action)) return false;
        SystemClock.sleep(220);
        return true;
    }

    private static String lastVisible(AccessibilityNodeInfo list) {
        for (int i = list.getChildCount() - 1; i >= 0; i--) {
            AccessibilityNodeInfo child = list.getChild(i);
            if (child == null || !child.isVisibleToUser()) continue;
            String text = firstLabel(child);
            if (!text.isEmpty()) return text;
        }
        return "";
    }

    private static String firstLabel(AccessibilityNodeInfo node) {
        if (node == null) return "";
        if (node.getText() != null && node.getText().length() > 0) return node.getText().toString();
        if (node.getContentDescription() != null && node.getContentDescription().length() > 0)
            return node.getContentDescription().toString();
        for (int i = 0; i < node.getChildCount(); i++) {
            String found = firstLabel(node.getChild(i));
            if (!found.isEmpty()) return found;
        }
        return "";
    }

    private String awaitAny(String... names) throws Exception {
        AtomicReference<String> name = new AtomicReference<>("");
        waitFor(() -> {
            for (String text : names) if (has(text) || ExperienceUiChecks.contains(test, text)) { name.set(text); return true; }
            return false;
        }, "菜单内容 " + java.util.Arrays.toString(names));
        return name.get();
    }

    private boolean has(String label) { return ExperienceUiChecks.has(test, label); }
    private void option(String label) throws Exception { ExperienceUiChecks.selectSheetOption(test, label); }
    private void closeMenu() { test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); test.waitForIdleSync(); }

    private void tab(int tab) throws Exception {
        require(onMain(() -> {
            View icon = activity.getWindow().getDecorView().findViewWithTag("navigation-" + tab);
            return icon != null && icon.performClick();
        }), "真实导航 " + tab);
        test.waitForIdleSync();
    }

    private void mainAction(String label) throws Exception {
        waitFor(() -> onMain(() -> ExperienceUiChecks.clickMain(activity, label)), "真实主页面入口 " + label);
    }

    private void orient(boolean wide) throws Exception {
        test.runOnMainSync(() -> activity.setRequestedOrientation(wide
                ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT));
        waitFor(() -> onMain(() -> activity.getResources().getConfiguration().orientation
                == (wide ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT)), "完成屏幕旋转");
        test.waitForIdleSync();
    }

    private void capture(String name, boolean wide, String anchor) throws Exception {
        try { test.getUiAutomation().waitForIdle(240, 1800); } catch (java.util.concurrent.TimeoutException ignored) {}
        SystemClock.sleep(400);
        long deadline = SystemClock.elapsedRealtime() + 10000;
        int stable = 0;
        Integer previous = null;
        while (SystemClock.elapsedRealtime() < deadline) {
            AccessibilityNodeInfo visible = find(root(), anchor, true);
            Bitmap shot = visible == null ? null : test.getUiAutomation().takeScreenshot();
            if (shot != null) try {
                Rect bounds = new Rect();
                visible.getBoundsInScreen(bounds);
                if ((shot.getWidth() > shot.getHeight()) == wide && bounds.left >= 0 && bounds.top >= 0
                        && bounds.right <= shot.getWidth() && bounds.bottom <= shot.getHeight() && !bounds.isEmpty()) {
                    int color = shot.getPixel(bounds.left, bounds.centerY());
                    int hash = java.util.Objects.hash(shot.getWidth(), shot.getHeight(), bounds, color);
                    stable = previous != null && previous == hash ? stable + 1 : 1; previous = hash;
                    if (stable >= 3) {
                        File path = File.createTempFile(prefix + "-" + name + "-", ".png", target.getCacheDir());
                        try (FileOutputStream out = new FileOutputStream(path)) {
                            require(shot.compress(Bitmap.CompressFormat.PNG, 100, out), "实际设备像素写入");
                        }
                        String line = "\nMENU_" + name.toUpperCase(Locale.ROOT).replace('-', '_') + "=" + path.getAbsolutePath();
                        report.append(line);
                        Bundle status = new Bundle(); status.putString("stream", line + "\n"); test.sendStatus(0, status);
                        return;
                    }
                }
            } finally { shot.recycle(); }
            SystemClock.sleep(150);
        }
        throw new AssertionError("菜单原屏截图不稳定 " + name);
    }

    private AccessibilityNodeInfo root() { return test.getUiAutomation().getRootInActiveWindow(); }

    private static AccessibilityNodeInfo findList(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if ("android.widget.ListView".contentEquals(node.getClassName())) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo result = findList(node.getChild(i));
            if (result != null) return result;
        }
        return null;
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, String label, boolean partial) {
        if (node == null) return null;
        CharSequence text = node.getText(), desc = node.getContentDescription();
        if (node.isVisibleToUser() && (matches(text, label, partial) || matches(desc, label, partial))) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo result = find(node.getChild(i), label, partial);
            if (result != null) return result;
        }
        return null;
    }

    private static boolean matches(CharSequence value, String label, boolean partial) {
        return value != null && (partial ? value.toString().contains(label) : label.contentEquals(value));
    }

    private List<String> playlists() {
        List<String> result = new ArrayList<>();
        for (MusicLibrary.Playlist item : MusicLibrary.get(target).playlists()) result.add(item.id + ":" + item.name);
        return result;
    }

    static Instrumentation.ActivityMonitor interceptDocumentPicker(Instrumentation test)
            throws android.content.IntentFilter.MalformedMimeTypeException {
        android.content.IntentFilter filter = new android.content.IntentFilter(Intent.ACTION_OPEN_DOCUMENT);
        filter.addCategory(Intent.CATEGORY_OPENABLE);
        filter.addDataType("*/*");
        return test.addMonitor(filter, new Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null), true);
    }

    private List<String> libraryResources() {
        List<String> result = new ArrayList<>();
        for (MusicLibrary.Track item : MusicLibrary.get(target).tracks()) result.add("track:" + item.id + ":" + item.uri);
        for (android.content.UriPermission grant : target.getContentResolver().getPersistedUriPermissions())
            result.add("grant:" + grant.getUri() + ":" + grant.isReadPermission() + ":" + grant.isWritePermission());
        java.util.Collections.sort(result);
        return result;
    }

    private <T> T onMain(Callable<T> call) throws Exception {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Exception> error = new AtomicReference<>();
        test.runOnMainSync(() -> { try { value.set(call.call()); } catch (Exception failure) { error.set(failure); } });
        if (error.get() != null) throw error.get();
        return value.get();
    }

    private static void waitFor(Callable<Boolean> condition, String step) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 11500;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.call()) return;
            SystemClock.sleep(90);
        }
        throw new AssertionError(step);
    }

    private static void require(boolean assertion, String step) { if (!assertion) throw new AssertionError(step); }
}
