package org.rlplayer.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class DeviceScreen {
    private final MainActivity host;
    private final UsbManager usbManager;
    private final UsbAccessRequest access;
    private final AudioManager audio;
    private final OutputSettingsSheet outputSettings;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private TextView engineTitle, engineValue, outputTitle, outputValue, routeName;
    private PlayerSheet dopSheet;
    private UsbDevice dopDevice;
    private PlaybackService dopService;
    private final AudioDeviceCallback audioDevices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] devices) { outputChanged(devices); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) { outputChanged(devices); }
    };
    private void outputChanged(AudioDeviceInfo[] devices) {
        for (AudioDeviceInfo device : devices) if (device.isSink()) {
            main.removeCallbacks(refreshOutputs);
            main.postDelayed(refreshOutputs, 120);
            return;
        }
    }
    private final Runnable refreshOutputs = this::refreshOutputs;
    private void refreshOutputs() {
        if (host.closed()) return;
        host.refreshDevice();
        host.refreshOutputIndicator();
        outputSettings.refreshProfiles();
    }
    private final BroadcastReceiver changes = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            UsbExclusive.clearLastFormats();
            boolean attached = UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction());
            UsbDevice dev = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
                    : intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (dopSheet != null && (dev == null || dopDevice.equals(dev))) {
                dopSheet.dismiss();
                host.toast(UiStrings.t("USB 连接已变化，请重新选择 DoP。"));
            }
            main.removeCallbacks(refreshOutputs);
            main.postDelayed(refreshOutputs, 120);
            host.onUsbHardwareChanged(attached, dev);
        }
    };

    private final ReceivePanel receive;
    void endReceive(){receive.close();}

    DeviceScreen(MainActivity host) {
        receive=new ReceivePanel(host);
        this.host = host;
        outputSettings = new OutputSettingsSheet(host);
        audio = host.getSystemService(AudioManager.class);
        usbManager = host.getSystemService(UsbManager.class);
        access = new UsbAccessRequest(host);
        IntentFilter filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) host.registerReceiver(changes, filter, Context.RECEIVER_NOT_EXPORTED);
        else host.registerReceiver(changes, filter);
        if (audio != null) audio.registerAudioDeviceCallback(audioDevices, main);
    }

    void close() {
        if (dopSheet != null) dopSheet.dismiss();
        endReceive();
        access.close();
        host.unregisterReceiver(changes);
        if (audio != null) audio.unregisterAudioDeviceCallback(audioDevices);
        main.removeCallbacks(refreshOutputs);
        reader.shutdownNow();
    }

    private boolean selected() {
        PlaybackService service = host.outputService();
        return service != null && service.usbExclusiveRequested() && service.usbExclusiveDevice() != null;
    }

    String outputIconName() {
        if (host.remoteMode()) return "pc";
        if (host.castActive()) return "cast";
        if (selected()) return "usb";
        AudioDeviceInfo activeShared = activeSharedDevice();
        if (activeShared != null) {
            String kind = FloatDecodePolicy.category(activeShared.getType());
            if (FloatDecodePolicy.BLUETOOTH.equals(kind)) return "bluetooth";
            if (FloatDecodePolicy.WIRED.equals(kind)) return "listen";
            if (FloatDecodePolicy.USB.equals(kind)) return "usb";
        } else if (bluetooth() != null) return "bluetooth";
        else if (wiredDevice() != null) return "listen";
        return "speaker";
    }

    boolean outputHighlighted() {
        return host.remoteMode() || host.castActive() || selected();
    }

    String outputDescription() {
        return UiStrings.f("切换输出 · %1$s", host.output());
    }

    private AudioDeviceInfo activeSharedDevice() {
        AudioManager manager = host.getSystemService(AudioManager.class);
        if (manager == null) return null;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                List<AudioDeviceInfo> media = manager.getAudioDevicesForAttributes(PlaybackService.ATTRIBUTES);
                if (!media.isEmpty()) return media.get(0);
            } catch (RuntimeException ignored) { }
        }
        PlaybackService service = host.outputService();
        FloatDecodePolicy.Route route = service == null ? null : service.sharedDecodeRoute();
        if (route != null && route.profile != null) {
            for (AudioDeviceInfo dev : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                FloatDecodePolicy.Profile p = FloatDecodePolicy.output(host, dev);
                if (p != null && p.id.equals(route.profile.id)) return dev;
            }
        }
        return null;
    }

    private AudioDeviceInfo wiredDevice() {
        AudioManager manager = host.getSystemService(AudioManager.class);
        if (manager == null) return null;
        for (AudioDeviceInfo dev : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = dev.getType();
            if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) return dev;
        }
        return null;
    }

    private String sharedRouteLabel() {
        AudioDeviceInfo dev = activeSharedDevice();
        if (dev == null) dev = device(false);
        if (dev == null) return UiStrings.t("内置扬声器");
        int type = dev.getType();
        if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE)
            return UiStrings.t("内置扬声器");
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            return UiStrings.t("有线耳机");
        CharSequence name = dev.getProductName();
        return name == null || name.toString().trim().isEmpty() ? UiStrings.t("Android 系统路由") : name.toString();
    }

    private static final String DVC_PREFS = "rlplayer_dvc";

    static boolean isDvcEnabled(Context context, boolean bluetooth) {
        return context.getSharedPreferences(DVC_PREFS, Context.MODE_PRIVATE)
                .getBoolean(bluetooth ? "bt_enabled" : "local_enabled", false);
    }

    static double getDvcDb(Context context, boolean bluetooth) {
        return context.getSharedPreferences(DVC_PREFS, Context.MODE_PRIVATE)
                .getFloat(bluetooth ? "bt_db" : "local_db", 0.0f);
    }

    static void setDvc(Context context, boolean bluetooth, boolean enabled, double db) {
        context.getSharedPreferences(DVC_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(bluetooth ? "bt_enabled" : "local_enabled", enabled)
                .putFloat(bluetooth ? "bt_db" : "local_db", (float) Math.max(-60.0, Math.min(0.0, db)))
                .apply();
    }

    static boolean isUpnpUpsamplingEnabled(Context context) {
        return context.getSharedPreferences(DVC_PREFS, Context.MODE_PRIVATE)
                .getBoolean("upnp_upsampling", true);
    }

    static void setUpnpUpsamplingEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(DVC_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("upnp_upsampling", enabled)
                .apply();
    }

    void quickOutputSheet() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("输出与模式"));
        if (host.remoteMode()) {
            host.hint(sheet.body, UiStrings.f("当前处于 RLNet 远控模式（完全接管电脑端）：%1$s", host.remoteSummary()));
            sheet.option(UiStrings.t("电脑播放设置"), host.remoteViews().header(), false, host.remoteViews()::playbackSettings);
            sheet.option(UiStrings.t("切换或重连电脑"), UiStrings.t("重新选择同一局域网下的电脑播放器"), false, host::openRemote);
            sheet.option(UiStrings.t("切回本机播放"), UiStrings.t("退出 RLNet 远控模式，恢复手机本地输出"), false, host::exitRemoteToLocal);
            sheet.present();
            return;
        }

        PlaybackService service = host.outputService();
        boolean exclusive = selected();
        boolean casting = host.castActive();
        AudioDeviceInfo bt = bluetooth();
        AudioDeviceInfo activeShared = activeSharedDevice();
        boolean btActive = !exclusive && !casting && activeShared != null
                && FloatDecodePolicy.BLUETOOTH.equals(FloatDecodePolicy.category(activeShared.getType()));
        boolean localActive = !exclusive && !casting && !btActive;
        List<UsbDevice> usbDevices = UsbExclusive.devices(usbManager);

        host.hint(sheet.body, UiStrings.f("当前输出：%1$s", host.output()));

        // Mode 1: Local output
        String localSub = sharedRouteLabel() + (isDvcEnabled(host, false)
                ? String.format(Locale.ROOT, UiStrings.t(" · DVC %+.1f dB"), getDvcDb(host, false))
                : UiStrings.t(" · 系统音量 / 解码精度"));
        sheet.option(UiStrings.t("1. 本地输出"), localSub, localActive, this::openLocalOutputSheet);

        // Mode 2: External DAC (Exclusive)
        String usbSub;
        if (usbDevices.isEmpty()) {
            usbSub = UiStrings.t("未接入 UAC2 USB DAC · 插入后可配置独占与 DoP/DSD");
        } else {
            usbSub = product(usbDevices.get(0)) + (exclusive
                    ? UiStrings.t(" · 独占输出中 · 音量/DoP/DSD 设置")
                    : UiStrings.t(" · 已连接 · 点击开启或配置 USB 独占"));
        }
        sheet.option(UiStrings.t("2. 外接 DAC（独占输出）"), usbSub, exclusive, this::openUsbOutputSheet);

        // Mode 3: UPnP Cast
        String upnpSub = casting
                ? host.castingRouteSummary()
                : UiStrings.f("局域网投放 · %1$s · 进度拖动与歌词同步",
                        isUpnpUpsamplingEnabled(host) ? UiStrings.t("联动音乐台升频") : UiStrings.t("原文件直投"));
        sheet.option(UiStrings.t("3. UPnP 投放"), upnpSub, casting, this::openUpnpOutputSheet);

        // Mode 4: Bluetooth
        String btName = bt != null && bt.getProductName() != null ? bt.getProductName().toString() : "";
        String btSub = bt == null
                ? UiStrings.t("未连接蓝牙音频设备 · 可预设蓝牙 DVC 与编码精度")
                : (btName.isEmpty() ? UiStrings.t("蓝牙设备") : btName) + (isDvcEnabled(host, true)
                        ? String.format(Locale.ROOT, UiStrings.t(" · DVC %+.1f dB"), getDvcDb(host, true))
                        : UiStrings.t(" · DVC 与蓝牙解码设置"));
        sheet.option(UiStrings.t("4. 蓝牙输出"), btSub, btActive, () -> openBluetoothOutputSheet(bt));

        // Special Mode: RLNet PC Remote Control
        host.section(sheet.body, UiStrings.t("特殊链接模式"), null, null);
        sheet.option(UiStrings.t("RLNet 远控电脑"),
                UiStrings.t("完全接管 PC 端（专辑、音乐、网盘与流媒体全部直接使用电脑端）"),
                false, this::openRlNetTakeoverSheet);
        sheet.present();
    }

    private void addDvcControls(PlayerSheet sheet, boolean bluetooth) {
        PlayerUi ui = host.ui();
        boolean enabled = isDvcEnabled(host, bluetooth);
        double db = getDvcDb(host, bluetooth);
        boolean lockedByStudio = host.studioModeActive() || selected();

        sheet.option(UiStrings.t("DVC 精细数字音量"),
                lockedByStudio ? UiStrings.t("当前由音乐台独立音量或 USB 独占控制，DVC 自动让位（不重叠）")
                        : enabled ? String.format(Locale.ROOT, UiStrings.t("已启用 · 当前 %+.1f dB（绕开系统粗略阶梯）"), db)
                        : UiStrings.t("未启用 · 开启后由 64-bit DSP 精细调控输出电平"),
                enabled && !lockedByStudio, () -> {
                    setDvc(host, bluetooth, !enabled, db);
                    PlaybackService s = host.outputService();
                    if (s != null) s.reapplyDvc();
                    sheet.dismiss();
                    if (bluetooth) openBluetoothOutputSheet(bluetooth());
                    else openLocalOutputSheet();
                });

        if (enabled && !lockedByStudio) {
            LinearLayout sliderBox = ui.stack();
            sliderBox.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(10));
            sliderBox.setBackground(ui.box(ui.field, 12, true));
            LinearLayout top = ui.row();
            top.addView(ui.label(UiStrings.t("DVC 增益衰减"), 12, ui.muted, false), ui.weight());
            TextView valLabel = ui.label(String.format(Locale.ROOT, "%+.1f dB", db).replace('-', '−'), 13, ui.accent, true);
            top.addView(valLabel);
            sliderBox.addView(top);

            android.widget.SeekBar bar = new android.widget.SeekBar(host);
            bar.setMax(120);
            bar.setProgress(Math.max(0, Math.min(120, (int) Math.round((db + 60.0) * 2.0))));
            bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(android.widget.SeekBar seekBar, int p, boolean fromUser) {
                    if (!fromUser) return;
                    double cur = (p - 120) / 2.0;
                    valLabel.setText(String.format(Locale.ROOT, "%+.1f dB", cur).replace('-', '−'));
                }
                @Override public void onStartTrackingTouch(android.widget.SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(android.widget.SeekBar seekBar) {
                    double chosen = (seekBar.getProgress() - 120) / 2.0;
                    setDvc(host, bluetooth, true, chosen);
                    PlaybackService s = host.outputService();
                    if (s != null) s.reapplyDvc();
                }
            });
            sliderBox.addView(bar, ui.size(-1, 36));
            sheet.body.addView(sliderBox);
            ui.gap(sheet.body, 8);
        }
    }

    private void openLocalOutputSheet() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("本地输出设置"));
        host.hint(sheet.body, UiStrings.f("当前路由：%1$s · 扬声器与有线耳机默认共用本模式", sharedRouteLabel()));
        if (selected() || host.castActive()) {
            sheet.option(UiStrings.t("切回本地输出"), UiStrings.t("停止外接独占或投放，使用手机本机输出"), false, () -> {
                shared();
                if (host.castActive()) host.stopUpnpCast();
            });
        }
        addDvcControls(sheet, false);
        sheet.option(UiStrings.t("有损音频解码精度"), outputSettings.summaryLabel(), false, outputSettings::profiles);
        sheet.option(UiStrings.t("本机硬件规格与格式"), UiStrings.t("查看 Android 共享混音采样率与位深"), false, () -> {
            PlayerSheet specs = new PlayerSheet(host, UiStrings.t("本地输出规格"));
            sharedSpecs(specs, device(false));
            specs.present();
        });
        if (audio != null && !audio.isVolumeFixed()) {
            String level = UiStrings.f("%1$s / %2$s 格", audio.getStreamVolume(AudioManager.STREAM_MUSIC),
                    audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            sheet.option(UiStrings.t("系统媒体音量面板"), level, false, this::openSystemVolume);
        }
        sheet.option(UiStrings.t("系统播放诊断"), UiStrings.t("检测缓冲区欠载、卡顿或降频状态"), false, outputSettings::health);
        sheet.present();
    }

    private void openUsbOutputSheet() {
        List<UsbDevice> devices = UsbExclusive.devices(usbManager);
        PlaybackService service = host.outputService();
        boolean exclusive = selected();
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("外接 DAC · USB 独占"));
        if (devices.isEmpty()) {
            host.hint(sheet.body, UiStrings.t("未检测到外接 USB DAC。插入支持 UAC2 的外置解码器后，可在此一键开启独占直通、硬件音量、DoP 与原生 DSD。"));
            sheet.option(UiStrings.t("查看音频输出诊断页"), UiStrings.t("进入设备管理查看完整硬件信息"), false,
                    () -> host.navigate(MainActivity.DEVICES));
            sheet.present();
            return;
        }
        for (UsbDevice dev : devices) {
            boolean active = exclusive && service != null && dev.equals(service.usbExclusiveDevice());
            sheet.option(product(dev),
                    active ? UiStrings.t("USB 独占运行中 · 点击进入设备详情") : UiStrings.t("点击授予 USB 权限并启用独占直通"),
                    active, () -> {
                        if (active) deviceMenu(dev);
                        else request(dev, () -> {
                            PlaybackService s = host.outputService();
                            if (s != null) {
                                s.setUsbExclusive(dev);
                                host.refreshDevice();
                                host.refreshOutputIndicator();
                            }
                        });
                    });
            if (active && service != null) {
                boolean nativePlaying = host.playback() != null && host.playback().processingFacts.usbNativeDsdActive;
                if (!nativePlaying) {
                    sheet.option(UiStrings.t("独占音量（硬件/软件）"), volumeDescription(service), false, () -> gainMenu(dev));
                }
                dopOption(sheet, service, dev);
                if (service.usbNativeDsdAvailable()) {
                    sheet.option(UiStrings.t("原生 DSD 输出"),
                            service.usbNativeDsdRequested() ? UiStrings.t("已开启 · 使用 DAC 实体旋钮")
                                    : UiStrings.t("未开启 · 支持 DSF 直送与 PCM 转 DSD"),
                            service.usbNativeDsdRequested(), () -> nativeDsdMenu(dev));
                }
                sheet.option(UiStrings.t("查看 DAC 支持规格"), UsbExclusive.describe(dev), false, () -> specs(dev));
            }
        }
        if (exclusive) {
            sheet.option(UiStrings.t("退出 USB 独占，切回本地输出"), "", false, this::shared);
        }
        sheet.present();
    }

    private void openUpnpOutputSheet() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("UPnP 投放设置"));
        boolean casting = host.castActive();
        boolean upsampling = isUpnpUpsamplingEnabled(host);
        host.hint(sheet.body, casting
                ? UiStrings.f("正在投放：%1$s（已开启进度条拖动与歌词同步）", host.castingRouteSummary())
                : UiStrings.t("支持将当前播放或升频渲染后的高解析音频投放到局域网 DLNA/UPnP 设备，并实时同步进度与歌词。"));

        sheet.option(UiStrings.t("联动升频/音效输出"),
                upsampling ? UiStrings.t("已开启 · 按当前音乐台/听音风格渲染后高解析投放")
                        : UiStrings.t("已关闭 · 直接向接收端推送手机原始音频文件"),
                upsampling, () -> {
                    setUpnpUpsamplingEnabled(host, !upsampling);
                    sheet.dismiss();
                    openUpnpOutputSheet();
                });

        sheet.option(casting ? UiStrings.t("管理当前 UPnP 设备与接收端") : UiStrings.t("选择设备并开始 UPnP 投放"),
                UiStrings.t("扫描局域网接收端或手动输入设备地址"), false, host::openUpnpOutput);

        if (casting) {
            sheet.option(UiStrings.t("停止当前 UPnP 投放"), UiStrings.t("断开投放并回收临时音频流"), false, host::stopUpnpCast);
        }
        sheet.present();
    }

    private void openBluetoothOutputSheet(AudioDeviceInfo dev) {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("蓝牙输出设置"));
        FloatDecodePolicy.Profile profile = FloatDecodePolicy.output(host, dev);
        if (profile == null) profile = FloatDecodePolicy.categoryProfile(FloatDecodePolicy.BLUETOOTH);
        FloatDecodePolicy.Profile selectedProfile = profile;
        if (dev == null) {
            host.hint(sheet.body, UiStrings.t("当前未检测到已连接的蓝牙音频设备；连接后系统会自动切入蓝牙路由，此处预设的 DVC 与精度将自动生效。"));
        } else {
            CharSequence productName = dev.getProductName();
            host.line(sheet.body, "bluetooth", productName == null ? UiStrings.t("蓝牙设备") : productName.toString(),
                    UiStrings.t("已连接 · 送入 Android PCM 后由蓝牙栈协商编码"), null);
            sharedSpecs(sheet, dev);
        }
        if (selected() || host.castActive()) {
            sheet.option(UiStrings.t("切回系统/蓝牙输出"), UiStrings.t("退出 USB 独占或投放"), false, () -> {
                shared();
                if (host.castActive()) host.stopUpnpCast();
            });
        }
        addDvcControls(sheet, true);
        sheet.option(UiStrings.t("蓝牙有损音频解码精度"),
                profile.individual ? profile.label : UiStrings.t("蓝牙音频 · 按类型设置"),
                false, () -> { sheet.dismiss(); outputSettings.profile(selectedProfile); });
        if (dev != null) outputSettings.historyRow(sheet, profile);
        if (audio != null) {
            boolean fixed = audio.isVolumeFixed();
            String level = fixed ? UiStrings.t("系统固定音量（绝对音量）")
                    : UiStrings.f("%1$s / %2$s 格", audio.getStreamVolume(AudioManager.STREAM_MUSIC), audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            sheet.option(UiStrings.t("系统媒体音量"), level, false, fixed ? null : this::openSystemVolume);
        }
        sheet.present();
    }

    private void openRlNetTakeoverSheet() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("RLNet 远控电脑（特殊模式）"));
        host.hint(sheet.body, UiStrings.t("注意：连接并进入 RLNet 远控模式后，手机端将「完全接管电脑端 RLPlayer」——所有专辑、曲库、网盘（OpenList）及流媒体内容都将直接使用电脑端，本机曲库和本地播放引擎暂不参与混播。"));
        sheet.option(UiStrings.t("连接并完全接管 PC 端"), host.remoteSummary(), true, host::openRemote);
        host.section(sheet.body, UiStrings.t("辅助传输"), null, null);
        sheet.option(UiStrings.t("RLNet 手机音频投屏电脑"), UiStrings.t("将手机音频流实时送往电脑声卡/DAC"), false, host::castToComputer);
        sheet.option(UiStrings.t("手机接收电脑投放 WAV"), UiStrings.t("让电脑端向手机推流监听"), false, receive::show);
        sheet.present();
    }

    String usbLabel() {
        List<UsbDevice> devices = UsbExclusive.devices(usbManager);
        if (devices.size() == 1) return product(devices.get(0));
        if (devices.size() > 1) return UiStrings.f("已连接 %1$s 台 USB 音频设备", devices.size());
        AudioDeviceInfo device = device(true);
        return device == null ? UiStrings.t("未检测到 USB DAC")
                : UsbExclusive.cleanDisplayName(device.getProductName(), UiStrings.t("外接 USB DAC"));
    }

    private static String product(UsbDevice device) {
        String name = UsbExclusive.cleanDisplayName(device.getProductName(), "");
        return name.isEmpty() ? UsbExclusive.describe(device) : name;
    }

    void render(LinearLayout container) {
        PlayerUi ui = host.ui();
        LinearLayout page = host.scroll(container);
        host.heading(page, UiStrings.t("当前输出"));
        LinearLayout[] columns = host.columns(page, .95f);
        LinearLayout local = columns[0], choices = columns[1];
        LinearLayout card = ui.stack();
        card.setPadding(ui.dp(17), ui.dp(15), ui.dp(17), ui.dp(16));
        card.setBackground(ui.box(ui.panel, 16, true));
        LinearLayout head = ui.row();
        boolean exclusive = selected();
        PlayerUi.Icon speaker = ui.icon(exclusive ? "usb" : "speaker", ui.accent);
        speaker.setBackground(ui.box(ui.tint, 12, false));
        head.addView(speaker, ui.size(50, 50)); ui.gap(head, 13);
        LinearLayout names = ui.stack();
        names.addView(ui.label(exclusive ? UiStrings.t("USB 独占") : UiStrings.t("Android 系统输出"), 12, ui.accent, true)); ui.gap(names, 4);
        PlaybackService.State state = host.playback();
        routeName = ui.label("", 19, ui.ink, true); names.addView(routeName);
        head.addView(names, ui.weight()); card.addView(head);
        ui.gap(card, 15); ui.rule(card); ui.gap(card, 11);
        LinearLayout rates = ui.row();
        engineTitle = ui.label("", 11, ui.muted, false); engineValue = ui.label("", 15, ui.ink, true);
        outputTitle = ui.label("", 11, ui.muted, false); outputValue = ui.label("", 15, ui.ink, true);
        metric(rates, engineTitle, engineValue); metric(rates, outputTitle, outputValue);
        update(state);
        card.addView(rates); ui.click(card, UiStrings.t("查看信号链"), host::signalChain); local.addView(card);
        boolean hasUsb = !UsbExclusive.devices(usbManager).isEmpty();
        host.section(choices, UiStrings.t("输出切换与硬件规格"), null, null);
        host.line(choices, "listen", UiStrings.t("系统音频输出"),
                exclusive ? UiStrings.f("%1$s · 共享格式与系统音量", sharedRouteLabel())
                        : UiStrings.f("当前使用 · %1$s · 共享格式与系统音量", sharedRouteLabel()),
                () -> formats(false));
        host.line(choices, "usb", UiStrings.t("外接 USB DAC"),
                exclusive ? UiStrings.f("%1$s · 独占输出中", usbLabel())
                        : hasUsb ? UiStrings.f("%1$s · 点击开启独占或查看规格", usbLabel())
                        : UiStrings.f("%1$s · 插入 UAC2 解码器后可用", usbLabel()),
                () -> formats(true));
        AudioDeviceInfo wireless = bluetooth();
        CharSequence wirelessName = wireless == null ? null : wireless.getProductName();
        host.line(choices, "bluetooth", UiStrings.t("蓝牙音频"),
                wireless == null ? UiStrings.t("未连接")
                        : UiStrings.f("%1$s · 格式与系统音量", wirelessName == null ? UiStrings.t("蓝牙设备") : wirelessName.toString()),
                () -> bluetoothMenu(bluetooth()));
        host.line(choices,"device","录音与监听","本机或外部输入 · 定时 WAV", host.recorder::show);
        host.section(choices, UiStrings.t("网络与电脑"), null, null);
        host.line(choices, "pc", UiStrings.t("RLNet · 遥控电脑"), host.remoteSummary(), host::openRemote);
        host.line(choices, "cast", UiStrings.t("UPnP 投放"), UiStrings.t("播放手机音源 · 使用手机设置"),
                host::openUpnpOutput).setTag("cast-device-entry");
        LinearLayout computer = host.wide() ? local : choices;
        host.section(computer, UiStrings.t("音频解码与诊断"), null, null);
        host.line(computer, "device", UiStrings.t("有损音频解码精度"), outputSettings.summaryLabel(), outputSettings::profiles);
        host.line(computer, "chain", UiStrings.t("系统播放诊断"), UiStrings.t("查看是否慢放、卡顿或缓冲不足"), outputSettings::health);
    }

    void update(PlaybackService.State state) {
        outputSettings.updateHealth(state);
        if (dopSheet != null && !currentDopDevice(dopService, dopDevice)) dopSheet.dismiss();
        if (engineTitle == null) return;
        PlaybackService.ProcessingFacts f = state == null ? null : state.processingFacts;
        boolean exclusive = f != null && f.usbExclusive;
        PlaybackService active = host.outputService();
        set(routeName, exclusive && active != null ? active.usbExclusiveLabel()
                : state != null && state.outputDevice != null && !state.outputDevice.isEmpty()
                ? state.outputDevice : UiStrings.t("等待 Android 报告输出"));
        set(engineTitle, f != null && f.engineVerified ? UiStrings.t("引擎处理") : UiStrings.t("引擎目标"));
        set(engineValue, f != null && f.usbNativeDsdActive ? (f.sourceBits > 1 ? (f.usbDop ? UiStrings.t("PCM 转 DSD · DoP")
                : UiStrings.t("PCM 转原生 DSD")) : f.sourceRate == f.usbNativeDsdRate ? UiStrings.t("DSD 原速直送") : UiStrings.t("DSD 重调制")) : state == null || state.targetRate <= 0 ? UiStrings.t("待播放")
                : state.dsdMultiple > 0 ? "DSD" + state.dsdMultiple : MainActivity.rate(state.targetRate));
        set(outputTitle, exclusive ? UiStrings.t("USB 实际送出") : UiStrings.t("Android 接收"));
        if (exclusive) set(outputValue, f.usbCompletedFrames == 0 ? UiStrings.t("待播放")
                : usbOutputFormat(f));
        else set(outputValue, state == null || state.monitorRate <= 0 ? UiStrings.t("待播放")
                : MainActivity.rate(state.monitorRate) + (f != null && f.floatPlaybackBypass
                ? UiStrings.t(" · 32 位浮点") : f != null && f.monitorBits > 0 ? UiStrings.f(" · %1$s 位", f.monitorBits) : ""));
    }

    private static void set(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
    }

    private static String usbOutputFormat(PlaybackService.ProcessingFacts facts) {
        if (!facts.usbNativeDsdActive)
            return UiStrings.f("%1$s · PCM %2$s 位", MainActivity.rate(facts.usbRate), facts.usbBits);
        String dsd = SignalChainData.nativeDsdFormat(facts.usbNativeDsdRate);
        return facts.usbDop ? UiStrings.f("DoP · %1$s · %2$s 载波", dsd, MainActivity.rate(facts.usbRate))
                : UiStrings.f("原生 DSD · %1$s", dsd);
    }

    private void metric(LinearLayout row, TextView title, TextView value) {
        PlayerUi ui = host.ui();
        LinearLayout column = ui.stack();
        column.addView(title); ui.gap(column, 5);
        column.addView(value); row.addView(column, ui.weight());
    }

    private AudioDeviceInfo device(boolean usb) {
        AudioManager manager = host.getSystemService(AudioManager.class);
        if (manager == null) return null;
        AudioDeviceInfo speaker = null;
        for (AudioDeviceInfo dev : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = dev.getType();
            if (usb && (type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_ACCESSORY
                    || type == AudioDeviceInfo.TYPE_USB_HEADSET)) return dev;
            if (!usb && (type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES)) return dev;
            if (!usb && type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) speaker = dev;
        }
        return speaker;
    }

    private AudioDeviceInfo bluetooth() {
        AudioManager manager = host.getSystemService(AudioManager.class);
        if (manager == null) return null;
        PlaybackService service = host.outputService();
        FloatDecodePolicy.Route route = service == null ? FloatDecodePolicy.Route.UNKNOWN : service.sharedDecodeRoute();
        AudioDeviceInfo candidate = null;
        for (AudioDeviceInfo dev : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!FloatDecodePolicy.BLUETOOTH.equals(FloatDecodePolicy.category(dev.getType()))) continue;
            if (candidate == null) candidate = dev;
            FloatDecodePolicy.Profile profile = FloatDecodePolicy.output(host, dev);
            if (profile != null && profile.individual && route.profile != null && profile.id.equals(route.profile.id))
                return dev;
        }
        return candidate;
    }

    private void bluetoothMenu(AudioDeviceInfo dev) {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("蓝牙音频"));
        FloatDecodePolicy.Profile profile = FloatDecodePolicy.output(host, dev);
        if (profile == null) profile = FloatDecodePolicy.categoryProfile(FloatDecodePolicy.BLUETOOTH);
        FloatDecodePolicy.Profile selectedProfile = profile;
        if (dev == null) {
            host.hint(sheet.body, UiStrings.t("连接蓝牙耳机或音箱后，可查看 Android 提供的播放格式。"));
        } else {
            PlaybackService service = host.outputService();
            FloatDecodePolicy.Route route = service == null ? FloatDecodePolicy.Route.UNKNOWN : service.sharedDecodeRoute();
            boolean active = !host.remoteMode() && !host.castActive() && route.profile != null
                    && "reported".equals(route.source) && FloatDecodePolicy.BLUETOOTH.equals(route.profile.category)
                    && (!profile.individual || profile.id.equals(route.profile.id));
            CharSequence productName = dev.getProductName();
            host.line(sheet.body, "bluetooth", productName == null ? UiStrings.t("蓝牙设备") : productName.toString(),
                    active && profile.individual ? UiStrings.t("Android 当前播放路由")
                            : active ? UiStrings.t("当前经蓝牙播放 · 此设备身份未确认") : UiStrings.t("已连接 · 当前播放路由未确认"), null);
            sharedSpecs(sheet, dev);
            host.hint(sheet.body, UiStrings.t("这里显示送入 Android 的 PCM 规格。无线传输采用的编码由系统与耳机协商。"));
        }
        host.line(sheet.body, "device", UiStrings.t("此蓝牙设备的有损解码精度"),
                profile.individual ? profile.label : UiStrings.t("蓝牙音频 · 按类型设置"),
                () -> { sheet.dismiss(); outputSettings.profile(selectedProfile); });
        if (dev != null) outputSettings.historyRow(sheet, profile);
        if (audio != null) {
            boolean fixed = audio.isVolumeFixed();
            String level = fixed ? UiStrings.t("系统固定音量") : UiStrings.f("%1$s / %2$s 格", audio.getStreamVolume(AudioManager.STREAM_MUSIC), audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            host.line(sheet.body, null, UiStrings.t("系统媒体音量"), level,
                    fixed ? null : this::openSystemVolume);
            host.hint(sheet.body, fixed ? UiStrings.t("请用耳机或音箱的音量键。") :
                    UiStrings.t("点开系统音量面板，或按硬件音量键。蓝牙音量同步由 Android 与设备协商。"));
        }
        sheet.present();
    }

    private void openSystemVolume() {
        if (Build.VERSION.SDK_INT >= 29) {
            try { host.startActivity(new Intent(android.provider.Settings.Panel.ACTION_VOLUME)); return; }
            catch (android.content.ActivityNotFoundException | SecurityException unavailable) { /* Try standard settings. */ }
        }
        try { host.startActivity(new Intent(android.provider.Settings.ACTION_SOUND_SETTINGS)); }
        catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            host.toast(UiStrings.t("系统音量面板未提供，请使用设备的音量键"));
        }
    }

    void offerBitPerfectOutput() {
        PlaybackService service = host.outputService();
        List<UsbDevice> devices = UsbExclusive.devices(usbManager);
        if (service == null || devices.isEmpty()) return;
        if (devices.size() != 1 && !selected()) { formats(true); return; }
        UsbDevice dev = selected() ? service.usbExclusiveDevice() : devices.get(0);
        if (dev == null) return;
        if (selected() && service.usbExclusiveVolume() == 1f) return;
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("USB 位完美输出"));
        host.hint(sheet.body, UiStrings.f("%1$s 可绕过系统混音器。固定 0 dB 或兼容的 DAC 硬件音量可以保留 PCM 原始样本。", product(dev)));
        sheet.option(selected() ? UiStrings.t("设置独占音量") : UiStrings.t("连接并设置 USB 独占"), product(dev), false, () -> request(dev, () -> {
            if (!dev.equals(service.usbExclusiveDevice())) service.setUsbExclusive(dev);
            gainMenu(dev);
        }));
        sheet.option(UiStrings.t("保留当前输出"), "", false, () -> {});
        sheet.present();
    }

    void formats(boolean usb) {
        if (!usb) {
            PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("系统音频输出"));
            sheet.option(UiStrings.t("Android 系统输出"),
                    UiStrings.f("当前路由：%1$s · 由系统管理音量与混音，点击切回此输出", sharedRouteLabel()),
                    !selected(), this::shared);
            sharedSpecs(sheet, device(false));
            if (audio != null && !audio.isVolumeFixed()) {
                String level = UiStrings.f("%1$s / %2$s 格", audio.getStreamVolume(AudioManager.STREAM_MUSIC),
                        audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                host.line(sheet.body, null, UiStrings.t("系统媒体音量"), level, this::openSystemVolume);
            }
            host.hint(sheet.body, UiStrings.t("如需调整 MP3 / AAC / OGG 等有损音频的浮点解码偏好，请到「输出与设备 → 有损音频解码精度」设置。"));
            sheet.present();
            return;
        }
        List<UsbDevice> devices = UsbExclusive.devices(usbManager);
        if (devices.size() == 1) { deviceMenu(devices.get(0)); return; }
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("外接 USB DAC"));
        if (devices.isEmpty()) {
            host.hint(sheet.body, UiStrings.t("未检测到外接 USB DAC。接入支持 USB Audio Class 2 的解码器后，可在此或顶栏「输出」一键启用 USB 独占；未接入时播放器会自动使用本机系统输出。"));
            sheet.option(UiStrings.t("Android 系统输出"), UiStrings.t("当前正在使用 Android 音频路由"), !selected(), this::shared);
            if (device(true) != null) sharedSpecs(sheet, device(true));
        } else for (UsbDevice dev : devices) {
            sheet.option(product(dev), UsbExclusive.describe(dev), selected() && dev.equals(host.outputService().usbExclusiveDevice()), () -> deviceMenu(dev));
        }
        sheet.present();
    }

    private void deviceMenu(UsbDevice dev) {
        boolean active = selected() && dev.equals(host.outputService().usbExclusiveDevice());
        PlayerSheet sheet = new PlayerSheet(host, product(dev));
        sheet.option(UiStrings.t("USB 独占"), UiStrings.t("播放器直接向 DAC 送出音频，并核对设备时钟"), active, () -> request(dev, () -> {
            PlaybackService service = host.outputService();
            if (service != null) { service.setUsbExclusive(dev); host.refreshDevice(); deviceMenu(dev); }
        }));
        sheet.option(UiStrings.t("Android 系统输出"), UiStrings.t("与其他应用共享设备，音量由系统控制"), !selected(), this::shared);
        if (active) {
            PlaybackService service = host.outputService();
            boolean nativePlaying = host.playback() != null && host.playback().processingFacts.usbNativeDsdActive;
            if (nativePlaying) host.line(sheet.body, null, UiStrings.t("当前音量"), UiStrings.t("DSD · 使用 DAC 实体音量"), null);
            else sheet.option(UiStrings.t("独占音量设置"), volumeDescription(service), false, () -> gainMenu(dev));
            dopOption(sheet, service, dev);
            if (service.usbNativeDsdAvailable()) {
                sheet.option(UiStrings.t("原生 DSD"), service.usbNativeDsdRequested() ? UiStrings.t("本次连接已开启 · 原生播放时使用 DAC 旋钮")
                        : UiStrings.t("未开启 · 支持 DSF 直送和音乐台 PCM 转 DSD"), service.usbNativeDsdRequested(),
                        () -> nativeDsdMenu(dev));
            }
        }
        sheet.option(UiStrings.t("查看输出规格"), UiStrings.t("设备可选格式与正在使用的格式"), false, () -> specs(dev));
        sheet.present();
    }

    private void dopOption(PlayerSheet sheet, PlaybackService service, UsbDevice dev) {
        boolean enabled = service.dopRequested();
        sheet.option(UiStrings.t("DoP 封装输出"), enabled ? UiStrings.t("本次连接已开启 · 更改上限或关闭")
                : UiStrings.t("按 DAC 厂商说明确认 DoP 上限 · 仅本次连接"), enabled, () -> dopMenu(service, dev));
    }

    private boolean currentDopDevice(PlaybackService service, UsbDevice dev) {
        return !host.closed() && !host.remoteMode() && service != null && host.outputService() == service
                && service.usbExclusiveRequested() && dev.equals(service.usbExclusiveDevice()) && hasUsbAccess(dev);
    }

    private boolean hasUsbAccess(UsbDevice dev) {
        if (usbManager == null) return false;
        UsbDevice attached = usbManager.getDeviceList().get(dev.getDeviceName());
        return attached != null && attached.getDeviceId() == dev.getDeviceId()
                && attached.getVendorId() == dev.getVendorId() && attached.getProductId() == dev.getProductId()
                && usbManager.hasPermission(attached);
    }

    private List<UsbExclusive.Format> availableFormats(PlaybackService service, UsbDevice dev, boolean forDop) throws IOException {
        if (service != null && service.usbSessionActive() || !UsbPlaybackTarget.LANE.tryLock())
            return UsbExclusive.lastFormats(dev);
        try {
            return forDop ? UsbExclusive.dopFormats(usbManager, dev) : UsbExclusive.formats(usbManager, dev);
        } finally {
            UsbPlaybackTarget.LANE.unlock();
        }
    }

    private void dopMenu(PlaybackService service, UsbDevice dev) {
        if (!currentDopDevice(service, dev)) {
            host.toast(UiStrings.t("请先为当前 DAC 授权并启用 USB 独占。"));
            return;
        }
        if (dopSheet != null) dopSheet.dismiss();
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("DoP 封装输出"));
        dopSheet = sheet;
        dopService = service;
        dopDevice = dev;
        sheet.onDismiss(() -> {
            if (dopSheet == sheet) {
                dopSheet = null;
                dopService = null;
                dopDevice = null;
            }
        });
        renderDopMenu(sheet, service, dev, null, UiStrings.t("正在读取可用于 DoP 的 USB 载波档位…"));
        sheet.present();
        reader.execute(() -> {
            try {
                boolean active = service.usbSessionActive();
                List<UsbExclusive.Format> formats = availableFormats(service, dev, true);
                Set<Integer> carriers = DopWire.carriers(formats);
                String reason = active && carriers.isEmpty()
                        ? UiStrings.t("本次传输没有缓存的载波档位，请停止播放后重试。")
                        : UiStrings.t("当前连接没有可用的 DoP 载波档位。");
                main.post(() -> showDopResult(sheet, service, dev, carriers, reason));
            } catch (IOException | RuntimeException | LinkageError unavailable) {
                main.post(() -> showDopResult(sheet, service, dev, Collections.emptySet(),
                        UiStrings.t("无法读取当前 DAC 的载波档位，请检查连接后重试。")));
            }
        });
    }

    private void showDopResult(PlayerSheet sheet, PlaybackService service, UsbDevice dev, Set<Integer> carriers, String reason) {
        if (dopSheet != sheet || !sheet.showing()) return;
        if (!currentDopDevice(service, dev)) {
            sheet.dismiss();
            if (!host.closed()) host.toast(UiStrings.t("USB 连接已变化，请重新选择 DoP。"));
            return;
        }
        sheet.updateBody(() -> renderDopMenu(sheet, service, dev, carriers, reason));
    }

    private void renderDopMenu(PlayerSheet sheet, PlaybackService service, UsbDevice dev, Set<Integer> carriers, String reason) {
        sheet.body.removeAllViews();
        host.hint(sheet.body, UiStrings.f("%1$s · 请先查阅厂商说明并调低 DAC 的实体音量。只选择厂商明确支持的 DoP 最高档位。设置仅对本次 USB 连接有效。", product(dev)));
        host.hint(sheet.body, UiStrings.t("以下档位仅表示 USB 接口可提供相应载波。原生 DSD 或高采样率 PCM 规格无法证明 DAC 支持 DoP。"));
        if (service.dopRequested()) sheet.option(UiStrings.t("关闭 DoP"), "", false, () -> {
            if (currentDopDevice(service, dev)) {
                service.clearDop();
                host.refreshDevice();
                host.refreshOutputIndicator();
            } else host.toast(UiStrings.t("USB 连接已变化。"));
        });
        List<Integer> levels = carriers == null ? Collections.emptyList() : DopWire.levels(carriers);
        if (levels.isEmpty()) host.hint(sheet.body, reason);
        for (int level : levels) {
            sheet.option(UiStrings.f("确认 DoP 最高 DSD%1$s", level), "", false, () -> {
                if (!currentDopDevice(service, dev)) {
                    host.toast(UiStrings.t("USB 连接已变化，DoP 未启用。"));
                    return;
                }
                try {
                    service.setDop(dev, carriers, level);
                    host.refreshDevice();
                    host.refreshOutputIndicator();
                } catch (Exception unavailable) {
                    host.toast(UiStrings.t("当前 USB 连接无法启用所选 DoP 档位。"));
                }
            });
        }
        sheet.option(UiStrings.t("取消"), "", false, () -> {});
    }

    private void nativeDsdMenu(UsbDevice dev) {
        PlaybackService service = host.outputService();
        if (service == null || !dev.equals(service.usbExclusiveDevice())) return;
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("原生 DSD"));
        int level = UsbExclusive.nativeDsdRateSupported(dev, 44100 * 1024) ? 1024 : 512;
        host.hint(sheet.body, UiStrings.f("%1$s · 可请求双声道原生 DSD，最高 DSD%2$s。Bit-perfect 保留 DSF 原速。音乐台可把双声道 44.1 或 48 kHz 音源转为 DSD，MP3、AAC 会先解码。实际传输可在信号链查看。", product(dev), level));
        boolean enabled = service.usbNativeDsdRequested();
        sheet.option(UiStrings.t("PCM 监听"), UiStrings.t("可使用应用内数字音量与均衡器"), !enabled, () -> {
            if (dev.equals(service.usbExclusiveDevice()) && enabled) service.setUsbNativeDsd(false);
            deviceMenu(dev);
        });
        sheet.option(UiStrings.t("原生 DSD 输出"), UiStrings.t("DSF 直送或音乐台调制 · 使用 DAC 实体音量"), enabled, () -> {
            if (enabled) { deviceMenu(dev); return; }
            PlayerSheet confirm = new PlayerSheet(host, UiStrings.t("先调低 DAC 实体音量"));
            host.hint(confirm.body, UiStrings.t("原生 DSD 会绕过当前数字衰减。请先把 DAC 的实体音量调低。开启后播放保持暂停，由你开始试听。"));
            confirm.option(UiStrings.t("已调低实体音量，开启"), "", false, () -> {
                if (!dev.equals(service.usbExclusiveDevice()) || !service.usbNativeDsdAvailable()) {
                    host.toast(UiStrings.t("当前 DAC 已断开。"));
                    host.refreshDevice();
                    return;
                }
                try { service.setUsbNativeDsd(true); }
                catch (IllegalStateException busy) { host.toast(busy.getMessage()); }
                deviceMenu(dev);
            });
            confirm.option(UiStrings.t("取消"), "", false, () -> deviceMenu(dev));
            confirm.present();
        });
        sheet.present();
    }

    static String gainLabel(float gain) {
        if (gain <= 0) return UiStrings.t("静音");
        int db = (int)Math.round(20 * Math.log10(gain));
        return db == 0 ? UiStrings.t("0 dB · 原电平") : String.format(Locale.ROOT, "%d dB", db).replace('-', '−');
    }

    static String volumeDescription(PlaybackService service) {
        String mode = service.usbVolumeMode();
        return "digital".equals(mode) ? UiStrings.f("数字衰减 · %1$s", gainLabel(service.usbExclusiveVolume()))
                : volumeModeLabel(mode);
    }

    private static String volumeModeLabel(String mode) {
        if ("hardware".equals(mode)) return UiStrings.t("DAC 硬件音量");
        if ("fixed".equals(mode)) return UiStrings.t("固定 0 dB");
        return UiStrings.t("数字衰减");
    }

    private void gainMenu(UsbDevice dev) {
        PlaybackService service = host.outputService();
        if (service == null) return;
        PlayerSheet waiting = new PlayerSheet(host, UiStrings.t("独占音量设置"));
        host.hint(waiting.body, UiStrings.t("正在读取 DAC 音量能力…"));
        waiting.present();
        service.inspectUsbHardwareVolume(dev, (info, reason) -> {
            if (host.closed() || !waiting.showing() || !dev.equals(service.usbExclusiveDevice())) return;
            waiting.dismiss();
            PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("独占音量设置"));
            String mode = service.usbVolumeMode();
            if (!mode.equals(service.savedUsbVolumeMode()))
                host.hint(sheet.body, UiStrings.f("上次选择 %1$s。重新连接后先使用安全数字衰减。", volumeModeLabel(service.savedUsbVolumeMode())));
            sheet.option(UiStrings.t("数字衰减"), gainLabel(service.usbExclusiveVolume()), mode.equals("digital"),
                    () -> digitalGainMenu(dev));
            if (info == null) {
                host.hint(sheet.body, UiStrings.f("此输出无法控制硬件音量。%1$s", (reason.isEmpty() ? "" : "\n" + reason)));
            } else {
                sheet.option(UiStrings.t("DAC 硬件音量"), hardwareDb(info.reading.current)
                                + (mode.equals("hardware") ? UiStrings.t(" · 读取自 DAC") : UiStrings.t(" · 接替当前数字衰减")),
                        mode.equals("hardware"), () -> {
                            if (mode.equals("hardware")) hardwareGainMenu(dev, info);
                            else service.changeUsbVolumeMode(dev, "hardware", null, error -> {
                                if (!error.isEmpty()) host.toast(error);
                                else gainMenu(dev);
                            });
                        });
            }
            sheet.option(UiStrings.t("固定 0 dB"), UiStrings.t("保留原电平，由 DAC 或功放调节"), mode.equals("fixed"), () ->
                    host.dialog().setTitle(UiStrings.t("使用固定 0 dB"))
                            .setMessage(UiStrings.t("请暂停播放，并先调低 DAC 或功放音量。确认后，下次播放将以原电平送出。"))
                            .setPositiveButton(UiStrings.t("确认使用"), (dialog, which) ->
                                    service.changeUsbVolumeMode(dev, "fixed", null, error -> {
                                        if (!error.isEmpty()) host.toast(error);
                                        else deviceMenu(dev);
                                    }))
                            .setNegativeButton(UiStrings.t("取消"), null).show());
            sheet.present();
        });
    }

    private void digitalGainMenu(UsbDevice dev) {
        PlaybackService service = host.outputService();
        if (service == null) return;
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("数字衰减"));
        for (int db : new int[]{-90, -60, -42, -30, -24, -18, -12, -6}) {
            float value = (float) Math.pow(10, db / 20.0);
            sheet.option(gainLabel(value), "", service.usbVolumeMode().equals("digital")
                    && Math.abs(service.usbExclusiveVolume() - value) < .0001f, () -> {
                if (!dev.equals(service.usbExclusiveDevice())) return;
                service.setUsbExclusiveVolume(value);
                deviceMenu(dev);
            });
        }
        sheet.option(UiStrings.t("静音"), "", service.usbExclusiveVolume() == 0, () -> {
            if (!dev.equals(service.usbExclusiveDevice())) return;
            service.setUsbExclusiveVolume(0);
            deviceMenu(dev);
        });
        sheet.present();
    }

    private void hardwareGainMenu(UsbDevice dev, UsbExclusive.VolumeInfo info) {
        PlaybackService service = host.outputService();
        if (service == null) return;
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("DAC 硬件音量"));
        host.hint(sheet.body, UiStrings.f("当前 %1$s。暂停后可调节。", hardwareDb(info.reading.current)));
        for (UsbHardwareVolume.Range range : info.reading.ranges) {
            host.hint(sheet.body, UiStrings.f("%1$s 至 %2$s%3$s", hardwareDb(range.min), hardwareDb(range.max), (range.step > 0 ? UiStrings.f(" · 步进 %1$s", hardwareDb(range.step)) : UiStrings.t(" · DAC 未声明固定步进"))));
        }
        for (int delta : new int[]{-1536, -768, 768, 1536}) {
            try {
                int value = info.reading.floor(Math.min(0, info.reading.current + delta));
                if (value == info.reading.current || Integer.signum(value - info.reading.current) != Integer.signum(delta))
                    continue;
                sheet.option(hardwareDb(value), "", false, () ->
                        service.changeUsbVolumeMode(dev, "hardware", value, error -> {
                            if (!error.isEmpty()) host.toast(error);
                            else gainMenu(dev);
                        }));
            } catch (java.io.IOException outside) { /* DAC has no value in this direction. */ }
        }
        sheet.present();
    }

    private static String hardwareDb(int value) {
        return String.format(Locale.ROOT, "%.2f dB", value / 256.0).replace('-', '−');
    }

    private void shared() {
        PlaybackService service = host.outputService();
        if (service != null) { service.setUsbExclusive(null); host.refreshDevice(); host.refreshOutputIndicator(); }
    }

    private void request(UsbDevice dev, Runnable granted) {
        SettingsNavigation settings = host.settingsDeviceContext();
        access.request(dev, ok -> {
            if (host.closed() || settings != null && host.settingsDeviceContext() != settings) return;
            if (ok) granted.run();
            else host.dialog().setTitle(UiStrings.t("USB 设备未授权")).setMessage(UiStrings.t("重新打开外接 DAC，选择 USB 独占后可以再次授权。")).setPositiveButton(UiStrings.t("知道了"), null).show();
        });
    }

    private void specs(UsbDevice dev) {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("输出规格"));
        host.line(sheet.body, "usb", product(dev), UsbExclusive.describe(dev), null);
        PlaybackService.State state = host.playback();
        PlaybackService service = host.outputService();
        if (state != null && state.processingFacts.usbExclusive && service != null && dev.equals(service.usbExclusiveDevice())) {
            PlaybackService.ProcessingFacts f = state.processingFacts;
            host.line(sheet.body, null, UiStrings.t("USB 实际送出"), f.usbCompletedFrames == 0 ? UiStrings.t("等待播放数据")
                    : usbOutputFormat(f), null);
            sheet.option(UiStrings.t("传输详情"), UiStrings.t("时钟回读、缓冲和已完成的音频帧"), false, () -> diagnostics(dev));
        }
        if (hasUsbAccess(dev)) {
            android.widget.TextView available = host.ui().label(UiStrings.t("正在读取 DAC 支持的格式…"), 13, host.ui().copy, false);
            available.setPadding(0, host.ui().dp(8), 0, host.ui().dp(14)); sheet.body.addView(available);
            reader.execute(() -> {
                String summary;
                try {
                    List<UsbExclusive.Format> formats = availableFormats(service, dev, false);
                    java.util.SortedMap<Integer, TreeSet<Integer>> reported = new java.util.TreeMap<>(), candidates = new java.util.TreeMap<>();
                    boolean limited = false;
                    for (UsbExclusive.Format f : formats) {
                        if (f.blockedPcm()) {
                            limited = true;
                            continue;
                        }
                        if (f.channels == 2)
                            (f.clockVerified ? reported : candidates).computeIfAbsent(f.bits, ignored -> new TreeSet<>()).add(f.rate);
                    }
                    StringBuilder lines = new StringBuilder();
                    appendFormats(lines, UiStrings.t("DAC 声明的双声道 PCM"), reported);
                    appendFormats(lines, UiStrings.t("USB 接口候选 · 播放时核对时钟"), candidates);
                    if (lines.length() == 0) lines.append(UiStrings.t("等待 DAC 提供可协商的 PCM 格式。"));
                    if (limited) lines.append("\n\n").append(ZiSanPcmPolicy.USE_HIGHEST_PCM24
                            ? UiStrings.t("此 ZiSan 固件的最高采样率 PCM 仅启用 24 位档。音乐台优先使用该档。16 位音源在原采样率下无损装入 24 位容器。")
                            : UiStrings.t("此 ZiSan 固件的两个最高 PCM 采样率已停用。音乐台会选择同系列的较低采样率；需要保留最高原采样率的曲目会停止播放。"));
                    summary = lines.toString();
                } catch (IOException | RuntimeException e) { summary = UiStrings.f("读取 DAC 规格失败 · %1$s", e.getMessage()); }
                final String text = summary;
                main.post(() -> {
                    if (!host.closed() && sheet.showing()) available.setText(hasUsbAccess(dev)
                            ? text : UiStrings.t("所选 USB DAC 已断开。"));
                });
            });
        } else sheet.option(UiStrings.t("读取 DAC 支持的格式"), UiStrings.t("首次读取需要授权此 USB 设备"), false, () -> request(dev, () -> specs(dev)));
        FloatDecodePolicy.Profile profile = FloatDecodePolicy.usbProfile(host, dev);
        outputSettings.historyRow(sheet, profile);
        AudioDeviceInfo shared = device(true);
        if (shared != null && VerifiedOutputFormats.individual(profile)) {
            FloatDecodePolicy.Profile matching = FloatDecodePolicy.output(host, shared);
            if (matching != null && matching.id.equals(profile.id)) sharedSpecs(sheet, shared);
        }
        sheet.present();
    }

    private static void appendFormats(StringBuilder lines, String title, java.util.SortedMap<Integer, TreeSet<Integer>> formats) {
        if (formats.isEmpty()) return;
        if (lines.length() > 0) lines.append("\n\n");
        lines.append(title);
        formats.forEach((bits, rates) -> lines.append("\n").append(bits).append(UiStrings.t(" 位   "))
                .append(String.join(" / ", rates.stream().map(MainActivity::rate).toArray(String[]::new))));
    }

    private void diagnostics(UsbDevice dev) {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("USB 传输详情"));
        host.line(sheet.body, "usb", product(dev), UiStrings.t("USB 独占"), null);
        TextView value = host.ui().label("", 14, host.ui().ink, false);
        value.setLineSpacing(host.ui().dp(4), 1);
        value.setPadding(0, host.ui().dp(14), 0, host.ui().dp(12));
        sheet.body.addView(value);
        Runnable refresh = new Runnable() {
            @Override public void run() {
                if (!sheet.showing() || host.closed()) return;
                PlaybackService service = host.outputService();
                PlaybackService.State state = host.playback();
                String detail = UiStrings.t("等待这台 DAC 的音频传输。");
                if (state != null && service != null && dev.equals(service.usbExclusiveDevice())) {
                    PlaybackService.ProcessingFacts f = state.processingFacts;
                    if (f.usbSessionActive && !f.usbStats.isEmpty()) {
                        try {
                            org.json.JSONObject s = new org.json.JSONObject(f.usbStats);
                            long completed = s.getLong("completedFrames");
                            long pending = Math.max(0, s.getLong("submittedFrames") - completed);
                            int hz = s.getInt("clockRate");
                            long drains = VerifiedOutputFormats.outputQueueDrains(s);
                            String alternate = "";
                            int kernelAlt = s.optInt("kernelAlt", -1);
                            if (kernelAlt > 0 && "kernel".equals(s.optString("altVerifiedBy"))) {
                                alternate = UiStrings.f("\n接口档位   系统确认 %1$s", kernelAlt);
                                if (!s.isNull("altReadback") && s.optInt("altReadback") != kernelAlt)
                                    alternate += UiStrings.f(" · DAC 查询返回 %1$s", s.optInt("altReadback"));
                            } else if ("set-interface-feedback".equals(s.optString("altVerifiedBy"))
                                    && VerifiedOutputFormats.alternateConfirmed(s)) {
                                alternate = UiStrings.f("\n接口档位   %1$s（传输已确认）", s.optInt("alt"))
                                        + UiStrings.f(" · DAC 查询返回 %1$s", s.optInt("altReadback"));
                            } else if ("set-interface-pending".equals(s.optString("altVerifiedBy"))) {
                                alternate = UiStrings.t("\n接口档位   等待传输确认");
                            }
                            String sent = f.usbDop ? UiStrings.f("%1$s 载波帧", completed)
                                    : f.usbNativeDsdActive ? UiStrings.f("%1$s DSD 传输帧", completed)
                                    : UiStrings.f("%1$s PCM 帧", completed);
                            detail = UiStrings.f("DAC 时钟   %1$s\n接口格式   %2$s%3$s\n传输中缓冲   %4$s\nUSB 已完成   %5$s\n音频传输错误   %6$s 次\n应用供给欠载   %7$s 次\nUSB 发送队列空过   %8$s",
                                    s.optBoolean("clockVerified") ? MainActivity.rate(hz) : UiStrings.t("待回读"),
                                    usbOutputFormat(f), alternate,
                                    hz > 0 ? Math.round(1000.0 * pending / hz) + " ms" : UiStrings.t("待回读"),
                                    sent, s.getLong("errors"), f.usbUnderruns,
                                    drains < 0 ? UiStrings.t("次数未知") : UiStrings.f("%1$s 次", drains));
                        } catch (org.json.JSONException incomplete) { detail = UiStrings.t("等待本次传输统计。"); }
                    }
                }
                set(value, detail);
                value.postDelayed(this, 450);
            }
        };
        sheet.onDismiss(() -> value.removeCallbacks(refresh));
        sheet.present();
        refresh.run();
    }

    private void sharedSpecs(PlayerSheet sheet, AudioDeviceInfo device) {
        if (device == null) { host.hint(sheet.body, UiStrings.t("Android 尚未报告输出规格。")); return; }
        String[] rates = Arrays.stream(device.getSampleRates()).filter(rate -> rate > 0).sorted().distinct().mapToObj(MainActivity::rate).toArray(String[]::new);
        host.line(sheet.body, null, UiStrings.t("Android 报告的共享采样率"), rates.length == 0 ? UiStrings.t("由系统协商") : String.join("  /  ", rates), null);
        LinkedHashSet<String> encodings = new LinkedHashSet<>();
        for (int value : device.getEncodings()) {
            switch (value) {
                case AudioFormat.ENCODING_PCM_16BIT: encodings.add(UiStrings.t("16 位")); break;
                case AudioFormat.ENCODING_PCM_24BIT_PACKED: encodings.add(UiStrings.t("24 位")); break;
                case AudioFormat.ENCODING_PCM_32BIT: encodings.add(UiStrings.t("32 位")); break;
                case AudioFormat.ENCODING_PCM_FLOAT: encodings.add(UiStrings.t("浮点 PCM")); break;
                default: break;
            }
        }
        host.line(sheet.body, null, UiStrings.t("Android 共享 PCM"), encodings.isEmpty() ? UiStrings.t("由系统协商") : String.join("  /  ", encodings), null);
    }
}

