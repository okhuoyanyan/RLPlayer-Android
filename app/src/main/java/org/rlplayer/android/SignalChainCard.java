package org.rlplayer.android;

import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.Map;

/** The scroll position belongs to the card; progress and route updates replace only its content. */
final class SignalChainCard {
    private static final String[] IDS = {"result", "source", "decode", "filter", "dsd", "android", "route"};
    private final MainActivity activity;
    private final Map<String, NodeView> nodes = new LinkedHashMap<>();
    private Dialog dialog;
    private PlayerUi ui;
    private LinearLayout card;
    private ScrollView scroll;
    private TextView scope, bannerTitle, bannerDetail;
    private View statusRail;
    private int scrollTicket;
    private boolean invalidated;

    static void renderInline(MainActivity activity, LinearLayout parent, PlayerUi ui, PlaybackService.State playback) {
        MobileRtaNet.State transfer = activity.phoneCastState();
        boolean upnp = transfer == null && activity.castActive();
        SignalChainData data = transfer != null
                ? SignalChainData.phoneCast(transfer.track != null ? transfer.track : activity.current(),
                        transfer, activity.phoneCastFormat(transfer), activity.phoneCastComputer())
                : upnp ? SignalChainData.upnp(activity.current(), activity.castRoute()) : SignalChainData.from(playback);

        LinearLayout card = ui.card();
        LinearLayout header = ui.row();
        header.addView(ui.label(UiStrings.t("实时信号链"), 16, ui.ink, true), ui.weight());
        String routeScope = transfer != null ? UiStrings.t("RLNet 电脑")
                : upnp ? "UPnP"
                : playback != null && playback.processingFacts != null && playback.processingFacts.usbExclusive
                        ? UiStrings.t("外接 USB DAC") : UiStrings.t("本机输出");
        header.addView(ui.badge(routeScope, true));
        card.addView(header);
        ui.gap(card, 10);

        LinearLayout banner = ui.row();
        banner.setBackground(ui.box(ui.raised, 10, false));
        banner.setClipToOutline(true);
        View rail = new View(activity);
        rail.setBackgroundColor(data.statusTone.color(ui.lightTheme));
        banner.addView(rail, ui.size(3, -1));
        LinearLayout words = ui.stack();
        words.setPadding(ui.dp(11), ui.dp(9), ui.dp(11), ui.dp(9));
        words.addView(ui.label(data.banner, 14, ui.ink, true));
        if (!data.detail.isEmpty()) {
            ui.gap(words, 3);
            words.addView(ui.label(data.detail, 12, ui.muted, false));
        }
        banner.addView(words, ui.weight());
        card.addView(banner, ui.size(-1, -2));
        ui.gap(card, 10);

        int idx = 0;
        int total = 0;
        for (String id : IDS) if (data.entries.get(id) != null) total++;
        for (String id : IDS) {
            SignalChainData.Entry entry = data.entries.get(id);
            if (entry == null) continue;
            NodeView node = new NodeView(ui, id);
            node.update(entry, idx++ == 0, idx == total);
            card.addView(node.root, ui.size(-1, -2));
        }
        parent.addView(card);
    }

    SignalChainCard(MainActivity activity) { this.activity = activity; }

    void show() {
        if (isOpen()) { update(activity.playback()); return; }
        ui = activity.signalPalette();
        card = ui.stack();
        card.setTag("signal-chain-card");
        LinearLayout title = ui.row();
        title.setPadding(ui.dp(16), 0, ui.dp(5), 0);
        title.addView(ui.label(UiStrings.t("信号链"), 19, ui.ink, true), ui.weight());
        scope = ui.label(UiStrings.t("本机音频"), 12, ui.muted, false);
        title.addView(scope);
        title.addView(ui.iconButton("close", UiStrings.t("关闭信号链"), this::close), ui.size(48, 48));
        card.addView(title, ui.size(-1, 55));
        ui.rule(card);

        scroll = new ScrollView(activity);
        scroll.setTag("signal-chain-scroll");
        scroll.setFillViewport(false);
        scroll.setClipToPadding(false);
        LinearLayout body = ui.stack();
        body.setPadding(ui.dp(16), ui.dp(13), ui.dp(16), ui.dp(14));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        card.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout banner = ui.row();
        banner.setBackground(ui.box(ui.raised, 8, false));
        banner.setClipToOutline(true);
        statusRail = new View(activity);
        banner.addView(statusRail, ui.size(3, -1));
        LinearLayout words = ui.stack();
        words.setPadding(ui.dp(11), ui.dp(10), ui.dp(11), ui.dp(10));
        bannerTitle = ui.label("", 15, ui.ink, true);
        bannerTitle.setTag("signal-chain-banner");
        words.addView(bannerTitle);
        ui.gap(words, 4);
        bannerDetail = ui.label("", 12, ui.muted, false);
        bannerDetail.setTag("signal-chain-banner-detail");
        words.addView(bannerDetail);
        banner.addView(words, ui.weight());
        body.addView(banner, ui.size(-1, -2));
        ui.gap(body, 12);

        nodes.clear();
        for (String id : IDS) {
            NodeView node = new NodeView(ui, id);
            nodes.put(id, node);
            body.addView(node.root, ui.size(-1, -2));
        }
        ui.gap(body, 7);
        ui.rule(body);
        ui.gap(body, 7);
        legendRow(body, SignalChainTone.YES, UiStrings.t("逐位直通"),
                SignalChainTone.GPU, UiStrings.t("GPU 参与"));
        legendRow(body, SignalChainTone.NO, UiStrings.t("改变样本"),
                SignalChainTone.LOSSY, UiStrings.t("源有损"));

        Dialog window = new PhysicalRemote.KeyDialog(activity.dialogContext());
        window.requestWindowFeature(Window.FEATURE_NO_TITLE);
        window.setContentView(card);
        window.setCanceledOnTouchOutside(true);
        window.setOnDismissListener(ignored -> {
            if (dialog != window) return;
            dialog = null; scroll = null; card = null; nodes.clear();
        });
        dialog = window;
        invalidated = true;
        update(activity.playback());
        window.show();
        adjustLayout();
    }

    void adjustLayout() {
        if (!isOpen()) return;
        Window window = dialog.getWindow();
        if (window == null) return;
        android.content.res.Configuration config = activity.getResources().getConfiguration();
        boolean sheet = config.screenWidthDp < 600;
        int width = sheet ? config.screenWidthDp : Math.min(610, config.screenWidthDp - 44);
        int height = Math.max(200, config.screenHeightDp - (sheet ? 54 : 49));
        height = Math.min(height, sheet ? 720 : 560);
        window.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
        window.setLayout(ui.dp(width), ui.dp(height));
        window.setGravity(sheet ? Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL : Gravity.CENTER);
        GradientDrawable shape = ui.box(ui.panel, 14, true);
        if (sheet) {
            int top = ui.dp(19), bottom = ui.dp(8);
            shape.setCornerRadii(new float[]{top, top, top, top, bottom, bottom, bottom, bottom});
        }
        card.setBackground(shape);
        card.setClipToOutline(true);
    }

    boolean isOpen() { return dialog != null && dialog.isShowing(); }
    void close() { if (dialog != null) dialog.dismiss(); }

    void update(PlaybackService.State playback) {
        if (dialog == null || scroll == null) return;
        MobileRtaNet.State transfer = activity.phoneCastState();
        boolean upnp = transfer == null && activity.castActive();
        SignalChainData data = transfer != null
                ? SignalChainData.phoneCast(transfer.track != null ? transfer.track : activity.current(),
                        transfer, activity.phoneCastFormat(transfer), activity.phoneCastComputer())
                : upnp ? SignalChainData.upnp(activity.current(), activity.castRoute()) : SignalChainData.from(playback);
        ScrollView scroller = scroll;
        int currentY = scroller.getScrollY(), oldTop = 0;
        View anchor = null;
        if (currentY > 0) for (NodeView node : nodes.values()) {
            if (node.root.getVisibility() == View.VISIBLE && node.root.getBottom() > currentY) {
                anchor = node.root;
                oldTop = node.root.getTop();
                break;
            }
        }
        boolean changed = invalidated;
        invalidated = false;
        changed |= text(scope, transfer != null ? UiStrings.t("RLNet 电脑")
                : upnp ? "UPnP" : playback != null && playback.processingFacts != null && playback.processingFacts.usbExclusive
                        ? UiStrings.t("外接 USB DAC") : UiStrings.t("本机音频"));
        changed |= text(bannerTitle, data.banner);
        changed |= text(bannerDetail, data.detail);
        statusRail.setBackgroundColor(data.statusTone.color(ui.lightTheme));
        int index = 0;
        for (NodeView node : nodes.values()) {
            SignalChainData.Entry entry = data.entries.get(node.id);
            if (entry == null) {
                if (node.root.getVisibility() != View.GONE) { node.root.setVisibility(View.GONE); changed = true; }
            } else {
                if (node.root.getVisibility() != View.VISIBLE) { node.root.setVisibility(View.VISIBLE); changed = true; }
                changed |= node.update(entry, index++ == 0, index == data.entries.size());
            }
        }
        if (anchor != null && changed) {
            int ticket = ++scrollTicket;
            int offset = currentY - oldTop;
            View visibleNode = anchor;
            scroller.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    ViewTreeObserver tree = scroller.getViewTreeObserver();
                    if (tree.isAlive()) tree.removeOnPreDrawListener(this);
                    if (scroll == scroller && ticket == scrollTicket && scroller.getScrollY() == currentY
                            && visibleNode.getVisibility() == View.VISIBLE && visibleNode.getTop() != currentY - offset) {
                        scroller.scrollTo(0, visibleNode.getTop() + offset);
                    }
                    return true;
                }
            });
        }
    }

    private static boolean text(TextView view, String value) {
        if (value.contentEquals(view.getText())) return false;
        view.setText(value);
        return true;
    }

    private void legendRow(LinearLayout body, SignalChainTone first, String firstLabel, SignalChainTone second, String secondLabel) {
        LinearLayout row = ui.row();
        legendItem(row, first, firstLabel);
        legendItem(row, second, secondLabel);
        body.addView(row, ui.size(-1, -2));
    }

    private void legendItem(LinearLayout row, SignalChainTone tone, String title) {
        LinearLayout item = ui.row();
        View dot = new View(activity);
        dot.setBackground(ui.box(tone.color(ui.lightTheme), 5, false));
        item.addView(dot, ui.size(7, 7));
        TextView caption = ui.label(title, 11, tone.textColor(ui.lightTheme), false);
        caption.setPaddingRelative(ui.dp(6), ui.dp(3), ui.dp(6), ui.dp(3));
        item.addView(caption, ui.weight());
        row.addView(item, ui.weight());
    }

    private static final class NodeView {
        final String id;
        final FrameLayout root;
        private final TextView label, gpuBadge, content;
        private final Marker marker;
        private final PlayerUi ui;

        NodeView(PlayerUi ui, String id) {
            this.ui = ui; this.id = id;
            root = new FrameLayout(ui.context);
            root.setTag("signal-node-" + id);
            LinearLayout words = ui.stack();
            words.setPadding(ui.dp(27), ui.dp(7), ui.dp(1), ui.dp(11));
            label = ui.label("", 12, ui.muted, true);
            label.setTag("signal-node-label-" + id);
            label.setLetterSpacing(.035f);
            gpuBadge = ui.label(UiStrings.t("GPU 参与"), 11, SignalChainTone.GPU.textColor(ui.lightTheme), true);
            gpuBadge.setTag("signal-node-gpu-" + id);
            gpuBadge.setVisibility(View.GONE);
            content = ui.label("", 15, ui.ink, false);
            content.setTag("signal-node-value-" + id);
            content.setLineSpacing(ui.dp(3), 1f);
            words.addView(label);
            words.addView(gpuBadge);
            ui.gap(words, 4);
            words.addView(content);
            root.addView(words, new FrameLayout.LayoutParams(-1, -2));
            marker = new Marker(ui);
            root.addView(marker, new FrameLayout.LayoutParams(ui.dp(23), -1));
        }

        boolean update(SignalChainData.Entry entry, boolean first, boolean last) {
            boolean changed = text(label, entry.label) | text(content, entry.value);
            label.setTextColor(entry.tone.textColor(ui.lightTheme));
            int badge = entry.gpu ? View.VISIBLE : View.GONE;
            if (gpuBadge.getVisibility() != badge) {
                gpuBadge.setVisibility(badge);
                changed = true;
            }
            marker.set(entry.tone.color(ui.lightTheme), first, last);
            return changed;
        }
    }

    private static final class Marker extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final PlayerUi ui;
        private int color;
        private boolean first, last;
        Marker(PlayerUi ui) {
            super(ui.context); this.ui = ui;
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        void set(int color, boolean first, boolean last) {
            if (this.color == color && this.first == first && this.last == last) return;
            this.color = color; this.first = first; this.last = last; invalidate();
        }
        @Override protected void onDraw(Canvas canvas) {
            float center = getWidth() * .5f, top = ui.dp(14), radius = ui.dp(4);
            paint.setStrokeWidth(Math.max(1, ui.dp(1)));
            paint.setColor(ui.line);
            if (!first) canvas.drawLine(center, 0, center, top - radius, paint);
            if (!last) canvas.drawLine(center, top + radius, center, getHeight(), paint);
            paint.setColor(color);
            canvas.drawCircle(center, top, radius, paint);
        }
    }
}
