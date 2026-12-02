package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.FutureTask;

final class UxRegressionChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        SharedPreferences usbPrefs = context.getSharedPreferences("rlplayer_usb_output", Context.MODE_PRIVATE);
        SharedPreferences uiPrefs = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        SharedPreferences listenPrefs = context.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        Map<String, ?> savedUsb = new java.util.HashMap<>(usbPrefs.getAll());
        Map<String, ?> savedUi = new java.util.HashMap<>(uiPrefs.getAll());
        Map<String, ?> savedListen = new java.util.HashMap<>(listenPrefs.getAll());

        try {
            return exercise(test, context, usbPrefs);
        } finally {
            restorePrefs(usbPrefs, savedUsb);
            restorePrefs(uiPrefs, savedUi);
            restorePrefs(listenPrefs, savedListen);
            require(savedListen.equals(listenPrefs.getAll()), "Listening preferences were not restored");
        }
    }

    private static String exercise(Instrumentation test, Context context, SharedPreferences usbPrefs) throws Exception {
        // Inject a stale disconnected USB exclusive selection before launching.
        usbPrefs.edit()
                .putBoolean("exclusive", true)
                .putString("name", "/dev/bus/usb/999/999")
                .putString("label", "Missing Test DAC")
                .putString("serial", "MISSING-999")
                .putInt("vendor", 9999)
                .putInt("product", 9999)
                .commit();

        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        int orientation = activity.getRequestedOrientation();
        try {
            long deadline = android.os.SystemClock.elapsedRealtime() + 8000;
            while (!StudioListenChecks.activityIsBound(test, activity)
                    && android.os.SystemClock.elapsedRealtime() < deadline) {
                android.os.SystemClock.sleep(40);
            }
            PlaybackService service = onMain(test, activity::outputService);
            require(service != null, "PlaybackService must bind");
            Method restore = PlaybackService.class.getDeclaredMethod("restoreUsbSelection");
            restore.setAccessible(true);
            onMain(test, () -> {
                restore.invoke(service);
                return null;
            });
            boolean usbRequested = onMain(test, service::usbExclusiveRequested);
            require(!usbRequested && !usbPrefs.getBoolean("exclusive", false),
                    "missing USB DAC must auto-fallback to local system output instead of locking USB exclusive");

            ListeningMode.CUSTOM.save(context);
            SignalChainChecks.orient(test, activity, true);
            RemoteModeUiChecks.navigate(test, activity, MainActivity.LISTEN);

            // Top bar output button positioning and quick output sheet
            onMain(test, () -> {
                View decor = activity.getWindow().getDecorView();
                View header = decor.findViewWithTag("shell-header");
                View outBtn = header.findViewWithTag("shell-output");
                View settingsBtn = header.findViewWithTag("shell-settings");
                View searchBtn = header.findViewWithTag("shell-search");
                require(outBtn != null && outBtn.isShown(), "shell-output visible in header");
                require(x(outBtn) < x(settingsBtn) && x(settingsBtn) < x(searchBtn),
                        "header right order [shell-output][shell-settings][shell-search] preserves D-pad focus");
                require(outBtn.performClick(), "click shell-output");
                return null;
            });
            ExperienceUiChecks.has(test, UiStrings.t("切换输出"));
            awaitText(test, UiStrings.t("切换输出"), UiStrings.t("本机 / 系统输出"),
                    UiStrings.t("外接 USB DAC"), UiStrings.t("输出与设备设置"));
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            test.waitForIdleSync();

            // Landscape Library merged header tabs
            RemoteModeUiChecks.navigate(test, activity, MainActivity.LIBRARY);
            onMain(test, () -> {
                View decor = activity.getWindow().getDecorView();
                View header = decor.findViewWithTag("shell-header");
                require(header.findViewWithTag("library-category-0") != null, "library tabs inside landscape top header");
                require(header.findViewWithTag("library-manage") != null, "library-manage inside landscape top header");
                require(countTag(decor, "library-manage") == 1, "no duplicate library-manage");
                return null;
            });

            // Landscape Studio merged mode strip & externalized PCM / DSD controls
            onMain(test, () -> {
                activity.selectStudioMode(activity.studioSettings(activity.bank()).withDsd(false, 256));
                StudioBank pcm = activity.studioSettings(activity.bank());
                if (pcm.bypass || pcm.multiplier <= 1) {
                    activity.selectStudioMode(new StudioBank(2, "poly-sinc-short-2s", pcm.effects));
                }
                return null;
            });
            RemoteModeUiChecks.navigate(test, activity, MainActivity.STUDIO);
            onMain(test, () -> {
                View decor = activity.getWindow().getDecorView();
                View header = decor.findViewWithTag("shell-header");
                require(header.findViewWithTag("studio-mode-strip") != null, "studio-mode-strip in landscape top header");
                require(countTag(decor, "studio-mode-strip") == 1, "no duplicate studio-mode-strip");
                require(decor.findViewWithTag("studio-dither") != null && decor.findViewWithTag("studio-dither").isShown(),
                        "PCM dither control exposed on outer card");
                require(decor.findViewWithTag("studio-noise-shaping") != null && decor.findViewWithTag("studio-noise-shaping").isShown(),
                        "PCM noise shaping control exposed on outer card");
                activity.selectStudioMode(activity.studioSettings(activity.bank()).withDsd(true, 256));
                return null;
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                View decor = activity.getWindow().getDecorView();
                require(decor.findViewWithTag("studio-sdm-modulator") != null && decor.findViewWithTag("studio-sdm-modulator").isShown(),
                        "DSD modulator/shaper exposed on outer card");
                require(decor.findViewWithTag("studio-sdm-dither") != null && decor.findViewWithTag("studio-sdm-dither").isShown(),
                        "DSD modulator dither exposed on outer card");
                return null;
            });

            return "UX_066_PASS usbMissingAutoFallback=true topOutputButton=true libraryMergedHeader=true studioExternalControls=true";
        } finally {
            test.runOnMainSync(() -> {
                activity.setRequestedOrientation(orientation);
                activity.finish();
            });
            test.waitForIdleSync();
        }
    }

    private static void awaitText(Instrumentation test, String... items) {
        long deadline = android.os.SystemClock.elapsedRealtime() + 5000;
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            boolean all = true;
            for (String item : items) {
                if (!ExperienceUiChecks.has(test, item)) {
                    all = false;
                    break;
                }
            }
            if (all) return;
            android.os.SystemClock.sleep(50);
        }
        throw new AssertionError("Missing expected window items: " + java.util.Arrays.toString(items));
    }

    private static int x(View view) {
        int[] loc = new int[2];
        view.getLocationInWindow(loc);
        return loc[0];
    }

    private static int countTag(View root, String tag) {
        int count = tag.equals(root.getTag()) ? 1 : 0;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                count += countTag(group.getChildAt(i), tag);
            }
        }
        return count;
    }

    private static <T> T onMain(Instrumentation test, java.util.concurrent.Callable<T> call) throws Exception {
        FutureTask<T> task = new FutureTask<>(call);
        test.runOnMainSync(task);
        return task.get();
    }

    static void restorePrefs(SharedPreferences prefs, Map<String, ?> saved) {
        SharedPreferences.Editor editor = prefs.edit().clear();
        for (Map.Entry<String, ?> entry : saved.entrySet()) {
            Object v = entry.getValue();
            if (v instanceof Boolean b) editor.putBoolean(entry.getKey(), b);
            else if (v instanceof Integer i) editor.putInt(entry.getKey(), i);
            else if (v instanceof Long l) editor.putLong(entry.getKey(), l);
            else if (v instanceof Float f) editor.putFloat(entry.getKey(), f);
            else if (v instanceof String s) editor.putString(entry.getKey(), s);
            else if (v instanceof java.util.Set<?> set) {
                java.util.Set<String> strings = new java.util.HashSet<>();
                for (Object item : set) strings.add(String.valueOf(item));
                editor.putStringSet(entry.getKey(), strings);
            }
        }
        editor.commit();
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
