package org.rlplayer.android;

import android.app.PendingIntent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** UAC2 PCM sent to the explicitly selected USB device. */
public final class UsbExclusive {
    private static UsbDevice lastDevice;
    private static List<Format> lastFormats = Collections.emptyList();
    static synchronized List<Format> lastFormats(UsbDevice device) {
        return lastDevice != null && device != null && device.equals(lastDevice)
                && device.getDeviceId() == lastDevice.getDeviceId()
                && device.getVendorId() == lastDevice.getVendorId() && device.getProductId() == lastDevice.getProductId()
                ? lastFormats : Collections.emptyList();
    }

    static synchronized void clearLastFormats() {
        lastDevice = null; lastFormats = Collections.emptyList();
    }
    private static final int[] RATES = {44100, 48000, 88200, 96000, 176400, 192000,
            352800, 384000, 705600, 768000, 1411200, 1536000, 2822400, 3072000};

    public static List<UsbDevice> devices(UsbManager manager) {
        if (manager == null) return Collections.emptyList();
        List<UsbDevice> devices = new ArrayList<>();
        for (UsbDevice device : manager.getDeviceList().values()) {
            for (int i = 0; i < device.getInterfaceCount(); ++i) {
                UsbInterface iface = device.getInterface(i);
                if (iface.getInterfaceClass() == 1 && iface.getInterfaceSubclass() == 2
                        && iface.getInterfaceProtocol() == 0x20) {
                    devices.add(device);
                    break;
                }
            }
        }
        return devices;
    }

    static String cleanDisplayName(CharSequence name, String fallback) {
        if (name == null) return fallback;
        String text = name.toString();
        int nul = text.indexOf('\0');
        if (nul >= 0) text = text.substring(0, nul);
        text = text.replaceAll("\\p{Cc}", "")
                .replaceAll("^\\p{Z}+|\\p{Z}+$", "");
        return text.isEmpty() ? fallback : text;
    }

    public static String describe(UsbDevice device) {
        return cleanDisplayName(device.getProductName(), "USB Audio") + String.format(Locale.ROOT,
                " · %04x:%04x", device.getVendorId(), device.getProductId());
    }

    public static void requestPermission(UsbManager manager, UsbDevice device, PendingIntent result) {
        manager.requestPermission(device, result);
    }

    public static final class Format {
        public final int rate, channels, bits;
        public final boolean clockVerified;
        final boolean knownZiSanFirmware;
        private final Alternate alternate;

        private Format(int rate, Alternate alternate, boolean verified, boolean knownZiSanFirmware) {
            this.rate = rate;
            this.alternate = alternate;
            channels = alternate.channels;
            bits = alternate.bits;
            clockVerified = verified;
            this.knownZiSanFirmware = knownZiSanFirmware;
        }

        int[] endpointDescription(boolean zisan){
            return alternate.values(zisan);
        }

        boolean blockedPcm() {
            return ZiSanPcmPolicy.blocksNativePcm(knownZiSanFirmware, rate, alternate.rawDsd, alternate.alternative);
        }

        boolean dopCarrier() {
            return alternate.pcm && !alternate.rawDsd
                    && DopWire.supportsCarrier(rate, channels, bits, clockVerified, blockedPcm());
        }

        boolean allowedForStudio(int requestedRate) {
            return !blockedPcm() && ZiSanPcmPolicy.allowedForStudio(
                    knownZiSanFirmware, requestedRate, rate, bits, alternate.alternative);
        }
    }

    public static List<Format> formats(UsbManager manager, UsbDevice device) throws IOException {
        return reportedFormats(manager, device, false);
    }

    static List<Format> dopFormats(UsbManager manager, UsbDevice device) throws IOException {
        return reportedFormats(manager, device, true);
    }

    private static List<Format> reportedFormats(UsbManager manager, UsbDevice device, boolean claimForDop) throws IOException {
        UsbDeviceConnection connection = connect(manager, device);
        try {
            byte[] descriptor = connection.getRawDescriptors();
            List<Format> supported = Collections.unmodifiableList(formats(connection, 0, ziSan(device), descriptor,
                    ZiSanPcmPolicy.matches(device.getVendorId(), device.getProductId(), descriptor), claimForDop));
            synchronized (UsbExclusive.class) { lastDevice = device; lastFormats = supported; }
            return supported;
        } finally { connection.close(); }
    }

    private static UsbDeviceConnection connect(UsbManager manager, UsbDevice device) throws IOException {
        if (manager == null || device == null || !manager.hasPermission(device))
            throw new IOException(UiStrings.t("尚未授权访问所选 USB DAC"));
        UsbDevice attached = manager.getDeviceList().get(device.getDeviceName());
        if (attached == null || attached.getDeviceId() != device.getDeviceId()
                || attached.getVendorId() != device.getVendorId() || attached.getProductId() != device.getProductId())
            throw new IOException(UiStrings.t("所选 USB DAC 已断开"));
        UsbDeviceConnection connection = manager.openDevice(attached);
        if (connection == null) throw new IOException(UiStrings.t("无法打开所选 USB DAC"));
        return connection;
    }

    private static List<Format> formats(UsbDeviceConnection connection, int rawFeedback, boolean ziSan,
                                         byte[] descriptors, boolean knownZiSanFirmware, boolean claimForDop) throws IOException {
        if (descriptors == null) throw new IOException(UiStrings.t("无法读取 USB 配置描述符"));
        byte[] config = new byte[1];
        int configuration = connection.controlTransfer(0x80, 8, 0, 0, config, 1, 250) == 1 ? config[0] & 255 : 0;
        int microframes = UsbExclusiveNative.speed(connection.getFileDescriptor());
        Map<Integer, byte[]> ranges = new LinkedHashMap<>();
        List<Format> formats = new ArrayList<>();
        for (Alternate candidate : parse(descriptors)) {
            if (candidate.rawDsd != (rawFeedback != 0) || (rawFeedback != 0
                    && (candidate.alternative != 4 || candidate.channels != 2 || candidate.bits != 32
                    || candidate.stream != 1 || candidate.out != 1 || candidate.feedback != rawFeedback))) continue;
            if (configuration != 0 && candidate.configuration != configuration) continue;
            int packetsPerSecond = microframes >> (candidate.interval - 1);
            int key = candidate.configuration << 16 | candidate.control << 8 | candidate.clock;
            byte[] range = ranges.get(key);
            if (range == null) {
                range = rateRange(connection, candidate);
                if (range.length == 0 && claimForDop) {
                    // Android's audio driver can own the clock interface. Read GET_RANGE
                    // on the same USB file while claimed, without setting an alt or clock.
                    long probe = UsbExclusiveNative.claimClockControl(connection.getFileDescriptor(),
                            candidate.control, candidate.stream);
                    try {
                        range = rateRange(connection, candidate);
                    } finally {
                        UsbExclusiveNative.close(probe);
                    }
                }
                ranges.put(key, range);
            }
            for (int rate : RATES) {
                if (rate > 1536000 && (rawFeedback != 0 || range.length == 0)) continue;
                long neededFrames = (rate + packetsPerSecond - 1L) / packetsPerSecond;
                if (neededFrames * candidate.channels * candidate.subslot > candidate.outPacket
                        || (range.length != 0 ? !inRange(rate, range) : rate > 768000 && !ziSan)) continue;
                formats.add(new Format(rate, candidate, range.length != 0, knownZiSanFirmware));
            }
        }
        return formats;
    }

    private static byte[] rateRange(UsbDeviceConnection connection, Alternate alt) {
        byte[] header = new byte[2];
        int index = alt.clock << 8 | alt.control;
        if (connection.controlTransfer(0xa1, 2, 0x100, index, header, header.length, 250) != 2) {
            // Some UAC2 firmwares decline the length-only request for a single range.
            byte[] one = new byte[14];
            return connection.controlTransfer(0xa1, 2, 0x100, index, one, one.length, 250) == one.length
                    && le(one, 0, 2) == 1 ? one : new byte[0];
        }
        int count = le(header, 0, 2);
        if (count < 1 || count > 1024) return new byte[0];
        byte[] values = new byte[2 + count * 12];
        int read = connection.controlTransfer(0xa1, 2, 0x100, index, values, values.length, 250);
        return read == values.length && le(values, 0, 2) == count ? values : new byte[0];
    }

    private static boolean inRange(int rate, byte[] ranges) {
        for (int i = 2; i + 12 <= ranges.length; i += 12) {
            int lo = le(ranges, i, 4), hi = le(ranges, i + 4, 4), step = le(ranges, i + 8, 4);
            if (lo > 0 && rate >= lo && rate <= hi && (step == 0 || (step > 0 && (rate - lo) % step == 0))) return true;
        }
        return false;
    }

    public static Session open(UsbManager manager, UsbDevice device, int rate, int channels, int bits) throws IOException {
        return open(manager, device, rate, channels, bits, 0, false, false);
    }

    static Session openSourcePcm(UsbManager manager, UsbDevice device, int rate, int channels, int bits,
                                 boolean compatibility) throws IOException {
        return open(manager, device, rate, channels, bits, 0, compatibility, false);
    }

    static boolean zisanPcm16In32(boolean knownFirmware, int rate, int channels, int bits) {
        return knownFirmware && channels == 2 && bits == 16 && (rate == 44100 || rate == 48000);
    }

    static Session openNativeDsd(UsbManager manager, UsbDevice device, int dsdRate) throws IOException {
        if (!nativeDsdRateSupported(device, dsdRate))
            throw new IOException(UiStrings.t("此 USB DAC 没有已知的原生 DSD 档位可用于当前位率"));
        return open(manager, device, dsdRate / 32, 2, 32, nativeDsdFeedback(device), false, false);
    }

    static Session openDop(UsbManager manager, UsbDevice device, int dsdRate, DopWire.Connection consent) throws IOException {
        if (consent == null || !consent.matches(device) || !consent.allows(dsdRate))
            throw new IOException(UiStrings.t("本次 USB 连接未启用音源所需的 DoP 档位"));
        return open(manager, device, dsdRate / 16, 2, 0, 0, false, true);
    }

    private static boolean ziSan(UsbDevice device) {
        return device != null && device.getVendorId() == 0x152a && device.getProductId() == 0x8807;
    }

    static boolean possibleZiSanHighRatePcm(UsbDevice device, int rate) {
        return ziSan(device) && (rate == 1411200 || rate == 1536000);
    }

    // These raw variants use the same ALSA DSD_U32_BE packing,
    // with different explicit asynchronous feedback endpoints.
    static int nativeDsdFeedback(UsbDevice device) {
        if (device == null) return 0;
        if (device.getVendorId() == 0x2fc6 && device.getProductId() == 0xf0b5) return 0x81;
        if (ziSan(device)) return 0x82;
        return 0;
    }

    static boolean nativeDsdRateSupported(UsbDevice device, int rate) {
        int feedback = nativeDsdFeedback(device);
        return feedback != 0 && (nativeDsdRateSupported(rate)
                || feedback == 0x82 && (rate == 45158400 || rate == 49152000));
    }

    static boolean nativeDsdRateSupported(int rate) {
        return rate == 2822400 || rate == 3072000 || rate == 5644800 || rate == 6144000
                || rate == 11289600 || rate == 12288000 || rate == 22579200 || rate == 24576000;
    }

    static final class VolumeInfo {
        final int index;
        final UsbHardwareVolume.Reading reading;
        VolumeInfo(int index, UsbHardwareVolume.Reading reading) {
            this.index = index;
            this.reading = reading;
        }
    }

    private static UsbHardwareVolume.Control volumeControl(UsbDeviceConnection connection) {
        return (type, request, value, index, data) ->
                connection.controlTransfer(type, request, value, index, data, data.length, 300);
    }

    static VolumeInfo probeVolume(UsbManager manager, UsbDevice device) throws IOException {
        return volumeOnDevice(manager, device, null, null);
    }

    static VolumeInfo volumeOnDevice(UsbManager manager, UsbDevice device, Float replaceGain, Integer requested)
            throws IOException {
        UsbDeviceConnection connection = connect(manager, device);
        try {
            int index = -1;
            byte[] configuration = new byte[1];
            if (connection.controlTransfer(0x80, 8, 0, 0, configuration, 1, 300) != 1)
                throw new IOException(UiStrings.t("无法读取 DAC 活动配置"));
            int active = configuration[0] & 255;
            byte[] descriptors = connection.getRawDescriptors();
            for (Alternate alt : parse(descriptors)) {
                if (alt.configuration != active || !alt.pcm) continue;
                int feature = UsbHardwareVolume.feature(descriptors, active, alt.control, alt.terminal);
                if (feature == 0) throw new IOException(UiStrings.t("输出拓扑未声明可安全控制的主音量 Feature Unit"));
                int candidate = (feature << 8) | alt.control;
                if (index != -1 && index != candidate)
                    throw new IOException(UiStrings.t("可用 PCM 输出对应不同的 Feature Unit，需播放时确认"));
                index = candidate;
            }
            if (index < 0) throw new IOException(UiStrings.t("未发现符合播放器要求的 UAC2 PCM 输出"));
            UsbHardwareVolume.Control transfer = volumeControl(connection);
            UsbHardwareVolume.Reading reading = UsbHardwareVolume.read(transfer, index);
            if (replaceGain != null) {
                if (replaceGain <= 0) throw new IOException(UiStrings.t("请先解除数字静音，再切换硬件音量"));
                int wanted = reading.floor(reading.current + (int) Math.floor(5120 * Math.log10(replaceGain)));
                int written = UsbHardwareVolume.set(transfer, index, reading, wanted);
                reading = new UsbHardwareVolume.Reading(written, reading.ranges);
            } else if (requested != null) {
                if (requested > 0 || requested - reading.current > 6 * 256)
                    throw new IOException(UiStrings.t("DAC 当前音量已变化，请重新查看后调整"));
                int written = UsbHardwareVolume.set(transfer, index, reading, requested);
                reading = new UsbHardwareVolume.Reading(written, reading.ranges);
            }
            return new VolumeInfo(index, reading);
        } finally { connection.close(); }
    }

    private static Session open(UsbManager manager, UsbDevice device, int rate, int channels, int bits,
                                int rawFeedback, boolean compatibility, boolean dop) throws IOException {
        UsbDeviceConnection connection = connect(manager, device);
        try {
            IOException failure = null;
            byte[] descriptor = connection.getRawDescriptors();
            boolean ziSanV19b = ziSan(device) && descriptor != null && descriptor.length >= 18
                    && (descriptor[0] & 255) == 18 && descriptor[1] == 1 && le(descriptor, 12, 2) == 0x019b;
            boolean wide = compatibility && zisanPcm16In32(ziSanV19b, rate, channels, bits);
            int selectedBits = wide ? 32 : bits;
            boolean knownFirmware = ziSanV19b && ZiSanPcmPolicy.matches(device.getVendorId(), device.getProductId(), descriptor);
            for (Format choice : formats(connection, rawFeedback, ziSanV19b, descriptor, knownFirmware, dop)) {
                if (choice.rate != rate || choice.channels != channels
                        || (dop ? !choice.dopCarrier() : choice.bits != selectedBits)
                        || wide && (choice.alternate.alternative != 1 || choice.alternate.subslot != 4)) continue;
                if (choice.blockedPcm()) {
                    failure = new IOException(UiStrings.t("此 ZiSan 的当前高采样率 PCM 档已停用。请选择其他输出规格。"));
                    continue;
                }
                try {
                    long handle = UsbExclusiveNative.open(connection.getFileDescriptor(), choice.endpointDescription(ziSanV19b), rate);
                    Session session = new Session(handle, choice, ziSanV19b, dop);
                    if (dop) {
                        try {
                            session.enableDop();
                        } catch (IOException error) {
                            session.close();
                            throw error;
                        }
                    }
                    return session;
                } catch (IOException error) {
                    failure = error;
                }
            }
            if (failure != null) throw failure;
            if (dop) throw new IOException(UiStrings.t("当前设备没有为音源声明可用的双声道 DoP 载波"));
            throw new IOException(rawFeedback != 0 ? UiStrings.t("USB DAC 未声明指定原生 DSD 交替设置") : UiStrings.t("USB DAC 未声明可用的 UAC2 PCM 交替设置"));
        } finally { connection.close(); }
    }

    public static final class Session implements AutoCloseable {
        public final int rate, channels, bits;
        final boolean highRateZiSanPcm;
        final boolean highRateZiSanDop;
        final boolean ziSanProcessedDsd1024;
        private final Object state = new Object();
        private long handle;
        private Session(long handle, Format format, boolean ziSanV19b, boolean dop) {
            this.handle = handle;
            rate = format.rate; channels = format.channels; bits = format.bits;
            highRateZiSanPcm = !dop && ziSanV19b && !format.alternate.rawDsd && channels == 2 && bits == 32
                    && format.alternate.subslot == 4 && (rate == 1411200 || rate == 1536000);
            highRateZiSanDop = dop && ziSanV19b && channels == 2 && (rate == 705600 || rate == 768000);
            ziSanProcessedDsd1024 = ziSanV19b && format.alternate.rawDsd && format.alternate.alternative == 4
                    && (rate == 1411200 || rate == 1536000);
        }

        public synchronized void write(byte[] data, int offset, int length) throws IOException {
            if (handle == 0) throw new IOException(UiStrings.t("USB DAC 会话已关闭"));
            if (offset < 0 || length < 0 || offset > data.length - length || length % (channels * (bits / 8)) != 0)
                throw new IllegalArgumentException(UiStrings.t("USB 写入需要完整 PCM 帧"));
            UsbExclusiveNative.write(handle, data, offset, length);
        }

        public synchronized void finish() throws IOException {
            if (handle != 0) UsbExclusiveNative.finish(handle);
        }

        synchronized void enableDop() throws IOException {
            if(handle==0)throw new IOException("USB 会话已关闭");
            UsbExclusiveNative.enableDop(handle);
        }
        synchronized void enablePayloadAudit() throws IOException {
            if (handle == 0) throw new IOException(UiStrings.t("USB DAC 会话已关闭"));
            UsbExclusiveNative.enablePayloadAudit(handle);
        }

        synchronized void enableSparsePayloadAudit(int leftHz, int rightHz) throws IOException {
            if (handle == 0) throw new IOException(UiStrings.t("USB DAC 会话已关闭"));
            UsbExclusiveNative.enableSparsePayloadAudit(handle, leftHz, rightHz);
        }

        synchronized void prepareProcessedDsdPreroll(int milliseconds) throws IOException {
            if (handle == 0) throw new IOException(UiStrings.t("USB DAC 会话已关闭"));
            UsbExclusiveNative.prepareProcessedDsdPreroll(handle, milliseconds);
        }

        void progress(long[] frames) {
            synchronized (state) {
                if (handle == 0) frames[0] = frames[1] = 0;
                else UsbExclusiveNative.progress(handle, frames);
            }
        }

        public String stats() {
            synchronized (state) { return handle == 0 ? "{}" : UsbExclusiveNative.stats(handle); }
        }

        public void cancel() {
            synchronized (state) { if (handle != 0) UsbExclusiveNative.cancel(handle); }
        }

        @Override public void close() {
            cancel();
            synchronized (this) {
                synchronized (state) {
                    if (handle != 0) UsbExclusiveNative.close(handle);
                    handle = 0;
                }
            }
        }
    }

    private static final class Alternate {
        int configuration, stream, alternative, control = -1, clock, terminal, channels, channelMask, bits, subslot;
        int out, feedback, interval, feedbackInterval, outPacket, feedbackPacket;
        boolean pcm, rawDsd, typeOne, clockValidity;
        int[] values(boolean ziSan) {
            return new int[]{configuration, stream, alternative, control, clock, out, feedback,
                    interval, feedbackInterval, outPacket, feedbackPacket, channels, bits, subslot,
                    rawDsd ? 1 : 0, clockValidity ? 1 : 0, ziSan ? 1 : 0};
        }
    }

    private static List<Alternate> parse(byte[] descriptors) {
        List<Alternate> found = new ArrayList<>();
        Map<Integer, Integer> clocks = new LinkedHashMap<>();
        List<Alternate> options = new ArrayList<>();
        Alternate selected = null;
        int configuration = 0, control = -1, kind = -1;
        for (int at = 0; at + 2 <= descriptors.length;) {
            int size = descriptors[at] & 255, type = descriptors[at + 1] & 255;
            if (size < 2 || at + size > descriptors.length) break;
            if (type == 2 && size >= 9) {
                collect(found, options, clocks);
                selected = null;
                control = kind = -1;
                configuration = descriptors[at + 5] & 255;
            } else if (type == 4 && size >= 9) {
                selected = null;
                int iface = descriptors[at + 2] & 255, alt = descriptors[at + 3] & 255;
                kind = descriptors[at + 5] == 1 && descriptors[at + 7] == 0x20 ? descriptors[at + 6] : -1;
                if (kind == 1) control = iface;
                if (kind == 2 && alt != 0 && control >= 0) {
                    selected = new Alternate();
                    selected.configuration = configuration;
                    selected.stream = iface; selected.alternative = alt; selected.control = control;
                    options.add(selected);
                }
            } else if (type == 0x24 && size >= 3) {
                int subtype = descriptors[at + 2] & 255;
                if (kind == 1 && subtype == 2 && size >= 17)
                    clocks.put(control << 8 | descriptors[at + 3] & 255, descriptors[at + 7] & 255);
                else if (kind == 1 && subtype == 3 && size >= 12)
                    clocks.put(control << 8 | descriptors[at + 3] & 255, descriptors[at + 8] & 255);
                else if (kind == 1 && subtype == 10 && size >= 8)
                    clocks.put(0x10000 | control << 8 | descriptors[at + 3] & 255, descriptors[at + 5] & 255);
                else if (selected != null && subtype == 1 && size >= 16) {
                    selected.terminal = descriptors[at + 3] & 255;
                    selected.pcm = descriptors[at + 5] == 1 && (descriptors[at + 6] & 1) != 0;
                    selected.rawDsd = descriptors[at + 5] == 1 && le(descriptors, at + 6, 4) == Integer.MIN_VALUE;
                    selected.channels = descriptors[at + 10] & 255;
                    selected.channelMask = le(descriptors, at + 11, 4);
                } else if (selected != null && subtype == 2 && size >= 6) {
                    selected.typeOne = descriptors[at + 3] == 1;
                    selected.subslot = descriptors[at + 4] & 255;
                    selected.bits = descriptors[at + 5] & 255;
                }
            } else if (type == 5 && size >= 7 && selected != null) {
                int endpoint = descriptors[at + 2] & 255;
                int attr = descriptors[at + 3] & 255;
                int packet = le(descriptors, at + 4, 2);
                int interval = descriptors[at + 6] & 255;
                if ((attr & 3) == 1 && interval >= 1 && interval <= 8) {
                    if ((endpoint & 0x80) == 0 && (attr & 0x3c) == 4) {
                        selected.out = endpoint;
                        selected.outPacket = (packet & 2047) * (1 + (packet >> 11 & 3));
                        selected.interval = interval;
                    } else if ((endpoint & 0x80) != 0 && (attr & 0x30) == 0x10) {
                        selected.feedback = endpoint;
                        selected.feedbackPacket = packet & 2047;
                        selected.feedbackInterval = interval;
                    }
                }
            }
            at += size;
        }
        collect(found, options, clocks);
        return found;
    }

    // UAC2 bmChannelConfig orders speakers by bit position. A channel count
    // alone cannot distinguish rear/side pairs from unlabelled mixer outputs.
    static boolean supportedOrder(int channels, int mask) {
        if (channels == 1 || channels == 2) return true;
        return channels == 4 && (mask == 0x33 || mask == 0x603)
                || channels == 6 && (mask == 0x3f || mask == 0x60f)
                || channels == 8 && mask == 0x63f;
    }

    private static void collect(List<Alternate> found, List<Alternate> options, Map<Integer, Integer> clocks) {
        for (Alternate alt : options) {
            alt.clock = clocks.getOrDefault(alt.control << 8 | alt.terminal, 0);
            int control = clocks.getOrDefault(0x10000 | alt.control << 8 | alt.clock, 0);
            alt.clockValidity = (control & 4) != 0;
            if ((alt.pcm || alt.rawDsd) && alt.typeOne && supportedOrder(alt.channels, alt.channelMask) && alt.subslot <= 4 && alt.bits <= alt.subslot * 8
                    && (alt.bits == 16 || alt.bits == 24 || alt.bits == 32)
                    && alt.out > 0 && alt.feedback > 0 && alt.feedbackPacket >= 3 && alt.feedbackPacket <= 4
                    && (control & 1) != 0)
                found.add(alt);
        }
        options.clear();
        clocks.clear();
    }

    private static int le(byte[] data, int at, int width) {
        int result = 0;
        for (int i = 0; i < width; ++i) result |= (data[at + i] & 255) << (8 * i);
        return result;
    }
}
