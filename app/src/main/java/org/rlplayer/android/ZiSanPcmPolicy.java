package org.rlplayer.android;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class ZiSanPcmPolicy {
    // Two real-device candidates use the same playback policy with this one choice.
    static final boolean USE_HIGHEST_PCM24 = false;
    private static final byte[] DESCRIPTOR_DIGEST = {
            0x35, (byte) 0x82, (byte) 0xaf, (byte) 0xc9, (byte) 0xff, (byte) 0xa3, (byte) 0xd4, 0x42,
            0x71, (byte) 0x94, 0x23, 0x43, 0x4b, 0x36, 0x09, 0x63, (byte) 0x97, 0x24, 0x71,
            (byte) 0xc4, 0x40, (byte) 0x87, (byte) 0xf1, 0x7e, (byte) 0x81, 0x77, 0x53, 0x52,
            0x7b, 0x64, 0x20, 0x75
    };

    static boolean matches(int vid, int pid, byte[] raw) {
        if (vid != 0x152a || pid != 0x8807 || raw == null || raw.length != 361
                || (raw[0] & 255) != 18 || raw[1] != 1 || (raw[12] & 255) != 0x9b || raw[13] != 1)
            return false;
        try {
            return MessageDigest.isEqual(DESCRIPTOR_DIGEST, MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (NoSuchAlgorithmException unavailable) {
            return false;
        }
    }

    static boolean highestRate(int rate) { return rate == 1411200 || rate == 1536000; }

    static boolean blocksNativePcm(boolean matchingDevice, int rate, boolean rawDsd, int alternate) {
        return matchingDevice && !rawDsd && highestRate(rate)
                && (!USE_HIGHEST_PCM24 || alternate != 2);
    }

    static boolean allowedForStudio(boolean matchingDevice, int requestedRate, int rate, int bits, int alternate) {
        if (!matchingDevice || !highestRate(requestedRate)) return true;
        if (rate <= requestedRate / 2) return true;
        return USE_HIGHEST_PCM24 && rate == requestedRate && bits == 24 && alternate == 2;
    }

    static int[] studioOutput(int rate, int bits, int requestedRate, int requestedBits, boolean matchingDevice) {
        if (matchingDevice && highestRate(requestedRate) && (rate != requestedRate || bits != requestedBits))
            return new int[]{rate,bits,requestedRate,requestedBits};
        return new int[]{rate,bits};
    }

    static int[] originalPcmOutput(int rate, int deviceBits, int sourceBits, boolean matchingDevice) {
        if (matchingDevice && highestRate(rate) && deviceBits > sourceBits)
            return new int[]{rate,deviceBits,rate,sourceBits,1};
        return new int[]{rate,deviceBits};
    }

    static boolean hasAdjustedStudioOutput(int[] sink) { return sink.length == 4; }
    static boolean hasPcmRequest(int[] sink) { return sink.length >= 4; }
    static int requestedRate(int[] sink) { return sink[2]; }
    static int requestedBits(int[] sink) { return sink[3]; }

    private ZiSanPcmPolicy() {}
}
