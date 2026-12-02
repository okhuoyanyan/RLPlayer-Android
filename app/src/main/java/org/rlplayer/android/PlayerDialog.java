package org.rlplayer.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

/** Shared player surface for actions, choices, input and longer settings pages. */
public final class PlayerDialog extends PhysicalRemote.KeyDialog {
    private final Activity host;
    private final PlayerUi ui;
    final LinearLayout body;
    private final LinearLayout footer;
    private final LinearLayout header;
    private final LinearLayout surface;
    private PhysicalRemote.Anchor previousFocus;
    private boolean restoreAfterWindowFocus;
    private final View close;
    private final String heading;
    private SettingsNavigation settings;
    private final SparseArray<TextView> buttons = new SparseArray<>();
    private TextView message;
    private int widthDp, heightDp;

    PlayerDialog(Activity host, PlayerUi ui, CharSequence title, boolean scrollBody) {
        super(host);
        this.host = host;
        this.ui = ui;
        heading = title.toString();
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        surface = new LinearLayout(host) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int max = ui.dp(Math.max(1, availableDp().getHeight() - 16));
                if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED)
                    max = Math.min(max, MeasureSpec.getSize(heightSpec));
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
            }
        };
        surface.setOrientation(LinearLayout.VERTICAL);
        surface.setFocusableInTouchMode(true);
        surface.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        surface.setPadding(ui.dp(18), ui.dp(5), ui.dp(15), ui.dp(10));
        surface.setBackground(ui.box(ui.panel, 18, true));
        surface.setClipToOutline(true);
        surface.setTag("player-menu");
        header = ui.row();
        TextView name = ui.label(title.toString(), 21, ui.ink, true);
        name.setMaxLines(2); name.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(name, ui.weight());
        close = ui.iconButton("close", UiStrings.t("关闭"), this::cancel);
        header.addView(close, ui.size(ui.largeScreen() ? 56 : 44, ui.largeScreen() ? 56 : 44)); surface.addView(header);
        ui.rule(surface);
        body = ui.stack();
        body.setPadding(0, ui.dp(4), 0, ui.dp(3));
        View middle = body;
        if (scrollBody) {
            ScrollView scroll = new ScrollView(host); scroll.setFillViewport(false); scroll.setVerticalScrollBarEnabled(false);
            scroll.addView(body); middle = scroll;
        }
        surface.addView(middle, new LinearLayout.LayoutParams(-1, -2, 1));
        footer = ui.row(); footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        footer.setPadding(0, ui.dp(5), 0, 0); footer.setVisibility(View.GONE);
        surface.addView(footer);
        setContentView(surface);
        setCanceledOnTouchOutside(true);
        surface.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (isShowing()) sizeWindow();
        });
    }

    @Override public void show() {
        if (host.isFinishing() || host.isDestroyed()) return;
        Window window = getWindow();
        if (window == null) return;
        if (settings == null && host instanceof MainActivity activity) activity.settingsDialogShown(this);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        window.setDimAmount(.50f);
        super.show();
        sizeWindow();
        if (restoreAfterWindowFocus && surface.hasWindowFocus()) restorePageFocus();
    }

    @Override public void hide() {
        if (surface.isShown() && !restoreAfterWindowFocus) {
            PhysicalRemote.Anchor focused = PhysicalRemote.remember(surface, getCurrentFocus());
            if (focused != null) {
                previousFocus = focused;
                restoreAfterWindowFocus = true;
            }
        }
        super.hide();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && restoreAfterWindowFocus) surface.post(this::restorePageFocus);
    }

    private void restorePageFocus() {
        if (!restoreAfterWindowFocus || !surface.hasWindowFocus()) return;
        restoreAfterWindowFocus = false;
        if (previousFocus != null && !surface.isInTouchMode()) previousFocus.restore(surface);
        previousFocus = null;
    }

    String heading() { return heading; }

    void useSettingsNavigation(SettingsNavigation navigation, boolean child) {
        settings = navigation;
        int control = ui.largeScreen() ? 56 : 48;
        if (child) {
            header.removeView(close);
            header.addView(ui.iconButton("back", UiStrings.t("返回"), this::cancel), 0, ui.size(control, control));
        } else close.setLayoutParams(ui.size(control, control));
    }

    void closeSettingsWindow() {
        settings = null;
        super.dismiss();
    }

    @Override public void dismiss() {
        if (settings == null) super.dismiss();
        else settings.finished(this);
    }

    @Override public void cancel() {
        if (settings == null) super.cancel();
        else settings.back(this);
    }

    @Override public void onBackPressed() {
        if (settings == null) super.onBackPressed();
        else settings.back(this);
    }

    private android.util.Size availableDp() {
        if (host instanceof MainActivity activity) return activity.availableWindowDp();
        android.content.res.Configuration config = host.getResources().getConfiguration();
        return new android.util.Size(config.screenWidthDp, config.screenHeightDp);
    }

    private void sizeWindow() {
        android.util.Size available = availableDp();
        if (widthDp == available.getWidth() && heightDp == available.getHeight()) return;
        widthDp = available.getWidth(); heightDp = available.getHeight();
        Window window = getWindow();
        if (window == null) return;
        window.setGravity(widthDp >= 640 || widthDp > heightDp ? Gravity.CENTER : Gravity.BOTTOM);
        int maxWidth = ui.largeScreen() ? 640 : 540;
        int margin = ui.largeScreen() ? 64 : 16;
        window.setLayout(ui.dp(Math.max(1, Math.min(maxWidth, widthDp - margin))), WindowManager.LayoutParams.WRAP_CONTENT);
    }

    void updateBody(Runnable update) {
        PhysicalRemote.Anchor focused = PhysicalRemote.remember(body, body.findFocus());
        update.run();
        if (focused == null || body.isInTouchMode()) return;
        if (!focused.restore(body)) body.restoreDefaultFocus();
    }

    public void setMessage(CharSequence value) {
        if (message == null) {
            message = ui.label("", 14, ui.copy, false);
            message.setPadding(ui.dp(3), ui.dp(10), ui.dp(3), ui.dp(9));
            message.setLineSpacing(ui.dp(2), 1);
            body.addView(message, 0);
        }
        message.setText(value);
    }

    private LinearLayout optionRow(String title, String summary, boolean checked, boolean choice) {
        LinearLayout row = ui.row(); row.setMinimumHeight(ui.dp(ui.largeScreen() ? 65 : 51));
        LinearLayout words = ui.stack();
        words.setPadding(ui.dp(5), ui.dp(8), ui.dp(5), ui.dp(8));
        words.addView(ui.label(title, 16, checked ? ui.accent : ui.ink, checked));
        if (!summary.isEmpty()) { ui.gap(words, 3); words.addView(ui.label(summary, 12, ui.muted, false)); }
        row.addView(words, ui.weight());
        if (checked || !choice) row.addView(ui.icon(checked ? "check" : "forward", checked ? ui.accent : ui.muted), ui.size(ui.largeScreen() ? 40 : 30, ui.largeScreen() ? 44 : 34));
        row.setSelected(checked);
        row.setTag("option:" + title);
        return row;
    }

    void option(String title, String summary, boolean selected, Runnable action) {
        option(title, summary, selected, action, true);
    }

    void option(String title, String summary, boolean selected, Runnable action, boolean closeAfterTap) {
        addOption(title, summary, selected, false, action, closeAfterTap);
    }

    void choice(String title, String summary, boolean selected, Runnable action) {
        addOption(title, summary, selected, true, action, true);
    }

    private void addOption(String title, String summary, boolean selected, boolean choice, Runnable action, boolean closeAfterTap) {
        LinearLayout row = optionRow(title, summary, selected, choice);
        if (action != null) ui.click(row, null, () -> {
            if (closeAfterTap) {
                PhysicalRemote.Anchor focused = PhysicalRemote.remember(surface, getCurrentFocus());
                if (settings != null && focused != null) {
                    previousFocus = focused;
                    restoreAfterWindowFocus = true;
                }
                dismiss();
            }
            action.run();
        });
        body.addView(row); ui.rule(body);
    }

    private void options(CharSequence[] items, int selected, DialogInterface.OnClickListener listener) {
        ListView list = new ListView(host);
        list.setDivider(new ColorDrawable(ui.line)); list.setDividerHeight(1);
        list.setVerticalScrollBarEnabled(false);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return items.length; }
            @Override public Object getItem(int i) { return items[i]; }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View recycled, ViewGroup parent) {
                String text = items[i].toString();
                int split = text.indexOf('\n');
                return optionRow(split < 0 ? text : text.substring(0, split), split < 0 ? "" : text.substring(split + 1),
                        i == selected, selected >= 0);
            }
        });
        list.setOnItemClickListener((parent, row, position, id) -> {
            dismiss(); if (listener != null) listener.onClick(this, position);
        });
        body.addView(list);
        if (selected >= 0) list.setSelection(selected);
    }

    private void action(int which, CharSequence label, DialogInterface.OnClickListener listener) {
        if (label == null) return;
        if (footer.getChildCount() > 0) ui.gap(footer, 7);
        TextView button = ui.chip(label.toString(), which == BUTTON_POSITIVE, () -> {
            dismiss(); if (listener != null) listener.onClick(this, which);
        });
        button.setId(which == BUTTON_POSITIVE ? android.R.id.button1 : which == BUTTON_NEGATIVE ? android.R.id.button2 : android.R.id.button3);
        button.setMinHeight(ui.dp(43));
        footer.setVisibility(View.VISIBLE); footer.addView(button);
        buttons.put(which, button);
    }
    TextView getButton(int which) { return buttons.get(which); }

    public static final class Builder {
        private final Activity host;
        private final PlayerUi palette;
        private CharSequence title = "", message, primary, secondary, neutral;
        private View custom;
        private CharSequence[] items;
        private int selected = -1;
        private DialogInterface.OnClickListener choose, positive, negative, third;

        public Builder(Activity host, PlayerUi palette) { this.host = host; this.palette = palette; }
        public Builder setTitle(CharSequence v) { title = v; return this; }
        public Builder setMessage(CharSequence v) { message = v; return this; }
        public Builder setView(View v) { custom = v; return this; }
        public Builder setItems(CharSequence[] v, DialogInterface.OnClickListener cb) { items = v; choose = cb; return this; }
        public Builder setSingleChoiceItems(CharSequence[] v, int i, DialogInterface.OnClickListener cb) { selected = i; return setItems(v, cb); }
        public Builder setPositiveButton(CharSequence v, DialogInterface.OnClickListener cb) { primary = v; positive = cb; return this; }
        public Builder setNegativeButton(CharSequence v, DialogInterface.OnClickListener cb) { secondary = v; negative = cb; return this; }
        public Builder setNeutralButton(CharSequence v, DialogInterface.OnClickListener cb) { neutral = v; third = cb; return this; }

        public PlayerDialog create() {
            boolean ownsScroll = items == null && !(custom instanceof ScrollView) && !(custom instanceof AbsListView);
            PlayerDialog d = new PlayerDialog(host, palette, title, ownsScroll);
            if (message != null) d.setMessage(message);
            if (custom != null) d.body.addView(custom);
            if (items != null) d.options(items, selected, choose);
            d.action(BUTTON_NEUTRAL, neutral, third);
            if (primary == null && neutral == null && negative == null && (UiStrings.t("关闭").contentEquals(secondary == null ? "" : secondary)
                    || UiStrings.t("返回").contentEquals(secondary == null ? "" : secondary))) d.close.setContentDescription(secondary);
            else d.action(BUTTON_NEGATIVE, secondary, negative);
            d.action(BUTTON_POSITIVE, primary, positive);
            return d;
        }
        public PlayerDialog show() { PlayerDialog dialog = create(); dialog.show(); return dialog; }
    }
}
