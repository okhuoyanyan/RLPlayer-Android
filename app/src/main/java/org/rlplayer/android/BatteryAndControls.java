package org.rlplayer.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * Mobile power optimization, background keep-alive, and headset/AVRCP wire-control toggles.
 */
final class BatteryAndControls {
    private static final String PREFS = "rlplayer_device_behavior";
    private static final String KEY_WIRE_CONTROL = "wire_control_enabled";
    private static final String KEY_UNPLUG_PAUSE = "wire_unplug_pause";
    private static final String KEY_KEEP_WAKELOCK = "keep_alive_wakelock";
    private static final String KEY_BG_FLOAT_KEEPALIVE = "bg_float_keepalive";

    private BatteryAndControls() {}

    static boolean isWireControlEnabled(Context context) {
        return prefs(context).getBoolean(KEY_WIRE_CONTROL, true);
    }

    static void setWireControlEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_WIRE_CONTROL, enabled).apply();
    }

    static boolean isUnplugPauseEnabled(Context context) {
        return prefs(context).getBoolean(KEY_UNPLUG_PAUSE, true);
    }

    static void setUnplugPauseEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_UNPLUG_PAUSE, enabled).apply();
    }

    static boolean isKeepAliveWakeLock(Context context) {
        return prefs(context).getBoolean(KEY_KEEP_WAKELOCK, true);
    }

    static void setKeepAliveWakeLock(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_KEEP_WAKELOCK, enabled).apply();
    }

    static boolean isBackgroundFloatKeepAlive(Context context) {
        return prefs(context).getBoolean(KEY_BG_FLOAT_KEEPALIVE, false);
    }

    static void setBackgroundFloatKeepAlive(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_BG_FLOAT_KEEPALIVE, enabled).apply();
    }

    static String batterySummary(Context context) {
        boolean exempt = isIgnoringBatteryOptimizations(context);
        boolean overlay = Settings.canDrawOverlays(context);
        return UiStrings.f("%1$s · 悬浮权限%2$s",
                exempt ? UiStrings.t("已忽略电池优化") : UiStrings.t("建议关闭省电限制"),
                overlay ? UiStrings.t("已开启") : UiStrings.t("未开启"));
    }

    static String wireSummary(Context context) {
        if (!isWireControlEnabled(context)) return UiStrings.t("已关闭线控与蓝牙按键");
        return isUnplugPauseEnabled(context) ? UiStrings.t("已开启 · 拔出自动暂停") : UiStrings.t("已开启 · 拔出保持播放");
    }

    static boolean isIgnoringBatteryOptimizations(Context context) {
        PowerManager pm = context.getSystemService(PowerManager.class);
        return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    static void showBatterySettings(MainActivity host) {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("电池优化与后台保活"));
        boolean exempt = isIgnoringBatteryOptimizations(host);
        boolean overlay = Settings.canDrawOverlays(host);
        boolean keepWake = isKeepAliveWakeLock(host);
        boolean bgFloat = isBackgroundFloatKeepAlive(host);

        host.hint(sheet.body, UiStrings.t("Hi-Res 升频与外接 USB DAC 解码对后台实时性要求极高，建议完成以下四项保活设置，防止切屏/锁屏后停播或断音。"));

        sheet.option(UiStrings.t("1. 关闭省电模式（电池无限制）"),
                exempt ? UiStrings.t("已加入系统白名单（不受电池优化限制）") : UiStrings.t("点击请求系统「忽略电池优化 / 无限制」"),
                exempt, () -> requestBatteryExemption(host));

        sheet.option(UiStrings.t("2. 自启动与后台权限"),
                UiStrings.t("跳转手机管家或应用详情，开启「自启动」与「允许完全后台行为」"),
                false, () -> openAutostartSettings(host));

        sheet.option(UiStrings.t("3. 后台播放悬浮窗权限"),
                overlay ? UiStrings.t("已授权 · 支持桌面歌词与切出保活") : UiStrings.t("未授权 · 开启后允许桌面歌词及微窗悬浮保活"),
                overlay, () -> openOverlayPermission(host));

        sheet.option(UiStrings.t("4. 保持后台活动（CPU 唤醒锁）"),
                keepWake ? UiStrings.t("已开启 · 熄屏持续保持高精度音频线程运行") : UiStrings.t("已关闭 · 仅依赖系统前台服务调度"),
                keepWake, () -> {
                    setKeepAliveWakeLock(host, !keepWake);
                    if (host.outputService() != null) host.outputService().refreshWakeLock();
                    sheet.dismiss();
                    showBatterySettings(host);
                });

        sheet.option(UiStrings.t("后台联动悬浮保活"),
                bgFloat ? UiStrings.t("已开启 · 播放时按歌词悬浮设置自动保持微悬浮窗活跃") : UiStrings.t("未开启 · 仅按歌词设置决定是否展示悬浮歌词"),
                bgFloat, () -> {
                    if (!bgFloat && !overlay) {
                        openOverlayPermission(host);
                        return;
                    }
                    setBackgroundFloatKeepAlive(host, !bgFloat);
                    sheet.dismiss();
                    showBatterySettings(host);
                });

        sheet.present();
    }

    static void showWireControlSettings(MainActivity host) {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("线控与耳机按键开关"));
        boolean enabled = isWireControlEnabled(host);
        boolean unplug = isUnplugPauseEnabled(host);

        host.hint(sheet.body, UiStrings.t("控制有线耳机线控、Type-C 转接线微动按键以及蓝牙耳机 AVRCP 媒体按键（播放/暂停/切歌）的响应。"));

        sheet.option(UiStrings.t("线控与蓝牙按键总开关"),
                enabled ? UiStrings.t("已开启 · 响应耳机按键播放、暂停与切歌") : UiStrings.t("已关闭 · 忽略耳机/蓝牙线控脉冲，防止口袋误触"),
                enabled, () -> {
                    setWireControlEnabled(host, !enabled);
                    sheet.dismiss();
                    showWireControlSettings(host);
                });

        sheet.option(UiStrings.t("拔出耳机 / 断开蓝牙自动暂停"),
                unplug ? UiStrings.t("已开启 · 拔下耳机时自动暂停防止外放") : UiStrings.t("已关闭 · 断开耳机时保持当前播放状态"),
                unplug, () -> {
                    setUnplugPauseEnabled(host, !unplug);
                    sheet.dismiss();
                    showWireControlSettings(host);
                });
        sheet.present();
    }

    private static void requestBatteryExemption(MainActivity host) {
        try {
            if (!isIgnoringBatteryOptimizations(host)) {
                Intent req = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + host.getPackageName()));
                host.startActivity(req);
                return;
            }
        } catch (Exception ignored) {}
        try {
            host.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            openAppDetails(host);
        }
    }

    private static void openOverlayPermission(MainActivity host) {
        try {
            host.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + host.getPackageName())));
        } catch (Exception e) {
            openAppDetails(host);
        }
    }

    private static void openAutostartSettings(MainActivity host) {
        Intent[] oemIntents = new Intent[]{
                new Intent().setComponent(new ComponentName("com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                new Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
                new Intent().setComponent(new ComponentName("com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.oppo.safe",
                        "com.oppo.safe.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.vivo.permissionmanager",
                        "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
                new Intent().setComponent(new ComponentName("com.huawei.systemmanager",
                        "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"))
        };
        for (Intent candidate : oemIntents) {
            try {
                if (candidate.resolveActivity(host.getPackageManager()) != null) {
                    host.startActivity(candidate);
                    return;
                }
            } catch (Exception ignored) {}
        }
        openAppDetails(host);
    }

    private static void openAppDetails(MainActivity host) {
        try {
            host.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", host.getPackageName(), null)));
        } catch (Exception e) {
            host.toast(UiStrings.t("请在系统「应用设置」中手动开启无限制电池策略与自启动"));
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
