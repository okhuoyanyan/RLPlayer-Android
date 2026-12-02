package org.rlplayer.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.Locale;

/** Exercises the real launcher in both orientations without changing system rotation settings. */
final class VisualReview {
    private final Instrumentation driver;
    private Activity activity;

    VisualReview(Instrumentation driver) {
        this.driver = driver;
    }

    void run() {
        Bundle result = new Bundle();
        int original = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        try {
            Intent launcher = driver.getTargetContext().getPackageManager()
                    .getLaunchIntentForPackage(driver.getTargetContext().getPackageName());
            if (launcher == null) throw new AssertionError("找不到真实启动入口");
            activity = driver.startActivitySync(launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            driver.runOnMainSync(() -> activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
            original = activity.getRequestedOrientation();
            if (!orient(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)) {
                throw new AssertionError("开发机没有进入横屏");
            }
            review("landscape", result);
            if (!orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)) {
                throw new AssertionError("请在已唤醒、可由应用旋转的主屏上验收竖屏");
            }
            result.putString("portraitSurface", "physical");
            review("portrait", result);
            result.putString("stream", "PASS: portrait and landscape retain navigation position and chrome colors"
                    + "\nportrait surface: " + result.getString("portraitSurface")
                    + "\nportrait: " + result.getString("portrait")
                    + "\nlandscape: " + result.getString("landscape") + "\n");
        } catch (Throwable failure) {
            result.putString("error", android.util.Log.getStackTraceString(failure));
        } finally {
            int restore = original;
            if (activity != null) {
                driver.runOnMainSync(() -> {
                    activity.setRequestedOrientation(restore);
                    activity.finish();
                });
            }
        }
        driver.finish(result.containsKey("error") ? Activity.RESULT_CANCELED : Activity.RESULT_OK, result);
    }

    private boolean orient(int request, int expected) {
        driver.runOnMainSync(() -> activity.setRequestedOrientation(request));
        long deadline = SystemClock.elapsedRealtime() + 6500;
        while (activity.getResources().getConfiguration().orientation != expected
                && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
        return activity.getResources().getConfiguration().orientation == expected;
    }

    private void review(String name, Bundle result) throws Exception {
        driver.waitForIdleSync();
        SystemClock.sleep(350);
        Snapshot listening = visit("聆听", name + "-listening");
        Snapshot studio = visit("音乐台", name + "-studio");
        if (!listening.navigation.equals(studio.navigation)
                || !Arrays.equals(listening.colors, studio.colors)) {
            throw new AssertionError("切换模式移动了导航或改变了公共区域的颜色：" + name
                    + " " + listening + " / " + studio);
        }
        result.putString(name, studio.toString());
    }

    private Snapshot visit(String tab, String name) throws Exception {
        driver.runOnMainSync(() -> {
            View button = find(activity.getWindow().getDecorView(), tab);
            if (button == null || !button.performClick()) throw new AssertionError("无法打开：" + tab);
        });
        driver.waitForIdleSync();
        SystemClock.sleep(390);
        Rect[] areas = new Rect[3];
        driver.runOnMainSync(() -> {
            ViewGroup host = activity.findViewById(android.R.id.content);
            ViewGroup root = (ViewGroup) host.getChildAt(0);
            ViewGroup frame = (ViewGroup) root.getChildAt(root.getChildCount() - 1);
            View nav = find(root, "音乐台");
            if (nav == null || frame.getChildCount() < 3) throw new AssertionError("未找到公共播放控件");
            areas[0] = visible(frame.getChildAt(0));
            areas[1] = visible(frame.getChildAt(2));
            areas[2] = visible(nav);
        });
        Bitmap pixels = driver.getUiAutomation().takeScreenshot();
        if (pixels == null) throw new AssertionError("无法截取真实界面");
        try {
            File target = new File(driver.getTargetContext().getCacheDir(), "review-" + name + ".png");
            try (FileOutputStream out = new FileOutputStream(target)) {
                if (!pixels.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new AssertionError("无法保存截图");
            }
            int[] colors = new int[3];
            for (int i = 0; i < areas.length; i++) {
                Rect area = areas[i];
                // All three shared surfaces have a blank strip inside their leading/top edge.
                colors[i] = pixels.getPixel(area.left + 2, area.top + 2);
            }
            if (colors[0] == colors[1]) throw new AssertionError("未读到独立的导航与播放条，请检查开发机屏幕状态");
            return new Snapshot(areas[2], colors);
        } finally {
            pixels.recycle();
        }
    }

    private static Rect visible(View view) {
        Rect area = new Rect();
        if (!view.getGlobalVisibleRect(area)) throw new AssertionError("控件不可见");
        return area;
    }

    private static View find(View view, String action) {
        if (action.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())
                && view.isClickable() && view.isShown()) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), action);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static final class Snapshot {
        final Rect navigation;
        final int[] colors;
        Snapshot(Rect navigation, int[] colors) {
            this.navigation = navigation;
            this.colors = colors;
        }
        @Override public String toString() {
            return String.format(Locale.ROOT, "%s  header=#%06X  mini=#%06X  nav=#%06X",
                    navigation.toShortString(), colors[0] & 0xffffff,
                    colors[1] & 0xffffff, colors[2] & 0xffffff);
        }
    }
}
