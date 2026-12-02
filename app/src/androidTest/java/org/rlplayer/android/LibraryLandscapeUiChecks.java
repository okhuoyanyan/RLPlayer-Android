package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.widget.GridView;
import android.widget.ListView;

import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Exercises the real library without writing audio, favorites or playback state. */
final class LibraryLandscapeUiChecks {
    static String run(Instrumentation test, Bundle arguments) throws Exception {
        Context context = test.getTargetContext();
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try {
            require(LibraryScreen.albumColumns(540, true, false) < LibraryScreen.albumColumns(900, true, false)
                            && LibraryScreen.albumColumns(900, false, false) == 3
                            && LibraryScreen.albumColumns(1180, true, true) == 6
                            && LibraryScreen.albumColumns(1080, true, true) == 5,
                    "column policy scales by the real content width and keeps the portrait count");
            SignalChainChecks.orient(test, activity, true);
            test.runOnMainSync(() -> require(!activity.remoteMode() && activity.wide(), "real local landscape window"));
            RemoteModeUiChecks.navigate(test, activity, MainActivity.LIBRARY);
            if (MusicLibrary.get(context).tracks().isEmpty()) {
                await(() -> ExperienceUiChecks.has(test, UiStrings.t("添加音乐")), "empty local library's import action");
                return "LIBRARY_LANDSCAPE_UI_PASS empty library and width rules";
            }
            StudioListenChecks.press(test, activity, UiStrings.t("专辑"));
            GridView grid = main(test, () -> activity.getWindow().getDecorView().findViewWithTag("local-album-grid"));
            require(grid != null, "virtual album grid is present");
            boolean capture = "1".equals(arguments.getString("landscape_capture"));
            if (capture) RemoteModeUiChecks.screenshot(test, context, "local-library-landscape");
            int count = main(test, grid::getCount);
            int expected = main(test, () -> LibraryScreen.albumColumns(activity.contentWidthDp(), true, activity.largeScreen()));
            require(main(test, grid::getNumColumns) == expected, "album count follows actual content width");
            if (count < 1) throw new AssertionError("expected at least one visible album");
            test.runOnMainSync(() -> {
                grid.requestFocusFromTouch();
                grid.setSelection(count > 1 ? 1 : 0);
            });
            await(() -> selected(test, grid) == (count > 1 ? 1 : 0), "keyboard can focus the album grid");
            if (count > 1) {
                int back = main(test, grid::getLayoutDirection) == View.LAYOUT_DIRECTION_RTL
                        ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;
                test.sendKeyDownUpSync(back);
                await(() -> selected(test, grid) == 0, "D-pad moves between real album tiles");
            }
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER);
            await(() -> visibleDetail(test, activity), "D-pad opens album details and keeps an on-screen track list");
            if (capture) RemoteModeUiChecks.screenshot(test, context, "local-library-detail-landscape");
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            await(() -> mainUnchecked(test, () -> activity.getWindow().getDecorView()
                    .findViewWithTag("local-album-grid") != null), "back returns to the same local category");
            return "LIBRARY_LANDSCAPE_UI_PASS columnCount=" + expected + " realAlbums=" + count + " dpadOpen=true";
        } finally {
            test.runOnMainSync(activity::finish);
        }
    }

    private static boolean visibleDetail(Instrumentation test, MainActivity activity) {
        return mainUnchecked(test, () -> {
            View detail = activity.getWindow().getDecorView().findViewWithTag("local-library-detail-landscape");
            if (detail == null) return activity.contentWidthDp() < 540 && findTracks(activity.getWindow().getDecorView());
            return findTracks(detail);
        });
    }

    private static boolean findTracks(View view) {
        if (view instanceof ListView rows) return rows.isShown() && rows.getHeight() > 0 && rows.getCount() > 0;
        if (view instanceof android.view.ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) if (findTracks(group.getChildAt(i))) return true;
        return false;
    }

    private static int selected(Instrumentation test, GridView view) {
        AtomicInteger selected = new AtomicInteger();
        test.runOnMainSync(() -> selected.set(view.getSelectedItemPosition()));
        return selected.get();
    }

    private static <T> T main(Instrumentation test, java.util.concurrent.Callable<T> read) throws Exception {
        FutureTask<T> work = new FutureTask<>(read);
        test.runOnMainSync(work);
        return work.get();
    }

    private static boolean mainUnchecked(Instrumentation test, java.util.concurrent.Callable<Boolean> read) {
        try { return main(test, read); }
        catch (Exception error) { throw new AssertionError(error); }
    }

    private static void await(BooleanSupplier condition, String label) {
        long deadline = SystemClock.elapsedRealtime() + 6000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(35);
        require(condition.getAsBoolean(), label);
    }

    private static void require(boolean passed, String reason) {
        if (!passed) throw new AssertionError(reason);
    }
}
