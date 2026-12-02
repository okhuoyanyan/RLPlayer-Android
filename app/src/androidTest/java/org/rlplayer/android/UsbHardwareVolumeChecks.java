package org.rlplayer.android;

import android.app.Instrumentation;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

final class UsbHardwareVolumeChecks {
    static String run(Instrumentation test, String mode) throws Exception {
        synthetic();
        if (!"readonly".equals(mode)) return "USB_VOL synthetic topology/range/quantization/readback OK";
        UsbManager manager = test.getTargetContext().getSystemService(UsbManager.class);
        List<UsbDevice> devices = UsbExclusive.devices(manager);
        if (devices.isEmpty()) return "USB_VOL synthetic OK; readonly: no compatible attached USB device";
        StringBuilder result = new StringBuilder("USB_VOL synthetic OK");
        for (UsbDevice device : devices) {
            result.append("\nUSB_VOL readonly ").append(UsbExclusive.describe(device));
            if (!manager.hasPermission(device)) {
                result.append(" permission=missing");
                continue;
            }
            try {
                UsbExclusive.VolumeInfo info = UsbExclusive.probeVolume(manager, device);
                result.append(" control=").append(info.index & 255)
                        .append(" feature=").append(info.index >>> 8)
                        .append(" CUR_256dB=").append(info.reading.current);
                for (UsbHardwareVolume.Range range : info.reading.ranges)
                    result.append(" RANGE_256dB=").append(range.min).append("..").append(range.max)
                            .append("/").append(range.step);
            } catch (IOException noVolume) {
                result.append(" unavailable=").append(noVolume.getMessage());
            }
        }
        return result.toString();
    }

    static void synthetic() throws Exception {
        byte[] master = unit(5, 2, 12, 0);
        byte[] playback = output(8, 5, 0x0302);
        require(UsbHardwareVolume.feature(topology(master, playback), 1, 3, 2) == 5, "writable master");
        require(UsbHardwareVolume.feature(topology(master, playback), 2, 3, 2) == 0, "configuration");
        require(UsbHardwareVolume.feature(topology(master, playback), 1, 4, 2) == 0, "control interface");
        require(UsbHardwareVolume.feature(topology(unit(5, 2, 4, 0), playback), 1, 3, 2) == 0, "read-only");
        require(UsbHardwareVolume.feature(topology(unit(5, 2, 12, 12), playback), 1, 3, 2) == 0, "per-channel");
        require(UsbHardwareVolume.feature(topology(master, output(8, 5, 0x0101)), 1, 3, 2) == 0, "capture");
        require(UsbHardwareVolume.feature(topology(master, playback, unit(6, 2, 12, 0), output(9, 6, 0x0302)),
                1, 3, 2) == 0, "ambiguous outputs");
        require(UsbHardwareVolume.feature(topology(master, output(8, 55, 0x0302)), 1, 3, 2) == 0, "broken path");
        byte[] valid = topology(master, playback);
        require(UsbHardwareVolume.feature(Arrays.copyOf(valid, valid.length - 1), 1, 3, 2) == 0, "truncated");

        int index = 0x0503;
        int[] current = {-3 * 256};
        int[] writes = {0};
        UsbHardwareVolume.Control fake = (type, request, value, target, data) -> {
            require(target == index && value == 0x0200, "USB request addressing");
            if (type == 0xa1 && request == 2) {
                put(data, 0, 1);
                if (data.length == 8) {
                    put(data, 2, -96 * 256);
                    put(data, 4, 0);
                    put(data, 6, 256);
                }
            } else if (type == 0xa1 && request == 1) put(data, 0, current[0]);
            else if (type == 0x21 && request == 1) {
                writes[0]++;
                current[0] = (short) ((data[0] & 255) | (data[1] & 255) << 8);
            } else throw new AssertionError("unexpected USB request");
            return data.length;
        };
        UsbHardwareVolume.Reading reply = UsbHardwareVolume.read(fake, index);
        require(writes[0] == 0 && reply.current == -768 && reply.ranges.get(0).step == 256, "read only CUR / RANGE");
        int safe = reply.floor(-1000);
        require(safe == -1024, "attenuation rounds towards quieter bound");
        require(UsbHardwareVolume.set(fake, index, reply, safe) == safe && writes[0] == 1, "synthetic write and readback");
        try { UsbHardwareVolume.set(fake, index, reply, 256); throw new AssertionError("accepted positive out of range"); }
        catch (IOException expected) { require(writes[0] == 1, "reject without sending SET"); }
    }

    private static byte[] topology(byte[]... entities) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(new byte[]{9, 2, 0, 0, 2, 1, 0, (byte) 0x80, 50});
        bytes.writeBytes(new byte[]{9, 4, 3, 0, 0, 1, 1, 0x20, 0});
        bytes.writeBytes(new byte[]{17, 0x24, 2, 2, 1, 1, 0, 7, 2, 0, 0, 0, 0, 0, 0, 0, 0});
        for (byte[] entity : entities) bytes.writeBytes(entity);
        return bytes.toByteArray();
    }

    private static byte[] unit(int id, int source, int master, int channel) {
        return new byte[]{14, 0x24, 6, (byte) id, (byte) source, (byte) master, 0, 0, 0,
                (byte) channel, 0, 0, 0, 0};
    }

    private static byte[] output(int id, int source, int type) {
        return new byte[]{12, 0x24, 3, (byte) id, (byte) type, (byte) (type >> 8), 0, (byte) source, 7, 0, 0, 0};
    }

    private static void put(byte[] data, int at, int value) {
        data[at] = (byte) value;
        data[at + 1] = (byte) (value >> 8);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
