package org.rlplayer.android;

import android.hardware.usb.UsbDevice;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** DoP uses 16 DSD bits per channel and carrier frame. Its markers require bit-exact output. */
final class DopWire {
    private static final int[] MULTIPLES = {64, 128, 256, 512, 1024};

    private static int level(int carrier) {
        for (int multiple : MULTIPLES) {
            if (carrier == 44100 * multiple / 16 || carrier == 48000 * multiple / 16)
                return multiple;
        }
        return 0;
    }

    static boolean rate(int rawHz) {
        return rawHz > 0 && rawHz % 16 == 0 && level(rawHz / 16) != 0;
    }

    static boolean supportsCarrier(int hz, int channels, int bits, boolean clockVerified, boolean blocked) {
        return clockVerified && !blocked && channels == 2 && (bits == 24 || bits == 32) && level(hz) != 0;
    }

    static Set<Integer> carriers(List<UsbExclusive.Format> formats) {
        Set<Integer> found = new TreeSet<>();
        for (UsbExclusive.Format format : formats) {
            if (format.dopCarrier()) found.add(format.rate);
        }
        return Collections.unmodifiableSet(found);
    }

    static List<Integer> levels(Set<Integer> carriers) {
        List<Integer> levels = new ArrayList<>();
        for (int multiple : MULTIPLES) {
            if (carriers.contains(44100 * multiple / 16) || carriers.contains(48000 * multiple / 16))
                levels.add(multiple);
        }
        return levels;
    }

    /** In-memory consent scoped to one attachment and its explicitly reported carrier clocks. */
    static final class Connection {
        private final String deviceName;
        private final int deviceId, vendor, product;
        private final Set<Integer> carriers;

        Connection(String deviceName, int deviceId, int vendor, int product, Set<Integer> reported, int maximum) {
            if (deviceName == null || deviceName.isEmpty() || !levels(reported).contains(maximum))
                throw new IllegalArgumentException(UiStrings.t("设备未声明所选 DoP 档位的载波"));
            this.deviceName = deviceName;
            this.deviceId = deviceId;
            this.vendor = vendor;
            this.product = product;
            Set<Integer> allowed = new TreeSet<>();
            for (int hz : reported) {
                int multiple = level(hz);
                if (multiple != 0 && multiple <= maximum) allowed.add(hz);
            }
            carriers = Collections.unmodifiableSet(allowed);
        }

        boolean matches(String name, int id, int vid, int pid) {
            return deviceName.equals(name) && deviceId == id && vendor == vid && product == pid;
        }

        boolean matches(UsbDevice device) {
            return device != null && matches(device.getDeviceName(), device.getDeviceId(),
                    device.getVendorId(), device.getProductId());
        }

        boolean allows(int rawHz) {
            return rate(rawHz) && carriers.contains(rawHz / 16);
        }
    }
    // One 32-bit stereo word becomes two 16-bit stereo DoP payloads.
    // LSB of a 32-bit little-endian container is padding, earliest bit is MSB.
    static int pack(byte[] src,int bytes,byte[] dst,int bits)throws IOException{
        if((bits!=24&&bits!=32)||bytes<0||bytes%8!=0||bytes>src.length
                ||(long)bytes*(bits/8)/2>dst.length)throw new IOException(UiStrings.t("DoP 格式或帧长度错误"));
        int q=0;
        for(int i=0;i<bytes;i+=8)
            for(int half=0;half<2;half++)for(int ch=0;ch<2;ch++){
                int p=i+ch*4+half*2;
                if(bits==32)dst[q++]=0;
                dst[q++]=src[p+1];dst[q++]=src[p];dst[q++]=(byte)(half==0?0x05:0xfa);
            }
        return q;
    }
}
