package org.rlplayer.android;

import android.media.AudioDeviceInfo;

/** A label derived only from the output device reported by the active Android sink. */
final class RoutedAudioDevice {
    static final RoutedAudioDevice UNKNOWN = new RoutedAudioDevice(-1, AudioDeviceInfo.TYPE_UNKNOWN, "", "", new int[0], null);

    final int id;
    final int type;
    private final String kind, productName;
    final int[] advertisedRates;
    final AudioDeviceInfo device;

    private RoutedAudioDevice(int id, int type, String kind, String productName, int[] advertisedRates, AudioDeviceInfo device) {
        this.id = id;
        this.type = type;
        this.kind = kind;
        this.productName = productName;
        this.advertisedRates = advertisedRates;
        this.device = device;
    }

    String label() {
        String category = UiStrings.t(kind);
        return productName.isEmpty() ? category : category + " · " + productName;
    }

    static RoutedAudioDevice update(RoutedAudioDevice previous, AudioDeviceInfo device) {
        if (device == null) return UNKNOWN;
        int id = device.getId();
        int type = device.getType();
        if (previous.id == id && previous.type == type) return previous;

        String kind;
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
                kind = "内置扬声器"; break;
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
                kind = "内置听筒"; break;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                kind = "有线耳机"; break;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
                kind = "USB 音频"; break;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_BLE_BROADCAST:
                kind = "蓝牙"; break;
            case AudioDeviceInfo.TYPE_HEARING_AID:
                kind = "助听设备"; break;
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case AudioDeviceInfo.TYPE_HDMI_EARC:
                kind = "HDMI"; break;
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_AUX_LINE:
                kind = "模拟线路输出"; break;
            case AudioDeviceInfo.TYPE_LINE_DIGITAL:
                kind = "数字线路输出"; break;
            default:
                kind = "Android 音频输出";
        }
        CharSequence product = device.getProductName();
        String name = product == null ? "" : product.toString().trim();
        return new RoutedAudioDevice(id, type, kind, name, device.getSampleRates(), device);
    }
}
