package org.rlplayer.android;

import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.widget.AbsListView;
import android.widget.ListView;
import android.widget.TextView;

final class LyricsFollow implements AbsListView.OnScrollListener {
    private static final long RESUME_AFTER_MS = 3500;
    private final ListView list;
    private final Runnable resume = this::resume;
    private final Runnable jump = this::jump;
    private final Runnable verify = this::verify;
    private boolean browsing;
    private int current = -1, aligned = -1;
    private int attempts;

    LyricsFollow(ListView list) {
        this.list = list;
        list.setOnScrollListener(this);
        list.setOnFocusChangeListener((view, focused) -> {
            if (focused && !list.isInTouchMode()) cancelAlignment();
            else resume();
        });
        list.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> align());
    }

    void update(int index) {
        current = index;
        if (index < 0) {
            aligned = -1;
            cancelAlignment();
        }
        align();
    }

    void reset() {
        list.removeCallbacks(resume);
        cancelAlignment();
        browsing = false;
        current = aligned = -1;
    }

    void resume() {
        list.removeCallbacks(resume);
        cancelAlignment();
        browsing = false;
        aligned = -1;
        align();
    }

    private void align() {
        if (browsing || keyboardBrowsing() || current < 0 || current == aligned || !list.isShown() || list.getHeight() == 0) return;
        cancelAlignment();
        aligned = current;
        attempts = 0;
        // Apply the jump after the highlighted row's font and layout changes have been queued.
        list.post(jump);
    }

    private void jump() {
        if (!canAlign()) return;
        int anchor = Math.max(0, list.getHeight() / 3 - list.getPaddingTop());
        list.setSelectionFromTop(current, anchor);
        list.postDelayed(verify, 90);
    }

    private void verify() {
        if (!canAlign() || visible(current) || attempts >= 2) return;
        attempts++;
        // Some ListView layout passes discard a pending selection. Its position scroller
        // follows the actual visible children and reliably finishes the interrupted jump.
        list.smoothScrollToPositionFromTop(current, Math.max(0, list.getHeight() / 3 - list.getPaddingTop()), 180);
        list.postDelayed(verify, 240);
    }

    private boolean canAlign() {
        return !browsing && !keyboardBrowsing() && current >= 0 && current == aligned && current < list.getCount()
                && list.isShown() && list.getHeight() > 0;
    }

    private boolean keyboardBrowsing() { return list.hasFocus() && !list.isInTouchMode(); }

    private boolean visible(int index) {
        int child = index - list.getFirstVisiblePosition();
        if (child < 0 || child >= list.getChildCount()) return false;
        android.view.View row = list.getChildAt(child);
        return row != null && row.getBottom() > list.getPaddingTop() && row.getTop() < list.getHeight() - list.getPaddingBottom();
    }

    private void cancelAlignment() {
        list.removeCallbacks(jump);
        list.removeCallbacks(verify);
    }

    @Override public void onScrollStateChanged(AbsListView view, int state) {
        if (state == SCROLL_STATE_TOUCH_SCROLL) {
            list.removeCallbacks(resume);
            cancelAlignment();
            browsing = true;
        } else if (state == SCROLL_STATE_IDLE && browsing) {
            list.removeCallbacks(resume);
            list.postDelayed(resume, RESUME_AFTER_MS);
        }
    }

    @Override public void onScroll(AbsListView view, int first, int visible, int total) {}

    static void text(TextView row, LocalLyrics.Line line, LocalLyrics.Word word, int accent) {
        if (word == null) {
            row.setText(line.text);
            return;
        }
        SpannableString text = new SpannableString(line.text);
        text.setSpan(new ForegroundColorSpan(accent), word.start, word.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        row.setText(text);
    }
}
