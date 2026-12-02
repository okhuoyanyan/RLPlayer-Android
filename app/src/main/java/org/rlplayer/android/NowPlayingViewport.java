package org.rlplayer.android;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/** Measures artwork against the playback window, including split-screen and system insets. */
final class NowPlayingViewport extends ScrollView {
    static final int MAX_WIDE_CONTENT_DP = 1080;
    static final int COVER_VIEW_ID = View.generateViewId();
    static final int LYRIC_ACTION_ID = View.generateViewId();
    final LinearLayout body;
    private final ImageView artwork;
    private final PlayerUi ui;
    private final boolean centeredControls;

    NowPlayingViewport(Context context, PlayerUi ui, ImageView artwork) {
        this(context, ui, artwork, false);
    }

    NowPlayingViewport(Context context, PlayerUi ui, ImageView artwork, boolean centeredControls) {
        super(context);
        this.ui = ui;
        this.artwork = artwork;
        this.centeredControls = centeredControls;
        setFillViewport(true);
        setVerticalScrollBarEnabled(true);
        setFocusable(false);
        body = ui.stack();
        if (centeredControls) body.setGravity(Gravity.CENTER_VERTICAL);
        int inset = ui.dp(artwork == null ? 22 : 17);
        body.setPadding(inset, ui.dp(8), inset, ui.dp(12));
        addView(body, new ScrollView.LayoutParams(-1, -2));
        if (artwork != null) {
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(1, 1);
            size.gravity = Gravity.CENTER_HORIZONTAL;
            body.addView(artwork, size);
        }
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (artwork != null && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            int width = MeasureSpec.getSize(widthMeasureSpec) - body.getPaddingLeft() - body.getPaddingRight();
            int height = MeasureSpec.getSize(heightMeasureSpec) - body.getPaddingTop() - body.getPaddingBottom();
            int side = Math.max(1, Math.min(width, Math.max(ui.dp(118), Math.min(height * 57 / 100, height - ui.dp(248)))));
            artwork.getLayoutParams().width = side;
            artwork.getLayoutParams().height = side;
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    static void space(LinearLayout parent, int minimumPixels, float weight) {
        View space = new View(parent.getContext());
        space.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (parent.getParent() instanceof NowPlayingViewport viewport && viewport.centeredControls) weight = 0;
        parent.addView(space, new LinearLayout.LayoutParams(1, minimumPixels, weight));
    }

    static boolean useColumns(boolean wide, int widthDp) { return wide && widthDp >= 510; }
    static boolean usePlayerColumns(boolean wide, int widthDp) { return wide && widthDp >= 430; }

    static void bindLyricFocus(android.widget.ListView lines) {
        lines.setOnKeyListener((view, key, event) -> {
            if (event.getAction() != android.view.KeyEvent.ACTION_DOWN
                    || key != android.view.KeyEvent.KEYCODE_DPAD_LEFT && key != android.view.KeyEvent.KEYCODE_DPAD_RIGHT) return false;
            boolean rtl = lines.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            boolean towardCover = rtl ? key == android.view.KeyEvent.KEYCODE_DPAD_RIGHT : key == android.view.KeyEvent.KEYCODE_DPAD_LEFT;
            View destination = lines.getRootView().findViewById(towardCover ? COVER_VIEW_ID : LYRIC_ACTION_ID);
            return destination != null && destination.requestFocus();
        });
    }

    static boolean pinActions(int heightDp) { return heightDp >= 245 && heightDp <= 380; }

    static int largeRecentRowDp(int heightDp) { return heightDp >= 700 ? 86 : 74; }

    static int largeRecentLimit(int heightDp) {
        return Math.min(8, Math.max(4, (heightDp - 64) / largeRecentRowDp(heightDp)));
    }

    static int wideCoverSize(int widthPx, int heightPx, int edgeInsetPx) {
        return Math.max(1, Math.min(widthPx, heightPx) - 2 * edgeInsetPx);
    }

    static void addWideContent(LinearLayout parent, LinearLayout child, PlayerUi ui, int widthDp, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ui.dp(Math.min(widthDp, MAX_WIDE_CONTENT_DP)), height);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        parent.addView(child, params);
    }
}
