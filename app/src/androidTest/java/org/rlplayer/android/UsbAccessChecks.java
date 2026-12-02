package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class UsbAccessChecks {
    static String run(Instrumentation test) throws InterruptedException {
        Context context = test.getTargetContext();
        UsbManager manager = context.getSystemService(UsbManager.class);
        List<UsbDevice> attached = UsbExclusive.devices(manager);
        if (attached.size() != 1) throw new IllegalStateException("验收需要一台明确的外接 DAC");
        UsbDevice dac = attached.get(0);
        if (manager.hasPermission(dac)) return "USB_ACCESS authorised " + UsbExclusive.describe(dac);
        MainActivity app = (MainActivity) test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        UsbAccessRequest request = new UsbAccessRequest(app);
        CountDownLatch answered = new CountDownLatch(1);
        AtomicBoolean granted = new AtomicBoolean();
        try {
            test.runOnMainSync(() -> request.request(dac, value -> { granted.set(value); answered.countDown(); }));
            Bundle note = new Bundle(); note.putString("stream", "\nUSB_ACCESS waiting for Android consent\n"); test.sendStatus(0, note);
            if (!answered.await(7, TimeUnit.MINUTES) || !granted.get()) throw new IllegalStateException("本次 USB 授权未完成");
            return "USB_ACCESS authorised " + UsbExclusive.describe(dac);
        } finally { test.runOnMainSync(() -> { request.close(); app.finish(); }); }
    }
}
