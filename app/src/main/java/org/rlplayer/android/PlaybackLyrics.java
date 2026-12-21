package org.rlplayer.android;

import android.Manifest;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Owns the surfaces for the locally playing track. All callbacks run on the main thread. */
final class PlaybackLyrics implements AutoCloseable {
    static final String MODE = "mode", NOTIFICATION = "notification", MEDIA_CARD = "mediaCard";
    static final String OFF = "off", FLOAT = "float", TOP = "top";
    static final String CHANNEL = "rlplayer-synced-lyrics";
    static final int ID = 115;

    private final Context context;
    private final SharedPreferences preferences;
    private final NotificationManager notifications;
    private final WindowManager windows;
    private final KeyguardManager keyguard;
    private final PendingIntent open;
    private final int notificationId;
    private final java.util.function.BiConsumer<String, String> mediaCard;
    private Boolean diagnosticCard;
    private String cardId, cardLine = "";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener = (prefs, name) -> {
        if (MODE.equals(name) || NOTIFICATION.equals(name) || MEDIA_CARD.equals(name)) reconcile(false);
    };

    private MusicLibrary.Track track;
    private MetadataRepository.Request request;
    private LocalLyrics lyrics;
    private LocalLyrics overlayDocument;
    private long position;
    private int generation;
    private boolean playing, paused, closed;
    private String notified;
    private LinearLayout overlay;
    private TextView overlayLine;
    private WindowManager.LayoutParams layout;
    private String visibleMode;
    private int visibleWidth, visibleHeight, dragX = -1, dragY = -1;
    private boolean visibleLight;
    private final Runnable checkPermissions = () -> render();

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("lyrics-surfaces", Context.MODE_PRIVATE);
    }

    static boolean canNotify(Context context) {
        return (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED)
                && context.getSystemService(NotificationManager.class).areNotificationsEnabled()
                && channelEnabled(context);
    }

    private static boolean channelEnabled(Context context) {
        NotificationChannel channel = context.getSystemService(NotificationManager.class).getNotificationChannel(CHANNEL);
        return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static String currentLine(LocalLyrics lyrics, long position) {
        int index = lyrics == null ? -1 : lyrics.active(position);
        return index >= 0 ? lyrics.lines.get(index).text : "";
    }

    PlaybackLyrics(Context context, PendingIntent open) {
        this(context, open, preferences(context), ID, (id, line) -> {});
    }

    PlaybackLyrics(Context context, PendingIntent open, java.util.function.BiConsumer<String, String> mediaCard) {
        this(context, open, preferences(context), ID, mediaCard);
    }

    PlaybackLyrics(Context context, PendingIntent open, SharedPreferences preferences, int notificationId) {
        this(context, open, preferences, notificationId, (id, line) -> {});
    }

    private PlaybackLyrics(Context context, PendingIntent open, SharedPreferences preferences, int notificationId,
                           java.util.function.BiConsumer<String, String> mediaCard) {
        this.context = context;
        this.mediaCard = mediaCard;
        this.open = open;
        this.preferences = preferences;
        this.notificationId = notificationId;
        notifications = context.getSystemService(NotificationManager.class);
        windows = context.getSystemService(WindowManager.class);
        keyguard = context.getSystemService(KeyguardManager.class);
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener);
    }

    void update(MusicLibrary.Track current, long position, boolean playing, boolean paused) {
        boolean changed = !sameTrack(current, track);
        track = current;
        this.position = position;
        this.playing = playing;
        this.paused = paused;
        reconcile(changed);
    }

    private static boolean sameTrack(MusicLibrary.Track first, MusicLibrary.Track second) {
        if (first == null || second == null) return first == second;
        return first.id.equals(second.id) && first.uri.equals(second.uri) && first.title.equals(second.title)
                && first.artist.equals(second.artist) && first.album.equals(second.album)
                && first.albumArtist.equals(second.albumArtist) && first.sourceName.equals(second.sourceName)
                && first.durationMs == second.durationMs;
    }

    void reload(String id) {
        if (track != null && track.id.equals(id)) reconcile(true);
    }

    void setDiagnosticCard(Boolean enabled) {
        diagnosticCard = enabled;
        if (enabled != null) {
            removeOverlay();
            if (notified != null) notifications.cancel(notificationId);
            notified = null;
        }
        reconcile(false);
    }

    private boolean cardEnabled() {
        return diagnosticCard != null ? diagnosticCard : preferences.getBoolean(MEDIA_CARD, false);
    }

    private void reconcile(boolean changed) {
        if (closed) return;
        boolean wanted = track != null && (cardEnabled() || diagnosticCard == null
                && (!OFF.equals(preferences.getString(MODE, OFF)) || preferences.getBoolean(NOTIFICATION, false)));
        if (!wanted || changed) {
            generation++;
            if (request != null) request.cancel();
            request = null;
            lyrics = null;
        }
        if (wanted && request == null) {
            int version = generation;
            MusicLibrary.Track selected = track;
            request = MetadataRepository.get(context).lookupTrack(selected, false, true, false, result -> {
                if (closed || generation != version) return;
                lyrics = result.lyrics;
                render();
            });
        }
        render();
    }

    void languageChanged() {
        notified = null;
        removeOverlay();
        render();
    }

    private String resolveDisplayLine(String raw) {
        if (raw == null || raw.isEmpty() || track == null) return "";
        String taskTag = LyricTuning.aiTask(context, track.id);
        AiLyricsService.Task task = AiLyricsService.Task.fromTag(taskTag);
        if (task != AiLyricsService.Task.NONE) {
            java.util.Map<String, String> map = AiLyricsService.cached(context, track.id, task, "zh");
            String translated = map.get(raw.trim());
            if (translated != null && !translated.isEmpty() && !translated.equals(raw.trim())) {
                String primary = LyricTuning.bilingualSplit(context)
                        ? AiLyricsService.splitBilingualLine(raw).first : raw;
                return primary + "\n" + translated;
            }
        }
        return raw;
    }

    private void render() {
        String rawLine = track == null ? "" : currentLine(lyrics, LyricTuning.display(position, LyricTuning.offset(context, track.id)));
        String line = resolveDisplayLine(rawLine);
        main.removeCallbacks(checkPermissions);
        if (!line.isEmpty() && (playing || paused)
                && (!OFF.equals(preferences.getString(MODE, OFF))
                    || preferences.getBoolean(NOTIFICATION, false))) {
            main.postDelayed(checkPermissions, 1000);
        }
        if (diagnosticCard == null) {
            showOverlay(line);
            showNotification(line);
        }
        String text = cardEnabled() && (playing || paused) ? limit(line.replace('\n', ' '), 160) : "";
        String id = text.isEmpty() || track == null ? null : track.id;
        if (!java.util.Objects.equals(cardId, id) || !cardLine.equals(text)) {
            cardId = id;
            cardLine = text;
            mediaCard.accept(id, text);
        }
    }

    private void showNotification(String line) {
        if (line.isEmpty() || !(playing || paused) || !preferences.getBoolean(NOTIFICATION, false)
                || !canNotify(context)) {
            if (notified != null) notifications.cancel(notificationId);
            notified = null;
            return;
        }
        String title = (paused ? UiStrings.t("歌词已暂停 · ") : UiStrings.t("同步歌词 · ")) + limit(track.title, 120);
        String expanded = limit(line, 1000);
        String key = track.id + "\n" + title + "\n" + expanded;
        if (key.equals(notified)) return;
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, UiStrings.t("RLPlayer 同步歌词"),
                NotificationManager.IMPORTANCE_LOW));
        Notification notice = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title).setContentText(limit(expanded.replace('\n', ' '), 160))
                .setStyle(new Notification.BigTextStyle().bigText(expanded))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open)
                .setOnlyAlertOnce(true).setOngoing(playing).build();
        try { notifications.notify(notificationId, notice); notified = key; }
        catch (SecurityException ignored) { notified = null; }
    }

    private static String limit(String text, int length) {
        if (text.length() <= length) return text;
        int end = Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
        return text.substring(0, end) + "…";
    }

    private int dp(float value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    private void showOverlay(String line) {
        String mode = preferences.getString(MODE, OFF);
        if (line.isEmpty() || !playing || OFF.equals(mode) || !Settings.canDrawOverlays(context)
                || keyguard.isKeyguardLocked()) {
            removeOverlay();
            return;
        }
        android.util.DisplayMetrics size = context.getResources().getDisplayMetrics();
        boolean light = context.getSharedPreferences("player-ui", Context.MODE_PRIVATE).getBoolean("light", false);
        if (lyrics != overlayDocument || light != visibleLight || !mode.equals(visibleMode)
                || size.widthPixels != visibleWidth || size.heightPixels != visibleHeight) {
            removeOverlay();
        }
        if (overlay == null) createOverlay(mode, size, light);
        overlayDocument = lyrics;
        CharSequence text = limit(TOP.equals(mode) ? line.replace('\n', ' ') : line, 1000);
        if (overlayLine != null && !TextUtils.equals(overlayLine.getText(), text)) overlayLine.setText(text);
    }

    private void createOverlay(String mode, android.util.DisplayMetrics size, boolean light) {
        boolean top = TOP.equals(mode);
        Context displayContext = UiStrings.wrap(context);
        LinearLayout panel = new LinearLayout(displayContext);
        panel.setLayoutDirection(displayContext.getResources().getConfiguration().getLayoutDirection());
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(top ? 10 : 14), dp(top ? 0 : 3), dp(4), dp(top ? 0 : 3));
        GradientDrawable background = new GradientDrawable();
        background.setColor(light ? 0xf5edf2ed : 0xf2122124);
        background.setStroke(dp(1), light ? 0xffbdc9ba : 0xff43534b);
        background.setCornerRadius(dp(top ? 12 : 16));
        panel.setBackground(background);

        TextView line = new TextView(displayContext) {
            @Override public boolean performClick() {
                return super.performClick();
            }
        };
        line.setTextColor(light ? 0xff263a35 : 0xffeff2e9);
        line.setTextSize(LyricTuning.size(context, top ? 14 : 17));
        line.setMaxLines(top ? 1 : 2);
        line.setEllipsize(TextUtils.TruncateAt.END);
        line.setPadding(0, dp(top ? 4 : 8), dp(5), dp(top ? 4 : 8));
        panel.addView(line, new LinearLayout.LayoutParams(0, -2, 1));

        TextView close = new TextView(displayContext);
        close.setText("×");
        close.setTextColor(light ? 0xff285541 : 0xffb9dcc6);
        close.setTextSize(top ? 20 : 25);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription(UiStrings.t("关闭屏幕歌词"));
        close.setOnClickListener(view -> preferences.edit().putString(MODE, OFF).apply());
        panel.addView(close, new LinearLayout.LayoutParams(dp(top ? 42 : 48), dp(top ? 34 : 48)));
        // Size once per track so a short lyric stays compact and the window doesn't jump between lines.
        int maxWidth = Math.max(1, Math.min(dp(top ? 390 : 450), size.widthPixels - dp(16)));
        int controls = dp(top ? 66 : 80);
        float textWidth = dp(top ? 62 : 86);
        if (lyrics != null) {
            for (LocalLyrics.Line row : lyrics.lines) {
                String value = limit(row.text, 1000);
                if (top) textWidth = Math.max(textWidth, line.getPaint().measureText(value.replace('\n', ' ')));
                else for (String part : value.split("\n")) textWidth = Math.max(textWidth, line.getPaint().measureText(part));
                if (textWidth + controls >= maxWidth) break;
            }
        }
        int width = Math.min(maxWidth, (int) Math.ceil(textWidth) + controls);
        layout = new WindowManager.LayoutParams(width, -2,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        // A normal overlay is fitted inside the system insets. Never lay it out behind cutouts.
        if (Build.VERSION.SDK_INT >= 28)
            layout.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER;
        if (Build.VERSION.SDK_INT >= 30) {
            layout.setFitInsetsTypes(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
            layout.setFitInsetsIgnoringVisibility(true);
        }
        // Drag coordinates are physical display coordinates.
        layout.gravity = Gravity.TOP | Gravity.LEFT;
        layout.x = (size.widthPixels - layout.width) / 2;
        layout.y = dp(top ? 4 : 64);
        if (!top && dragX >= 0 && dragY >= 0) {
            layout.x = Math.min(dragX, Math.max(0, size.widthPixels - layout.width));
            layout.y = Math.min(dragY, Math.max(0, size.heightPixels - dp(96)));
        }
        if (!top) line.setOnTouchListener(new android.view.View.OnTouchListener() {
            private float startX, startY;
            private int left, top;
            private boolean moving;
            @Override public boolean onTouch(android.view.View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = event.getRawX(); startY = event.getRawY();
                        left = layout.x; top = layout.y; moving = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - startX, dy = event.getRawY() - startY;
                        moving |= Math.hypot(dx, dy) >= ViewConfiguration.get(context).getScaledTouchSlop();
                        if (moving) {
                            android.util.DisplayMetrics area = context.getResources().getDisplayMetrics();
                            layout.x = Math.max(0, Math.min(left + Math.round(dx), area.widthPixels - layout.width));
                            layout.y = Math.max(0, Math.min(top + Math.round(dy), area.heightPixels - panel.getHeight()));
                            dragX = layout.x; dragY = layout.y;
                            try { windows.updateViewLayout(panel, layout); }
                            catch (IllegalArgumentException | SecurityException ignored) { removeOverlay(); }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moving) view.performClick();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                    default: return false;
                }
            }
        });
        try {
            windows.addView(panel, layout);
            overlay = panel;
            overlayLine = line;
            visibleMode = mode;
            visibleLight = light;
            visibleWidth = size.widthPixels;
            visibleHeight = size.heightPixels;
        } catch (WindowManager.BadTokenException | SecurityException ignored) {
            // Permission can be revoked from Settings between the check and addView.
        }
    }

    private void removeOverlay() {
        if (overlay == null) return;
        try { windows.removeViewImmediate(overlay); } catch (IllegalArgumentException ignored) {}
        overlay = null;
        overlayLine = null;
    }

    @Override public void close() {
        closed = true;
        generation++;
        if (request != null) request.cancel();
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener);
        main.removeCallbacks(checkPermissions);
        removeOverlay();
        notifications.cancel(notificationId);
    }
}
