package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class OrientationUiChecks {
    static String run(Instrumentation test) throws Exception {
        require(MainActivity.largeLayout(1050, 520, false) && MainActivity.largeLayout(960, 480, true),
                "television mode or exact usable bounds enable the larger presentation");
        require(!MainActivity.largeLayout(1049, 520, false) && !MainActivity.largeLayout(1200, 519, false)
                && !MainActivity.largeLayout(520, 1050, false) && !MainActivity.largeLayout(880, 360, false),
                "portrait and handheld windows keep the standard presentation");
        Context context = test.getTargetContext();
        SharedPreferences settings = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        String key = MainActivity.SCREEN_DIRECTION_KEY;
        String saved = settings.getString(key, null);
        MainActivity first = null, second = null;
        try {
            settings.edit().remove(key).commit();
            first = launch(test, context);
            require(direction(test, first) == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, "default automatic direction");
            awaitLayout(test, first);
            openSettingsByDpad(test, first);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("屏幕方向"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("横屏"));
            require(direction(test, first) == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    && "landscape".equals(settings.getString(key, "")), "landscape changed on the live activity");
            awaitLayout(test, first);

            test.runOnMainSync(first::finish);
            test.waitForIdleSync();
            first = null;
            second = launch(test, context);
            require(direction(test, second) == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, "landscape restored in onCreate");
            awaitLayout(test, second);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("设置"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("屏幕方向"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("竖屏"));
            require(direction(test, second) == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    && "portrait".equals(settings.getString(key, "")), "portrait changed on the live activity");
            awaitLayout(test, second);
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("屏幕方向"));
            ExperienceUiChecks.selectSheetOption(test, UiStrings.t("自动"));
            require(direction(test, second) == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    && "auto".equals(settings.getString(key, "")), "automatic releases the activity orientation request");
            awaitLayout(test, second);
            return "SCREEN_DIRECTION_PASS D-pad focus and center, auto default, landscape now and after restart, portrait, back to auto";
        } finally {
            if (first != null) test.runOnMainSync(first::finish);
            if (second != null) test.runOnMainSync(second::finish);
            SharedPreferences.Editor restore = settings.edit();
            if (saved == null) restore.remove(key); else restore.putString(key, saved);
            restore.commit();
        }
    }

    private static void openSettingsByDpad(Instrumentation test, MainActivity activity) throws Exception {
        test.setInTouchMode(false);
        AtomicInteger towardSettings = new AtomicInteger();
        await(() -> onMain(test, () -> {
            View root = focusedRoot(activity);
            if (root == null) return false;
            View search = root.findViewWithTag("shell-search");
            if (search == null || !search.isAttachedToWindow() || !search.isShown() || !search.requestFocus()) return false;
            if (root != focusedRoot(activity) || activity.getCurrentFocus() != search) return false;
            towardSettings.set(search.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                    ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT);
            return true;
        }), "search can receive keyboard focus in the attached foreground layout");
        test.sendKeyDownUpSync(towardSettings.get());
        require(onMain(test, () -> {
            View root = focusedRoot(activity);
            View focused = activity.getCurrentFocus();
            return root != null && focused != null && focused == root.findViewWithTag("shell-settings")
                    && focused.getForeground() != null;
        }), "D-pad moves from search to the outlined settings control");
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER);
        await(() -> ExperienceUiChecks.has(test, UiStrings.t("屏幕方向")), "D-pad center activates settings");
    }

    private static MainActivity launch(Instrumentation test, Context context) {
        return (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
    }

    private static int direction(Instrumentation test, MainActivity activity) {
        return onMain(test, activity::getRequestedOrientation);
    }

    private static void awaitLayout(Instrumentation test, MainActivity activity) throws Exception {
        await(() -> onMain(test, () -> {
            View root = activity.getWindow().getDecorView().findViewWithTag("window-shell");
            if (root == null || !root.isAttachedToWindow()) return false;
            int width = root.getWidth() - root.getPaddingLeft() - root.getPaddingRight();
            int height = root.getHeight() - root.getPaddingTop() - root.getPaddingBottom();
            return width > 0 && height > 0 && activity.contentWidthDp() > 0 && activity.contentHeightDp() > 0
                    && activity.wide() == (width > height)
                    && root.findViewWithTag("navigation-" + MainActivity.LISTEN) != null;
        }), "playable layout at the actual window size");
    }

    private static View focusedRoot(MainActivity activity) {
        if (!activity.hasWindowFocus()) return null;
        View root = activity.getWindow().getDecorView().findViewWithTag("window-shell");
        return root != null && root.isAttachedToWindow() && root.hasWindowFocus() ? root : null;
    }

    private static <T> T onMain(Instrumentation test, Supplier<T> read) {
        AtomicReference<T> value = new AtomicReference<>();
        test.runOnMainSync(() -> value.set(read.get()));
        return value.get();
    }

    private static void await(BooleanSupplier condition, String message) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 8000;
        do {
            if (condition.getAsBoolean()) return;
            Thread.sleep(60);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(message);
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
