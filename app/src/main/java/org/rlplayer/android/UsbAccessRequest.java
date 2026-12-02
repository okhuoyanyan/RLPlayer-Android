package org.rlplayer.android;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;

import java.util.UUID;
import java.util.function.Consumer;

/** One visible device selection and its Android USB consent result. */
final class UsbAccessRequest {
    private final Activity host;
    private final UsbManager manager;
    private BroadcastReceiver receiver;
    private PendingIntent reply;

    UsbAccessRequest(Activity host) {
        this.host = host;
        manager = host.getSystemService(UsbManager.class);
    }

    void request(UsbDevice device, Consumer<Boolean> result) {
        close();
        if (manager == null || device == null) { result.accept(false); return; }
        if (manager.hasPermission(device)) { result.accept(true); return; }
        String action = host.getPackageName() + ".USB_GRANT." + UUID.randomUUID();
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (!action.equals(intent.getAction())) return;
                UsbDevice live = manager.getDeviceList().get(device.getDeviceName());
                boolean granted = live != null && live.getDeviceId() == device.getDeviceId()
                        && live.getVendorId() == device.getVendorId() && live.getProductId() == device.getProductId()
                        && manager.hasPermission(live);
                close(); result.accept(granted);
            }
        };
        IntentFilter filter = new IntentFilter(action);
        if (Build.VERSION.SDK_INT >= 33) host.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else host.registerReceiver(receiver, filter);
        reply = PendingIntent.getBroadcast(host, device.getDeviceId(), new Intent(action).setPackage(host.getPackageName()),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_CANCEL_CURRENT);
        try { UsbExclusive.requestPermission(manager, device, reply); }
        catch (RuntimeException failed) { close(); result.accept(false); }
    }

    void close() {
        if (receiver != null) { host.unregisterReceiver(receiver); receiver = null; }
        if (reply != null) { reply.cancel(); reply = null; }
    }
}
