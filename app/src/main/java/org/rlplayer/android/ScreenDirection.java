package org.rlplayer.android;

import android.app.Activity;
import android.content.pm.ActivityInfo;

public final class ScreenDirection {
    static final String KEY = "screen_direction";

    private ScreenDirection() {}

    public static void apply(Activity activity) {
        String mode = activity.getSharedPreferences("player-ui", Activity.MODE_PRIVATE).getString(KEY, "auto");
        int requested = switch (mode) {
            case "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
            case "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
            default -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        };
        if (activity.getRequestedOrientation() != requested) activity.setRequestedOrientation(requested);
    }
}
