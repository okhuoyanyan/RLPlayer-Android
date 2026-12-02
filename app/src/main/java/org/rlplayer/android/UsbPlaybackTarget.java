package org.rlplayer.android;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

final class UsbPlaybackTarget {
    final boolean dop;
    final UsbManager manager;
    final UsbDevice device;
    static final ReentrantLock LANE = new ReentrantLock(true);

    UsbPlaybackTarget(UsbManager manager, UsbDevice device) {
        this(manager,device,false);
    }
    UsbPlaybackTarget(UsbManager manager,UsbDevice device,boolean dop) {
        this.dop=dop;
        this.manager = manager;
        this.device = device;
    }

    int[] choose(int preferredRate, int channels, int preferredBits, int sourceRate, int dsdMultiple) throws IOException {
        requirePermission();
        ArrayList<UsbExclusive.Format> candidates = new ArrayList<>();
        int family = preferredRate % 48000 == 0 ? 48000 : preferredRate % 44100 == 0 ? 44100 : 0;
        for (UsbExclusive.Format option : UsbExclusive.formats(manager, device)) {
            if (option.channels != channels || (option.bits != 16 && option.bits != 24 && option.bits != 32)
                    || option.rate < 8000 || option.rate > preferredRate || preferredRate % option.rate != 0
                    || (option.rate != preferredRate && (family == 0 || option.rate % family != 0))
                    || option.blockedPcm() || dsdMultiple == 0 && !option.allowedForStudio(preferredRate)) continue;
            if (dsdMultiple != 0) {
                if ((sourceRate * 8) % option.rate != 0 || (sourceRate * dsdMultiple) % option.rate != 0) continue;
            } else if (preferredRate / option.rate > 32) continue;
            candidates.add(option);
        }
        candidates.sort(Comparator.comparingInt((UsbExclusive.Format item) -> item.rate).reversed()
                .thenComparingInt(item -> bitRank(item.bits, preferredBits))
                .thenComparingInt(item -> item.clockVerified ? 0 : 1));
        Set<Long> tried = new HashSet<>();
        for (UsbExclusive.Format candidate : candidates) {
            long key = (long) candidate.rate << 8 | candidate.bits;
            if (!tried.add(key)) continue;
            if (candidate.clockVerified || verifyClock(candidate))
                return dsdMultiple == 0
                        ? ZiSanPcmPolicy.studioOutput(candidate.rate, candidate.bits, preferredRate, preferredBits,
                                candidate.knownZiSanFirmware)
                        : new int[]{candidate.rate,candidate.bits};
        }
        throw new IOException(UiStrings.f("USB 独占没有可交付的同族 PCM 格式（目标 %1$s Hz / %2$s 声道）。播放已停止。", preferredRate, channels));
    }

    int[] chooseSourcePcm(int rate, int channels, int bits, int sourceRate, int dsdMultiple) throws IOException {
        requirePermission();
        if (rate != sourceRate || dsdMultiple != 0)
            throw new IOException(UiStrings.t("原采样率直达不能使用升频或 DSD 监听"));
        ArrayList<UsbExclusive.Format> candidates = new ArrayList<>();
        boolean excludedByFirmware = false;
        for (UsbExclusive.Format option : UsbExclusive.formats(manager, device)) {
            if (option.rate != rate || option.channels != channels || option.bits < bits) continue;
            if (option.blockedPcm()) excludedByFirmware = true;
            else candidates.add(option);
        }
        candidates.sort(Comparator.comparingInt(item -> item.bits));
        Set<Integer> tried = new HashSet<>();
        for (UsbExclusive.Format candidate : candidates) {
            if (!tried.add(candidate.bits)) continue;
            if (candidate.clockVerified || verifyClock(candidate))
                return ZiSanPcmPolicy.originalPcmOutput(rate, candidate.bits, bits, candidate.knownZiSanFirmware);
        }
        if (excludedByFirmware)
            throw new IOException(UiStrings.t("此 ZiSan 无法按原采样率和位深播放这首曲目。Bit-perfect 已停止播放，以保留音源规格。"));
        throw new IOException(UiStrings.f("USB DAC 不接受音源的采样率、声道或分辨率（%1$s Hz / %2$s 声道 / %3$s 位）。已停止，避免隐式转换。", rate, channels, bits));
    }

    private boolean verifyClock(UsbExclusive.Format format) throws IOException {
        try {
            LANE.lockInterruptibly();
        } catch (InterruptedException canceled) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException(UiStrings.t("USB 格式确认已取消"));
        }
        try (UsbExclusive.Session probe = UsbExclusive.open(manager, device, format.rate, format.channels, format.bits)) {
            return probe.rate == format.rate && probe.bits == format.bits;
        } catch (IOException unsupported) {
            requirePermission();
            return false;
        } finally {
            LANE.unlock();
        }
    }

    private static int bitRank(int candidate, int preferred) {
        return candidate >= preferred ? candidate - preferred : 40 + preferred - candidate;
    }

    UsbExclusive.Session open(PcmTrackOutput.Wave format, boolean compatibility) throws IOException {
        requirePermission();
        return UsbExclusive.openSourcePcm(manager, device, format.rate, format.channels, format.bits, compatibility);
    }

    boolean supportsNativeDsd() {
        return dop?DopWire.known(device):UsbExclusive.nativeDsdFeedback(device) != 0;
    }

    boolean dsdRate(int hz){
        return dop?DopWire.known(device)&&DopWire.rate(hz):UsbExclusive.nativeDsdRateSupported(device,hz);
    }
    UsbExclusive.Session openNativeDsd(int rate) throws IOException {
        requirePermission();
        if(!dop)return UsbExclusive.openNativeDsd(manager, device, rate);
        if(!dsdRate(rate))throw new IOException("DoP 设备或位率不受支持");
        for(var f:UsbExclusive.formats(manager,device)){
            if(f.clockVerified&&f.channels==2&&f.rate==rate/16&&(f.bits==24||f.bits==32)){
                var session=UsbExclusive.open(manager,device,f.rate,2,f.bits);
                try{session.enableDop();return session;}
                catch(IOException wrong){session.close();throw wrong;}
            }
        }
        throw new IOException("缺少经确认的 DoP 载波档，已停止输出");
    }

    void requirePermission() throws IOException {
        UsbDevice current = manager == null ? null : manager.getDeviceList().get(device.getDeviceName());
        if (current == null || current.getDeviceId() != device.getDeviceId()) {
            throw new IOException(UiStrings.t("选定的 USB 音频设备已断开。请重新连接并授权。"));
        }
        if (!manager.hasPermission(current)) throw new IOException(UiStrings.t("尚未授予 USB 独占访问权限。"));
    }

    String label() {
        String product = device.getProductName();
        return product == null || product.isEmpty() ? UiStrings.t("USB 独占")
                : UiStrings.f("USB 独占 · %1$s", product);
    }

    static String displayName(UsbDevice device) {
        String product = device == null ? null : device.getProductName();
        return product == null || product.trim().isEmpty() ? UiStrings.t("外接 USB DAC") : product;
    }
}

