package org.rlplayer.android;

import android.app.Instrumentation;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.SystemClock;

import org.json.JSONObject;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;

final class UsbTransportChecks {
    static String run(Instrumentation test, Bundle args) throws Exception {
        UsbManager manager = test.getTargetContext().getSystemService(UsbManager.class);
        UsbDevice chosen = null;
        for (UsbDevice device : UsbExclusive.devices(manager)) {
            if (device.getVendorId() == 0x2fc6 && device.getProductId() == 0xf0b5) {
                if (chosen != null) throw new AssertionError("连接了多台相同 DAC");
                chosen = device;
            }
        }
        if (chosen == null) throw new AssertionError("找不到 2fc6:f0b5 USB DAC");
        if (!manager.hasPermission(chosen)) throw new AssertionError("先在 App 中授权已选 USB DAC");
        if (args.containsKey("usb_raw_fixture"))
            return rawFile(test, manager, chosen, args.getString("usb_raw_fixture"));
        int rate = Integer.parseInt(args.getString("usb_rate", "44100"));
        int bits = Integer.parseInt(args.getString("usb_bits", "24"));
        int dsd = Integer.parseInt(args.getString("usb_raw_dsd_rate", "0"));
        if (dsd != 0) { rate = dsd / 32; bits = 32; }
        int seconds = Integer.parseInt(args.getString("usb_seconds", "2"));
        if (seconds < 1 || seconds > 60) throw new IllegalArgumentException("USB 静音探针为 1 至 60 秒");
        var candidates = UsbExclusive.formats(manager, chosen);
        String before = "USB_PROBE device=" + UsbExclusive.describe(chosen) + " candidates=" + candidates.size()
                + " verifiedRates=" + candidates.stream().filter(f -> f.clockVerified).count();
        Bundle progress = new Bundle();
        progress.putString("stream", "\n" + before + "\n");
        test.sendStatus(0, progress);
        long start = SystemClock.elapsedRealtime();
        int stride = 2 * bits / 8;
        byte[] silence = new byte[1024 * stride];
        if (dsd != 0) Arrays.fill(silence, (byte)0x69);
        JSONObject facts;
        try (UsbExclusive.Session session = dsd == 0 ? UsbExclusive.open(manager, chosen, rate, 2, bits)
                : UsbExclusive.openNativeDsd(manager, chosen, dsd)) {
            int total = rate * seconds;
            for (int frame = 0; frame < total; frame += 1024)
                session.write(silence, 0, Math.min(1024, total - frame) * stride);
            session.finish();
            facts = new JSONObject(session.stats());
            if (facts.getInt("clockRate") != rate || facts.getInt("completedFrames") != total
                    || facts.getInt("submittedFrames") != total || facts.getInt("errors") != 0
                    || facts.getInt("dsdRate") != dsd || (dsd != 0 && facts.getInt("alt") != 4)
                    || facts.getInt("completedPackets") <= 0 || facts.getInt("feedbackPackets") <= 0)
                throw new AssertionError("USB DAC 时钟、提交/完成帧和反馈不一致: " + facts);
        }
        return before + "\nUSB_PROBE_PASS elapsedMs=" + (SystemClock.elapsedRealtime() - start) + " " + facts;
    }

    private static String rawFile(Instrumentation test, UsbManager manager, UsbDevice device, String path) throws Exception {
        File cache = test.getTargetContext().getCacheDir().getCanonicalFile();
        boolean useTone = "tone64".equals(path);
        File source = useTone ? File.createTempFile("raw-dsd64-", ".dsf", cache)
                : new File(path).getCanonicalFile();
        if (!source.toPath().startsWith(cache.toPath())) throw new IllegalArgumentException("验收仅使用 App 测试缓存");
        try {
            if (useTone) {
                try (InputStream in = test.getContext().getAssets().open("dsd64-stereo-tone-10s.dsf");
                     java.io.OutputStream out = Files.newOutputStream(source.toPath())) {
                    byte[] block = new byte[65536];
                    for (int n; (n = in.read(block)) != -1;) out.write(block, 0, n);
                }
            }
            long start = SystemClock.elapsedRealtime();
            try (UsbDsfSource dsd = new UsbDsfSource(source);
                 UsbExclusive.Session session = UsbExclusive.openNativeDsd(manager, device, dsd.dsdRate)) {
                byte[] block = new byte[65536];
                for (int n; (n = dsd.read(block, 0, block.length)) > 0;)
                    session.write(block, 0, n);
                session.finish();
                JSONObject facts = new JSONObject(session.stats());
                if (facts.getInt("alt") != 4 || !facts.getBoolean("clockValidity") || facts.getInt("clockRate") != dsd.dsdRate / 32
                        || facts.getLong("completedFrames") != dsd.frames || facts.getLong("submittedFrames") != dsd.frames
                        || facts.getInt("errors") != 0 || facts.getInt("feedbackPackets") <= 0)
                    throw new AssertionError("实际 DSF 位流、时钟或 USB 完成帧不匹配 " + facts);
                return "USB_DSF_FILE rate=" + dsd.dsdRate + " samplesPerChannel=" + dsd.samples + " elapsedMs="
                        + (SystemClock.elapsedRealtime() - start) + " " + facts;
            }
        } finally { if (useTone) source.delete(); }
    }
}
