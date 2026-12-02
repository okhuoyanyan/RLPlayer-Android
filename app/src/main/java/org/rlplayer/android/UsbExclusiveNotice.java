package org.rlplayer.android;

/** Presentation for the specific native failure to claim an already occupied interface. */
final class UsbExclusiveNotice {
    private static final String OCCUPIED = "USB 音频接口已被其它进程或驱动占用";

    private UsbExclusiveNotice() {}

    static boolean occupied(String diagnostic) {
        return diagnostic != null && (diagnostic.contains(OCCUPIED)
                || diagnostic.contains(UiStrings.t(OCCUPIED)));
    }

    static String diagnostic(String message) {
        if (message == null) return "";
        return message.contains(OCCUPIED) ? message.replace(OCCUPIED, UiStrings.t(OCCUPIED))
                : UiStrings.nativeError(UiStrings.t(message));
    }

    static String guidance() {
        return UiStrings.t("先在其他播放器释放 USB 独占，再重新连接 DAC 后重试。");
    }
}
