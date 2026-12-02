package org.rlplayer.android;

import android.app.Instrumentation;
import android.app.LocaleManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.os.LocaleList;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class UiLocaleChecks {
    static String run(Instrumentation test, Bundle args) throws Exception {
        require("zh".equals(UiStrings.language("auto", "zh-Hant-HK")), "Chinese regional mapping");
        require("fr".equals(UiStrings.language("", "fr-CA")), "Canadian French mapping");
        require("es".equals(UiStrings.language("es-MX", "en-US")), "manual Latin American Spanish mapping");
        require("en".equals(UiStrings.language("auto", "ko-KR")), "unsupported system locale uses English");
        require("en".equals(UiStrings.language("de-DE", "zh-HK")), "unsupported explicit locale uses English");
        require("Open queue".equals(UiStrings.lookup(Collections.emptyMap(),
                        Collections.singletonMap("播放队列", "Open queue"), "播放队列")),
                "missing secondary translation uses English");
        String busy = "USB 音频接口已被其它进程或驱动占用";
        require(UsbExclusiveNotice.occupied(busy) && UsbExclusiveNotice.occupied("USB 独占已停止 · " + busy),
                "recognize the native claim error even inside a playback diagnostic");
        require(UsbExclusiveNotice.occupied(UsbExclusiveNotice.diagnostic(busy))
                        && !UsbExclusiveNotice.occupied("USB DAC 已断开") && !UsbExclusiveNotice.occupied(null),
                "display the confirmed error only; no claim for unrelated failures");
        if (Build.VERSION.SDK_INT < 33 || "contract".equals(args.getString("ui_localization")))
            return "UI_LOCALE_CONTRACT_PASS locales and fallback";
        Context app = test.getTargetContext();
        LocaleManager manager = app.getSystemService(LocaleManager.class);
        LocaleList previous = manager.getApplicationLocales();
        String requested = args.getString("ui_locale_code", "all");
        boolean capture = "1".equals(args.getString("ui_locale_capture"));
        String screen = args.getString("ui_locale_screen", "listen");
        String orientation = args.getString("ui_locale_orientation", "current");
        String theme = args.getString("ui_locale_theme", "current");
        String addressArg = args.getString("ui_locale_remote_address", "");
        String address = addressArg.isEmpty() ? "" : RemoteModeTransport.address(addressArg);
        String remoteTitle = args.getString("ui_locale_remote_title", "");
        String privateStore = "ui-locale-qa-" + UUID.randomUUID();
        SharedPreferences display = app.getSharedPreferences("player-ui", Context.MODE_PRIVATE);
        SharedPreferences listening = app.getSharedPreferences("rlplayer_listening", Context.MODE_PRIVATE);
        Map<String, ?> priorListening = listening.getAll();
        boolean priorLight = display.getBoolean("light", false), savedLight = display.contains("light");
        RemoteModeCredentials credentials = new RemoteModeCredentials(app, privateStore);
        String token = "";
        int observed = 0;
        try {
            if ("light".equals(theme) || "dark".equals(theme)) display.edit().putBoolean("light", "light".equals(theme)).commit();
            if (!address.isEmpty()) {
                require("1".equals(args.getString("ui_locale_remote_isolated")), "only an isolated PC may be paired by the test");
                require("127.0.0.1".equals(java.net.URI.create(address).getHost()), "paired acceptance uses loopback forwarding");
                JSONObject hello = RemoteModeTransport.json(address, "GET", "/hello", null, null);
                JSONObject session = RemoteModeTransport.json(address, "POST", "/pair", null,
                        new JSONObject().put("code", args.getString("ui_locale_remote_code", ""))
                                .put("name", "Language and layout QA"));
                token = session.getString("token");
                credentials.save(new JSONObject().put("address", address).put("name", hello.getString("name"))
                        .put("token", token).put("mediaChoices", hello.optBoolean("mediaChoices")));
            }
            for (String code : UiStrings.CODES) {
                if (!"all".equals(requested) && !code.equals(requested)) continue;
                test.runOnMainSync(() -> {
                    if (ListeningMode.current(app) == ListeningMode.REMOTE) ListeningMode.BIT_PERFECT.save(app);
                    manager.setApplicationLocales(LocaleList.forLanguageTags(code));
                    UiStrings.synchronize(app);
                });
                test.waitForIdleSync();
                require(code.equals(UiStrings.selection(app)), "application language retained: " + code);
                MainActivity host = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
                try {
                    test.waitForIdleSync();
                    if (!"current".equals(orientation)) orient(test, host, orientation);
                    if (!address.isEmpty()) connect(test, host, credentials);
                    test.runOnMainSync(() -> {
                        int expected = code.equals("ar") ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR;
                        require(host.getResources().getConfiguration().getLayoutDirection() == expected, "activity locale direction " + code);
                        View decor = host.getWindow().getDecorView();
                        require(decor.getLayoutDirection() == expected, "display layout direction " + code);
                        String nav = UiStrings.t("曲库");
                        require(code.equals("zh") || !nav.equals("曲库"), "localized library navigation " + code);
                        require(visibleText(decor, nav), "actual navigation label in " + code);
                        String data = "我的最爱 · 中文设备 · アーティスト";
                        TextView retained = new PlayerUi(host, false, false).label(data, 14, 0, false);
                        require(data.contentEquals(retained.getText()), "catalogue fields bypass UI translation");
                        require(UiStrings.f("已接续到 %1$s", data).contains(data), "localized template preserves device name");
                        if (!address.isEmpty()) {
                            require(visibleText(decor, UiStrings.t("远程播放") + " · RLPlayer Windows"),
                                    "remote header preserves the concrete desktop name");
                        }
                    });
                    if ("now".equals(screen)) {
                        test.runOnMainSync(() -> host.navigate(MainActivity.NOW));
                        test.waitForIdleSync();
                        if (!remoteTitle.isEmpty()) test.runOnMainSync(() -> require(
                                visibleText(host.getWindow().getDecorView(), remoteTitle), "exact currently playing PC song title"));
                    } else if ("menu".equals(screen)) {
                        test.runOnMainSync(host::interfaceLanguage);
                        test.waitForIdleSync();
                        require(ExperienceUiChecks.has(test, UiStrings.t("跟随系统")), "translated language menu action");
                    } else if ("usb-busy".equals(screen)) {
                        java.lang.reflect.Method notice = MainActivity.class.getDeclaredMethod("showPlaybackError", String.class);
                        notice.setAccessible(true);
                        String diagnostic = UsbExclusiveNotice.diagnostic(busy);
                        test.runOnMainSync(() -> {
                            try { notice.invoke(host, diagnostic); }
                            catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
                        });
                        test.waitForIdleSync();
                        require(ExperienceUiChecks.has(test, diagnostic) && ExperienceUiChecks.has(test, UsbExclusiveNotice.guidance()),
                                "USB-occupied UI shows the diagnostic and manual recovery");
                    }
                    if (capture) capture(test, app, code);
                    observed++;
                } finally {
                    test.runOnMainSync(host::finish);
                    test.waitForIdleSync();
                }
            }
            require(observed > 0, "requested locale is supported");
            test.runOnMainSync(() -> {
                manager.setApplicationLocales(LocaleList.getEmptyLocaleList());
                UiStrings.synchronize(app);
                require(UiStrings.AUTO.equals(UiStrings.selection(app)), "system language selection");
            });
            return "UI_LOCALE_DEVICE_PASS appLanguages=" + observed + " dataUnchanged=true automatic=true rtlChecked="
                    + ("all".equals(requested) || "ar".equals(requested)) + " environment="
                    + (address.isEmpty() ? "local" : "paired") + " screen=" + screen + " theme=" + theme;
        } finally {
            try {
                if (!token.isEmpty()) RemoteModeTransport.json(address, "POST", "/revoke", token, new JSONObject());
            } finally {
                app.deleteSharedPreferences(privateStore);
                test.runOnMainSync(() -> {
                    StudioListenChecks.restorePrefs(listening, priorListening);
                    SharedPreferences.Editor editor = display.edit();
                    if (savedLight) editor.putBoolean("light", priorLight);
                    else editor.remove("light");
                    editor.commit();
                    manager.setApplicationLocales(previous);
                    UiStrings.synchronize(app);
                });
            }
        }
    }

    private static void connect(Instrumentation test, MainActivity host, RemoteModeCredentials credentials) throws Exception {
        java.lang.reflect.Field field = MainActivity.class.getDeclaredField("remoteController");
        field.setAccessible(true);
        java.lang.reflect.Field vault = RemoteModeController.class.getDeclaredField("credentials");
        vault.setAccessible(true);
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<String> problem = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                RemoteModeController controller = (RemoteModeController) field.get(host);
                vault.set(controller, credentials);
                PlaybackService.State local = host.playback();
                require(local == null || !local.playing && !local.preparing, "pause the user's local session before paired QA");
                controller.reconnect((snapshot, error) -> {
                    if (snapshot != null && snapshot.online) host.acceptRemoteMode();
                    else problem.set(error);
                    ready.countDown();
                });
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        });
        require(ready.await(12, TimeUnit.SECONDS) && problem.get() == null, "isolated paired status " + problem.get());
        test.waitForIdleSync();
    }

    private static void orient(Instrumentation test, MainActivity host, String orientation) {
        boolean landscape = "landscape".equals(orientation);
        int request = landscape ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        int expected = landscape ? android.content.res.Configuration.ORIENTATION_LANDSCAPE
                : android.content.res.Configuration.ORIENTATION_PORTRAIT;
        test.runOnMainSync(() -> host.setRequestedOrientation(request));
        long until = SystemClock.elapsedRealtime() + 7000;
        while (host.getResources().getConfiguration().orientation != expected && SystemClock.elapsedRealtime() < until)
            SystemClock.sleep(50);
        require(host.getResources().getConfiguration().orientation == expected, "device did not honor orientation " + orientation);
        test.waitForIdleSync();
    }

    private static boolean visibleText(View view, String expected) {
        if (!view.isShown()) return false;
        if (view instanceof TextView && expected.contentEquals(((TextView) view).getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                if (visibleText(group.getChildAt(index), expected)) return true;
            }
        }
        return false;
    }

    private static void capture(Instrumentation test, Context app, String code) throws Exception {
        // A window can be laid out in the new locale while Android is still compositing
        // the previous window or animating rotation. Wait for the displayed frames.
        long deadline = SystemClock.elapsedRealtime() + 6500;
        long stableSince = 0;
        Bitmap previous = null;
        Bitmap bitmap;
        for (;;) {
            bitmap = test.getUiAutomation().takeScreenshot();
            require(bitmap != null, "display capture " + code);
            long now = SystemClock.elapsedRealtime();
            if (previous == null || !sameFrame(previous, bitmap)) stableSince = now;
            if (previous != null) previous.recycle();
            if (now - stableSince >= 500) break;
            if (now >= deadline) {
                bitmap.recycle();
                throw new AssertionError("window did not settle after changing the app language: " + code);
            }
            previous = bitmap;
            SystemClock.sleep(110);
        }
        File file = File.createTempFile("ui-locale-" + code + "-", ".png", app.getCacheDir());
        try (FileOutputStream output = new FileOutputStream(file)) {
            require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output), "save locale screenshot");
        } finally { bitmap.recycle(); }
        Bundle status = new Bundle();
        status.putString("stream", "\nUI_LOCALIZATION_CAPTURE_" + code + "=" + file.getAbsolutePath() + "\n");
        test.sendStatus(0, status);
    }

    private static boolean sameFrame(Bitmap a, Bitmap b) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) return false;
        int changed = 0;
        for (int row = 1; row < 22; row++) {
            for (int col = 1; col < 32; col++) {
                int x = col * a.getWidth() / 32, y = row * a.getHeight() / 22;
                int first = a.getPixel(x, y), second = b.getPixel(x, y);
                int delta = Math.abs(android.graphics.Color.red(first) - android.graphics.Color.red(second))
                        + Math.abs(android.graphics.Color.green(first) - android.graphics.Color.green(second))
                        + Math.abs(android.graphics.Color.blue(first) - android.graphics.Color.blue(second));
                if (delta > 12 && ++changed > 7) return false;
            }
        }
        return true;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
