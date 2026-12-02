package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;

final class SettingsNavigationChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        if (ListeningMode.current(context) == ListeningMode.REMOTE)
            return "SETTINGS_NAV_SKIPPED remote session preserved";
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        int orientation = activity.getRequestedOrientation();
        try {
            SignalChainChecks.orient(test, activity, false);
            StudioListenChecks.press(test, activity, UiStrings.t("设置"));
            await(test, "聆听模式", "输出与设备");
            require(top(visible(test, "聆听模式")) < top(visible(test, "输出与设备")), "聆听模式为首项");
            require(visible(test, "播放时联网补全封面") == null, "不再显示封面补全开关");

            menu(test, "聆听模式");
            await(test, "音乐台模式", "返回");
            systemBack(test);
            await(test, "聆听模式", "输出与设备", "关闭");

            menu(test, "显示语言");
            await(test, "跟随系统", "返回");
            boolean rtl = activity.getResources().getConfiguration().getLayoutDirection() == android.view.View.LAYOUT_DIRECTION_RTL;
            int arrow = left(visible(test, "返回")), title = left(visible(test, "显示语言"));
            require(rtl ? arrow > title : arrow < title, "设置子页返回箭头在标题起始侧");
            menu(test, "返回");
            await(test, "聆听模式", "输出与设备");
            menu(test, "主题");
            await(test, "使用深色外观", "返回");
            systemBack(test);
            await(test, "聆听模式", "输出与设备");
            menu(test, "曲间衔接");
            await(test, "曲间衔接", "返回");
            systemBack(test);
            await(test, "聆听模式", "输出与设备");

            menu(test, "管理本机音乐库");
            await(test, "管理曲库", "返回");
            menu(test, "已添加的网络目录");
            await(test, "已添加的网络目录", "返回");
            systemBack(test);
            await(test, "管理曲库", "返回");
            menu(test, "返回");
            await(test, "聆听模式", "输出与设备");

            menu(test, "输出与设备");
            await(test, "输出切换与硬件规格", "返回");
            StudioListenChecks.press(test, activity, UiStrings.t("系统音频输出"));
            await(test, "Android 系统输出", "返回");
            menu(test, "返回");
            await(test, "输出切换与硬件规格", "返回");

            StudioListenChecks.press(test, activity, UiStrings.t("有损音频解码精度"));
            await(test, "全局默认策略", "优先 32 位浮点", "按输出类型单独覆盖", "返回");
            menu(test, "内置扬声器");
            await(test, "内置扬声器", "跟随全局默认", "优先 32 位浮点", "返回");
            systemBack(test);
            await(test, "全局默认策略", "优先 32 位浮点", "返回");
            menu(test, "返回");
            await(test, "输出切换与硬件规格", "返回");

            StudioListenChecks.press(test, activity, UiStrings.t("系统播放诊断"));
            await(test, "系统播放诊断", "返回");
            awaitOne(test, "实测播放速度", "播放已暂停", "等待本机播放", "等待共享音轨读数", "已选择 USB 独占", "正在投放");
            systemBack(test);
            await(test, "输出切换与硬件规格", "返回");
            StudioListenChecks.press(test, activity, UiStrings.t("外接 USB DAC"));
            await(test, "返回");
            menu(test, "返回");
            await(test, "输出切换与硬件规格", "返回");
            StudioListenChecks.press(test, activity, UiStrings.t("RLNet · 遥控电脑"));
            await(test, "连接电脑播放器", "重新扫描", "找不到电脑？按地址连接", "返回");
            menu(test, "找不到电脑？按地址连接");
            await(test, "电脑地址", "连接", "返回");
            systemBack(test);
            await(test, "输出切换与硬件规格", "返回");
            StudioListenChecks.press(test, activity, UiStrings.t("返回"));
            await(test, "聆听模式", "输出与设备", "关闭");
            menu(test, "关闭");
            await(test, "设置");
            require(visible(test, "主题") == null, "根设置关闭后回到原页面");
            StudioListenChecks.press(test, activity, UiStrings.t("设置"));
            await(test, "聆听模式", "关闭");
            systemBack(test);
            await(test, "设置");
            test.runOnMainSync(activity::openRemote);
            await(test, "连接电脑播放器", "关闭");
            require(visible(test, "返回") == null, "设置外的独立连接对话框仍使用关闭");
            systemBack(test);
            await(test, "设置");
            boolean studioEntry = ListeningMode.current(context) != ListeningMode.CUSTOM;
            if (studioEntry) {
                RemoteModeUiChecks.navigate(test, activity, MainActivity.STUDIO);
                StudioListenChecks.press(test, activity, UiStrings.t("选择聆听模式"));
                await(test, "音乐台模式", "关闭");
                menu(test, "遥控模式");
                await(test, "连接电脑播放器", "重新扫描", "返回");
                systemBack(test);
                await(test, "音乐台模式", "关闭");
                systemBack(test);
                await(test, "选择聆听模式");
                require(visible(test, "输出与设备") == null && visible(test, "关闭") == null, "从音乐台取消只回音乐台");
            }
            return "SETTINGS_NAV_PASS first=listening modeBack=button+system devicesBack=root decodingDepth=2 "
                    + "libraryDepth=3 language=true theme=true transitions=true usbUnavailableBack=true independentDialog=true"
                    + " studioChooserBack=" + (studioEntry ? "verified" : "alreadyActive");
        } finally {
            test.runOnMainSync(() -> {
                activity.setRequestedOrientation(orientation);
                activity.finish();
            });
            test.waitForIdleSync();
        }
    }

    private static void menu(Instrumentation test, String key) {
        String label = UiStrings.t(key);
        long deadline = SystemClock.uptimeMillis() + 6000;
        do {
            AccessibilityNodeInfo row = option(test.getUiAutomation().getRootInActiveWindow(), label);
            if (row != null) {
                Rect bounds = new Rect();
                row.getBoundsInScreen(bounds);
                if (!bounds.isEmpty()) {
                    long now = SystemClock.uptimeMillis();
                    MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, bounds.centerX(), bounds.centerY(), 0);
                    MotionEvent up = MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, bounds.centerX(), bounds.centerY(), 0);
                    try {
                        test.sendPointerSync(down);
                        test.sendPointerSync(up);
                    } finally {
                        down.recycle();
                        up.recycle();
                    }
                    return;
                }
            }
            SystemClock.sleep(60);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("未看到可点击的设置选项 " + label + "，" + snapshot(test));
    }

    private static AccessibilityNodeInfo option(AccessibilityNodeInfo node, String label) {
        if (node == null) return null;
        if (matches(node, label)) {
            for (AccessibilityNodeInfo parent = node; parent != null; parent = parent.getParent()) {
                if (parent.isVisibleToUser() && parent.isEnabled() && parent.isClickable()) return parent;
            }
        }
        for (int index = 0; index < node.getChildCount(); index++) {
            AccessibilityNodeInfo result = option(node.getChild(index), label);
            if (result != null) return result;
        }
        return null;
    }

    private static void systemBack(Instrumentation test) {
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        test.waitForIdleSync();
    }

    private static void await(Instrumentation test, String... keys) {
        long deadline = SystemClock.uptimeMillis() + 6000;
        do {
            boolean found = true;
            for (String key : keys) found &= visible(test, key) != null;
            if (found) return;
            SystemClock.sleep(60);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("未看到设置菜单项 " + java.util.Arrays.toString(keys) + "，" + snapshot(test));
    }

    private static void awaitOne(Instrumentation test, String... keys) {
        long deadline = SystemClock.uptimeMillis() + 6000;
        do {
            for (String key : keys) if (visible(test, key) != null) return;
            SystemClock.sleep(60);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("未看到任一可用诊断状态 " + java.util.Arrays.toString(keys) + "，" + snapshot(test));
    }

    private static AccessibilityNodeInfo visible(Instrumentation test, String key) {
        return find(test.getUiAutomation().getRootInActiveWindow(), UiStrings.t(key));
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo root, String label) {
        if (root == null) return null;
        if (matches(root, label)) return root;
        for (int index = 0; index < root.getChildCount(); index++) {
            AccessibilityNodeInfo found = find(root.getChild(index), label);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean matches(AccessibilityNodeInfo node, String label) {
        return node.isVisibleToUser() && (label.equals(String.valueOf(node.getText()))
                || label.equals(String.valueOf(node.getContentDescription())));
    }

    private static String snapshot(Instrumentation test) {
        AccessibilityNodeInfo root = test.getUiAutomation().getRootInActiveWindow();
        java.util.Set<String> labels = new java.util.LinkedHashSet<>();
        labels(root, labels);
        return "活动窗口=" + (root == null ? "" : root.getPackageName()) + " 可见文字=" + labels;
    }

    private static void labels(AccessibilityNodeInfo node, java.util.Set<String> labels) {
        if (node == null || labels.size() >= 40) return;
        if (node.isVisibleToUser()) {
            if (node.getText() != null && node.getText().length() > 0) labels.add(node.getText().toString());
            if (node.getContentDescription() != null && node.getContentDescription().length() > 0)
                labels.add(node.getContentDescription().toString());
        }
        for (int index = 0; index < node.getChildCount(); index++) labels(node.getChild(index), labels);
    }

    private static int top(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        return bounds.top;
    }

    private static int left(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        return bounds.left;
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
