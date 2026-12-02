package org.rlplayer.android;

import android.widget.LinearLayout;

final class PlayerSheet {
    final LinearLayout body;
    private final PlayerDialog dialog;

    PlayerSheet(MainActivity activity, String title) { this(activity, title, true); }
    PlayerSheet(MainActivity activity, String title, boolean scrollContents) {
        dialog = new PlayerDialog(activity, activity.ui(), title, scrollContents);
        body = dialog.body;
    }
    void option(String title, String summary, boolean selected, Runnable action) {
        dialog.option(title, summary, selected, action);
    }
    void choice(String title, String summary, boolean selected, Runnable action) {
        dialog.choice(title, summary, selected, action);
    }
    void keepOpenOption(String title, String summary, boolean selected, Runnable action) {
        dialog.option(title, summary, selected, action, false);
    }
    void updateBody(Runnable update) { dialog.updateBody(update); }
    void present() { dialog.show(); }
    boolean showing() { return dialog.isShowing(); }
    void onDismiss(Runnable callback) { dialog.setOnDismissListener(ignored -> callback.run()); }
    void dismiss() { dialog.dismiss(); }
}
