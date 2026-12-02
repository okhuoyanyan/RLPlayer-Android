package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;

final class QueueTransitionPolicy {
    enum Mode { SAME_ALBUM, ORDERED_QUEUE }

    static final String KEY = "mode";
    static final String ADAPTIVE = "adaptive_fade";

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("queue-transitions", Context.MODE_PRIVATE);
    }

    static Mode mode(Context context) {
        return "ordered".equals(preferences(context).getString(KEY, "")) ? Mode.ORDERED_QUEUE : Mode.SAME_ALBUM;
    }

    static void setMode(Context context, Mode mode) {
        preferences(context).edit().putString(KEY, mode == Mode.ORDERED_QUEUE ? "ordered" : "album").apply();
    }

    static boolean adaptive(Context context) { return preferences(context).getBoolean(ADAPTIVE, false); }

    static void setAdaptive(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(ADAPTIVE, enabled).apply();
    }

    static boolean allow(Mode mode, String currentAlbumKey, String nextAlbumKey, boolean adjacent,
                         boolean sharedSystemPath, boolean nativeOrPreferredDecode, boolean dsp,
                         boolean shuffle, boolean repeatOne, boolean seeking) {
        return adjacent && sharedSystemPath && !nativeOrPreferredDecode && !dsp && !shuffle && !repeatOne && !seeking
                && (mode == Mode.ORDERED_QUEUE || sameAlbum(currentAlbumKey, nextAlbumKey));
    }

    static boolean sameAlbum(String currentAlbumKey, String nextAlbumKey) {
        return !currentAlbumKey.isEmpty() && currentAlbumKey.equals(nextAlbumKey);
    }

    static boolean hasAlbumTag(String title) {
        return !PublisherCoverCatalog.missingTag(title, "未知专辑", "unknown album");
    }
}
