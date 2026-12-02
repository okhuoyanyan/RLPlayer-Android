package org.rlplayer.android;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class EqEditorChecks {
    static String run(Instrumentation test, Bundle args) throws Exception {
        if (args != null && "1".equals(args.getString("eq_preview_playback"))) return EqPreviewPlaybackChecks.run(test);
        verifyCurves();
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(test.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        AtomicReference<Dialog> dialog = new AtomicReference<>();
        AtomicReference<JSONObject> saved = new AtomicReference<>(), preview = new AtomicReference<>();
        AtomicInteger restored = new AtomicInteger(), imports = new AtomicInteger();
        try {
            String target = args == null ? "" : args.getString("eq_editor_orientation", "");
            if (target.equals("portrait") || target.equals("landscape")) {
                boolean landscape = target.equals("landscape");
                test.runOnMainSync(() -> activity.setRequestedOrientation(landscape
                        ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT));
                long until = SystemClock.elapsedRealtime() + 4000;
                int wanted = landscape ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
                while (activity.getResources().getConfiguration().orientation != wanted) {
                    require(SystemClock.elapsedRealtime() < until, "device orientation " + target);
                    SystemClock.sleep(70);
                }
            }
            JSONObject effects = settings();
            test.runOnMainSync(() -> dialog.set(EqEditorDialog.show(activity, activity.ui(), effects, false,
                    "B 组", 44100, saved::set, preview::set, restored::incrementAndGet, imports::incrementAndGet)));
            test.waitForIdleSync();
            require(dialog.get() != null && dialog.get().isShowing(), "real EQ editor visible");
            View surface = dialog.get().findViewById(android.R.id.content);
            EqResponseView response = view(surface, EqResponseView.class);
            require(response != null && response.getWidth() > 0, "visible frequency chart");
            if ("1".equals(args == null ? "" : args.getString("eq_editor_visual"))) {
                Bitmap shot = captureStableChart(test, dialog.get(), response,
                        new PlayerUi(activity, true, activity.ui().lightTheme).field);
                String name = "eq-editor-" + (activity.getResources().getConfiguration().orientation
                        == Configuration.ORIENTATION_LANDSCAPE ? "landscape" : "portrait") + ".png";
                File image = new File(test.getTargetContext().getFilesDir(), name);
                try (FileOutputStream output = new FileOutputStream(image)) {
                    require(shot.compress(Bitmap.CompressFormat.PNG, 100, output), "write device screenshot");
                } finally {
                    shot.recycle();
                }
                return "EQ_EDITOR_SCREENSHOT files/" + name + " curve=RBJ checked";
            }

            test.runOnMainSync(() -> {
                dragFirstBand(response, activity.ui());
                click(surface, "添加滤波段");
                edit(surface, "频率 Hz").setText("1620");
                edit(surface, "增益 dB").setText("4.5");
                edit(surface, "Q 值").setText("1.7");
                click(surface, "滤波类型 低架");
                click(surface, "停用此段");
                click(surface, "原采样率 PCM 试听");
            });
            JSONObject changed = preview.get();
            require(changed != null && saved.get() == null, "audition edits remain temporary");
            JSONArray bands = changed.getJSONArray("eq");
            JSONObject drag = bands.getJSONObject(0), newBand = bands.getJSONObject(5);
            require(bands.length() == 6 && Math.abs(drag.getDouble("hz") - 80) < 3 && Math.abs(drag.getDouble("db") + 3) < .4,
                    "graph drag reached the real draft");
            require(!newBand.getBoolean("enabled") && newBand.getString("type").equals("LS")
                            && newBand.getDouble("hz") == 1620 && newBand.getDouble("db") == 4.5
                            && newBand.getDouble("q") == 1.7 && changed.getInt("outputBits") == 24
                            && changed.getDouble("eqPreampDb") == -4.5,
                    "selected band inputs, type, bypass, preamp and other effects persisted in draft");
            test.runOnMainSync(() -> click(surface, "取消"));
            test.waitForIdleSync();
            require(saved.get() == null && restored.get() == 1 && effects.getJSONArray("eq").length() == 5,
                    "cancel ended audition without saving or mutating existing A-D data");

            test.runOnMainSync(() -> dialog.set(EqEditorDialog.show(activity, activity.ui(), effects, false,
                    "B 组", 44100, saved::set, null, null, imports::incrementAndGet)));
            test.waitForIdleSync();
            View reopened = dialog.get().findViewById(android.R.id.content);
            test.runOnMainSync(() -> {
                click(reopened, "移除此段");
                click(reopened, "保存到 B 组");
            });
            require(saved.get() != null && saved.get().getJSONArray("eq").length() == 4,
                    "save returns selected A-D draft with a removed band");
            test.runOnMainSync(() -> dialog.set(EqEditorDialog.show(activity, activity.ui(), effects, true,
                    "B 组", 44100, saved::set, null, null, imports::incrementAndGet)));
            test.waitForIdleSync();
            View headphone = dialog.get().findViewById(android.R.id.content);
            test.runOnMainSync(() -> click(headphone, "导入预设"));
            require(imports.get() == 1, "headphone preset uses the existing import callback");
            return "EQ_EDITOR curve=RBJ nodeDrag=true bandControls=true auditionRestore=true saveCancel=true headphoneImport=true";
        } finally {
            test.runOnMainSync(() -> {
                if (dialog.get() != null) dialog.get().dismiss();
                activity.finish();
            });
        }
    }

    private static Bitmap captureStableChart(Instrumentation test, Dialog dialog, EqResponseView graph, int fieldColor) {
        AtomicInteger preDraws = new AtomicInteger();
        View decor = dialog.getWindow().getDecorView();
        android.view.ViewTreeObserver.OnPreDrawListener probe = () -> {
            if (decor.hasWindowFocus() && graph.isShown() && graph.getWidth() > 100 && graph.getHeight() > 100) {
                preDraws.incrementAndGet();
            }
            return true;
        };
        test.runOnMainSync(() -> decor.getViewTreeObserver().addOnPreDrawListener(probe));
        try {
            for (int attempt = 0; attempt < 5; attempt++) {
                preDraws.set(0);
                long deadline = SystemClock.elapsedRealtime() + 3500;
                Rect region = new Rect();
                AtomicReference<Boolean> visible = new AtomicReference<>(false);
                do {
                    test.runOnMainSync(() -> {
                        boolean laidOut = decor.hasWindowFocus() && graph.isShown() && screenBounds(graph, region)
                                && region.width() > 100 && region.height() > 100;
                        visible.set(laidOut);
                        if (laidOut) graph.invalidate();
                    });
                    if (visible.get() && preDraws.get() >= 2) break;
                    SystemClock.sleep(65);
                } while (SystemClock.elapsedRealtime() < deadline);
                if (!visible.get() || preDraws.get() < 2) continue;
                SystemClock.sleep(350);
                test.waitForIdleSync();
                Rect stable = new Rect();
                test.runOnMainSync(() -> visible.set(decor.hasWindowFocus() && graph.isShown()
                        && screenBounds(graph, stable) && region.equals(stable)));
                if (!visible.get()) continue;
                Bitmap candidate = test.getUiAutomation().takeScreenshot();
                if (candidate == null) continue;
                if (includesChart(candidate, stable, fieldColor)) return candidate;
                candidate.recycle();
            }
            throw new AssertionError("no stable PEQ screenshot with a focused dialog and verified graph colors");
        } finally {
            test.runOnMainSync(() -> {
                android.view.ViewTreeObserver observer = decor.getViewTreeObserver();
                if (observer.isAlive()) observer.removeOnPreDrawListener(probe);
            });
        }
    }

    private static boolean screenBounds(View view, Rect region) {
        if (!view.getLocalVisibleRect(region)) return false;
        int[] position = new int[2];
        view.getLocationOnScreen(position);
        region.offset(position[0], position[1]);
        return true;
    }

    private static boolean includesChart(Bitmap shot, Rect chart, int expected) {
        if (chart.left < 0 || chart.top < 0 || chart.right > shot.getWidth() || chart.bottom > shot.getHeight()) return false;
        int matched = 0;
        for (int vertical = 1; vertical <= 7; vertical++) {
            for (int horizontal = 1; horizontal <= 9; horizontal++) {
                int pixel = shot.getPixel(chart.left + chart.width() * horizontal / 10,
                        chart.top + chart.height() * vertical / 8);
                if (Math.abs(Color.red(pixel) - Color.red(expected)) <= 12
                        && Math.abs(Color.green(pixel) - Color.green(expected)) <= 12
                        && Math.abs(Color.blue(pixel) - Color.blue(expected)) <= 12) matched++;
            }
        }
        return matched >= 30;
    }

    private static void verifyCurves() {
        EqFrequencyResponse.Band peak = new EqFrequencyResponse.Band(0, 1000, 6, 1, true);
        EqFrequencyResponse.Band low = new EqFrequencyResponse.Band(1, 200, 8, .7, true);
        EqFrequencyResponse.Band high = new EqFrequencyResponse.Band(2, 4000, -6, .7, true);
        require(close(response(peak, 1000), 6), "peak centre amplitude");
        require(close(response(low, 200), 4) && Math.abs(response(low, 20) - 8) < .1, "low shelf centre and plateau");
        require(close(response(high, 4000), -3) && Math.abs(response(high, 18000) + 6) < .1, "high shelf centre and plateau");
        EqFrequencyResponse.Curve sum = new EqFrequencyResponse.Curve(Arrays.asList(low, peak, high), -4.5, true, 44100);
        require(close(sum.db(1000), response(low, 1000) + response(peak, 1000) + response(high, 1000) - 4.5),
                "real cascade and preamp");
        peak.enabled = false;
        require(close(response(peak, 1000), 0)
                && close(new EqFrequencyResponse.Curve(Arrays.asList(low, high), -4.5, false, 44100).db(1000), 0),
                "band and headphone bypass");
    }

    private static boolean close(double a, double b) { return Math.abs(a - b) < 1e-6; }

    private static double response(EqFrequencyResponse.Band band, int hz) {
        return new EqFrequencyResponse.Curve(Collections.singletonList(band), 0, true, 44100).db(hz);
    }

    private static JSONObject settings() throws Exception {
        return new JSONObject().put("outputBits", 24).put("eqPreampDb", -4.5)
                .put("eq", new JSONArray().put(band("LS", 45, 4, .7)).put(band("PK", 310, -3.2, 1.15))
                        .put(band("PK", 1100, 2.8, 1.3)).put(band("PK", 3400, -4.5, 1.7)).put(band("HS", 8500, -1.5, .7)));
    }

    private static JSONObject band(String type, int hz, double db, double q) throws Exception {
        return new JSONObject().put("type", type).put("hz", hz).put("db", db).put("q", q).put("enabled", true);
    }

    private static void dragFirstBand(EqResponseView graph, PlayerUi ui) {
        float left = ui.dp(36), width = graph.getWidth() - left - ui.dp(19);
        float top = ui.dp(17), bottom = graph.getHeight() - ui.dp(27), height = bottom - top;
        float startX = left + width * (float) EqResponseView.fraction(45);
        float stopX = left + width * (float) EqResponseView.fraction(80);
        float startY = bottom - height * (28f / 48f), stopY = bottom - height * (21f / 48f);
        long time = SystemClock.uptimeMillis();
        send(graph, time, MotionEvent.ACTION_DOWN, startX, startY);
        send(graph, time, MotionEvent.ACTION_MOVE, stopX, stopY);
        send(graph, time, MotionEvent.ACTION_UP, stopX, stopY);
    }

    private static void send(View view, long time, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(time, time, action, x, y, 0);
        try {
            require(view.dispatchTouchEvent(event), "graph accepted event " + action);
        } finally {
            event.recycle();
        }
    }

    private static void click(View parent, String label) {
        View child = find(parent, label);
        require(child != null && child.performClick(), "click " + label);
    }

    private static EditText edit(View parent, String label) {
        EditText child = findInput(parent, label);
        require(child != null, "numeric input " + label);
        return child;
    }

    private static EditText findInput(View parent, String label) {
        if (parent instanceof EditText && parent.getContentDescription() != null
                && label.contentEquals(parent.getContentDescription())) return (EditText) parent;
        if (parent instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) parent;
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText child = findInput(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static View find(View parent, String label) {
        if (label.contentEquals(parent.getContentDescription() == null ? "" : parent.getContentDescription())
                || (parent instanceof TextView && label.contentEquals(((TextView) parent).getText()))) return parent;
        if (parent instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) parent;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static <T extends View> T view(View parent, Class<T> type) {
        if (type.isInstance(parent)) return type.cast(parent);
        if (parent instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) parent;
            for (int i = 0; i < group.getChildCount(); i++) {
                T child = view(group.getChildAt(i), type);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void require(boolean result, String detail) {
        if (!result) throw new AssertionError(detail);
    }
}

