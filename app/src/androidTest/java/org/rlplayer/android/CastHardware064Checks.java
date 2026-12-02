package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONObject;
import org.rlplayer.android.cast.CastActivity;
import org.rlplayer.android.cast.CastSession;

import java.util.Collections;

import static org.rlplayer.android.PhysicalRemote064Checks.await;
import static org.rlplayer.android.PhysicalRemote064Checks.move;
import static org.rlplayer.android.PhysicalRemote064Checks.onMain;
import static org.rlplayer.android.PhysicalRemote064Checks.press;
import static org.rlplayer.android.PhysicalRemote064Checks.require;
import static org.rlplayer.android.PhysicalRemote064Checks.stage;
import static org.rlplayer.android.PhysicalRemote064Checks.tagged;

final class CastHardware064Checks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        require(ListeningMode.current(context) != ListeningMode.REMOTE, "从本机聆听模式运行投放测试");
        require(!CastSession.get(context).active(), "请先结束原投放");
        MusicLibrary.get(context).tracks();
        PlaybackTestIsolation isolation = new PlaybackTestIsolation(context);
        SharedPreferences preferences = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        String directionKey = MainActivity.SCREEN_DIRECTION_KEY;
        String previousDirection = preferences.getString(directionKey, null);
        Instrumentation.ActivityMonitor monitor = test.addMonitor(CastActivity.class.getName(), null, false);
        MainActivity home = null;
        CastActivity screen = null;
        PlaybackService output = null;
        boolean isolated = false;
        try {
            MainActivity main = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            home = main;
            await(() -> onMain(test, () -> main.hasWindowFocus() && main.outputService() != null), "本机首页与播放服务就绪");
            output = onMain(test, main::outputService);
            PlaybackService player = output;
            PlaybackService.State state = StudioListenChecks.read(test, player);
            require(!state.playing && !state.preparing, "请先暂停本机播放");
            isolation.begin(test, player);
            isolated = true;
            test.runOnMainSync(() -> player.setQueue(Collections.emptyList(), 0, "", 1, new JSONObject()));

            if (onMain(test, main::getCurrentFocus) == null) press(test, KeyEvent.KEYCODE_DPAD_DOWN);
            stage(test, "cast-open-from-output");
            move(test, main::getCurrentFocus, tagged("shell-settings"));
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            move(test, () -> PhysicalRemote064Checks.dialogFocus(main), tagged("option:" + UiStrings.t("屏幕方向")));
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            move(test, () -> PhysicalRemote064Checks.dialogFocus(main), tagged("option:" + UiStrings.t("横屏")));
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            await(() -> "landscape".equals(preferences.getString(directionKey, null))
                    && onMain(test, () -> main.wide() && main.getRequestedOrientation() == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE),
                    "设置菜单锁定实际横屏主界面");
            move(test, () -> PhysicalRemote064Checks.dialogFocus(main), tagged("option:" + UiStrings.t("输出与设备")));
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            await(() -> onMain(test, main::hasWindowFocus), "设备页面获得输入焦点");
            String upnp = UiStrings.t("UPnP 投放");
            move(test, main::getCurrentFocus, tagged("cast-device-entry"));
            press(test, KeyEvent.KEYCODE_DPAD_CENTER);
            CastActivity cast = (CastActivity) test.waitForMonitorWithTimeout(monitor, 10000);
            require(cast != null, "设备页实际打开独立投放页面");
            screen = cast;
            await(() -> onMain(test, () -> {
                View decor = cast.getWindow().getDecorView();
                return cast.hasWindowFocus() && decor.getWidth() > decor.getHeight()
                        && cast.getRequestedOrientation() == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
            }), "投放以横屏布局获得输入焦点");

            stage(test, "cast-manual-numpad");
            await(() -> onMain(test, () -> {
                View button = cast.getWindow().getDecorView().findViewWithTag("cast-manual");
                return button != null && button.isEnabled();
            }), "初次扫描结束，手动设备入口可用");
            move(test, cast::getCurrentFocus, tagged("cast-manual"));
            press(test, KeyEvent.KEYCODE_NUMPAD_ENTER);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("读取接收端描述")), "数字键盘回车打开真实设备地址弹窗");
            press(test, KeyEvent.KEYCODE_BUTTON_B);
            await(() -> onMain(test, () -> cast.hasWindowFocus() && tagged("cast-manual").test(cast.getCurrentFocus())),
                    "手柄 B 关设备弹窗并还焦手动设备入口");

            stage(test, "cast-source-back");
            move(test, cast::getCurrentFocus, tagged("cast-source"));
            press(test, KeyEvent.KEYCODE_BUTTON_A);
            await(() -> ExperienceUiChecks.has(test, UiStrings.t("从其他位置选择")), "确认键打开实际手机音源选择");
            press(test, KeyEvent.KEYCODE_BACK);
            await(() -> onMain(test, () -> cast.hasWindowFocus() && tagged("cast-source").test(cast.getCurrentFocus())),
                    "返回关闭音源选择并还焦原入口");
            press(test, KeyEvent.KEYCODE_BUTTON_B);
            try {
                await(() -> onMain(test, () -> main.hasWindowFocus() && cast.isFinishing()
                        && tagged("cast-device-entry").test(main.getCurrentFocus())
                        && hasLabel(main.getCurrentFocus(), upnp)), "手柄 B 返回主界面投放入口");
            } catch (AssertionError failure) {
                throw new AssertionError(failure.getMessage() + " " + onMain(test, () -> returnState(main, cast)), failure);
            }
            stage(test, "cast-exit " + onMain(test, () -> returnState(main, cast)));
            return "CAST_HARDWARE_064_PASS orientation chosen in Settings and honored by Cast, numpad manual, A/B source picker, focus restored";
        } finally {
            test.removeMonitor(monitor);
            if (screen != null) test.runOnMainSync(screen::finish);
            try {
                if (isolated) isolation.restoreBeforeUnbind(test, output);
            } finally {
                if (home != null) test.runOnMainSync(home::finish);
                test.waitForIdleSync();
                SharedPreferences.Editor restore = preferences.edit();
                if (previousDirection == null) restore.remove(directionKey); else restore.putString(directionKey, previousDirection);
                restore.commit();
                if (isolated) isolation.saveAndVerify();
            }
        }
    }

    private static String returnState(MainActivity main, CastActivity cast) {
        View focus = main.getCurrentFocus();
        View castFocus = cast.getCurrentFocus();
        return "mainWindow=" + main.hasWindowFocus() + " mainFocus=" + (focus == null ? "none" : focus.getTag())
                + " castFinishing=" + cast.isFinishing() + " castWindow=" + cast.hasWindowFocus()
                + " castFocus=" + (castFocus == null ? "none" : castFocus.getTag());
    }

    private static boolean hasLabel(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++)
                if (hasLabel(group.getChildAt(index), label)) return true;
        }
        return false;
    }
}
