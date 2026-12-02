package org.rlplayer.android;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

final class RemoteSignalChainCard {
    private RemoteSignalChainCard() {}

    static void render(LinearLayout body, PlayerUi ui, List<RemoteSignalFacts.Line> lines) {
        body.removeAllViews();
        for (int i = 0; i < lines.size(); i++) addLine(body, ui, lines.get(i), i == 0);
        LinearLayout first = ui.row();
        first.addView(legend(ui, "逐位直通", SignalChainTone.YES), ui.weight());
        first.addView(legend(ui, "GPU 参与", SignalChainTone.GPU), ui.weight());
        body.addView(first);
        LinearLayout second = ui.row();
        second.addView(legend(ui, "改变样本", SignalChainTone.NO), ui.weight());
        second.addView(legend(ui, "源有损", SignalChainTone.LOSSY), ui.weight());
        body.addView(second);
    }

    private static void addLine(LinearLayout body, PlayerUi ui, RemoteSignalFacts.Line line, boolean first) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPaddingRelative(ui.dp(10), ui.dp(first ? 13 : 9), ui.dp(10), ui.dp(first ? 13 : 9));
        if (first) row.setBackground(ui.box(ui.raised, 8, false));
        addMarker(row, ui, line.tone(), first);
        LinearLayout text = ui.stack();
        int color = first ? line.tone().textColor(ui.lightTheme) : ui.ink;
        text.addView(ui.label(line.title(), first ? 17 : 14, color, true));
        if (!line.detail().isEmpty()) text.addView(ui.label(line.detail(), 12, ui.muted, false));
        row.addView(text, ui.weight());
        if (line.gpu()) {
            ui.gap(row, 8);
            TextView badge = ui.label("GPU", 12, SignalChainTone.GPU.textColor(ui.lightTheme), true);
            badge.setContentDescription(UiStrings.t("GPU 参与"));
            row.addView(badge, ui.size(-2, -2));
        }
        body.addView(row);
        if (!first) ui.rule(body);
    }

    private static LinearLayout legend(PlayerUi ui, String label, SignalChainTone tone) {
        LinearLayout item = ui.row();
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPaddingRelative(ui.dp(10), ui.dp(6), ui.dp(8), ui.dp(4));
        addMarker(item, ui, tone, false);
        item.addView(ui.label(UiStrings.t(label), 12, ui.muted, false), ui.weight());
        return item;
    }

    private static void addMarker(LinearLayout row, PlayerUi ui, SignalChainTone tone, boolean bar) {
        View marker = new View(row.getContext());
        marker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(tone.color(ui.lightTheme));
        shape.setShape(bar ? GradientDrawable.RECTANGLE : GradientDrawable.OVAL);
        if (bar) shape.setCornerRadius(ui.dp(2));
        marker.setBackground(shape);
        row.addView(marker, ui.size(bar ? 4 : 8, bar ? 34 : 8));
        ui.gap(row, 9);
    }
}
