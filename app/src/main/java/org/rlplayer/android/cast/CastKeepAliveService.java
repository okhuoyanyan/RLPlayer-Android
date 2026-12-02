package org.rlplayer.android.cast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import org.rlplayer.android.UiStrings;

public final class CastKeepAliveService extends Service {
    private static final String CHANNEL = "rlplayer-cast";
    private static final String STOP = "org.rlplayer.android.cast.STOP";
    private static final int ID = 8413;
    private CastSession casting;
    private final Runnable observer = this::update;
    private final Runnable languageChanged = () -> new android.os.Handler(getMainLooper()).post(() -> {
        updateChannel();
        update();
    });

    static void begin(Context context) {
        try { context.startForegroundService(new Intent(context, CastKeepAliveService.class)); }
        catch (IllegalStateException | SecurityException ignored) { /* A visible Activity can still control the session. */ }
    }

    static void end(Context context) { context.stopService(new Intent(context, CastKeepAliveService.class)); }

    @Override public void onCreate() {
        super.onCreate();
        updateChannel();
        casting = CastSession.get(this);
        casting.addListener(observer);
        UiStrings.addListener(languageChanged);
    }

    private void updateChannel() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        if (notifications != null) notifications.createNotificationChannel(
                new NotificationChannel(CHANNEL, UiStrings.t("RLPlayer 投放"), NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(ID, notification());
        if (intent != null && STOP.equals(intent.getAction())) casting.stop();
        if (!casting.active()) stopSelf();
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onDestroy() {
        UiStrings.removeListener(languageChanged);
        casting.removeListener(observer);
        super.onDestroy();
    }

    private void update() {
        if (!casting.active()) { stopSelf(); return; }
        startForeground(ID, notification());
    }

    private Notification notification() {
        Intent launch = new Intent(this, CastActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, CastKeepAliveService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(casting.route().isEmpty() ? UiStrings.t("RLPlayer 局域网投放") : casting.route())
                .setContentText(casting.status()).setContentIntent(open).setOngoing(true)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, UiStrings.t("停止投放"), stop).build())
                .build();
    }
}
