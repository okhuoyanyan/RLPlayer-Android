package org.rlplayer.android;

import android.annotation.SuppressLint;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class EqResponseView extends View {
    interface Nodes {
        boolean select(int band);
        void move(int band, double frequency, double gain);
    }

    private static final int POINTS = 192;
    private static final int[] GRID_HZ = {20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000};
    private static final double SPAN = Math.log(EqFrequencyResponse.MAX_HZ / EqFrequencyResponse.MIN_HZ);
    private final PlayerUi ui;
    private final Nodes nodes;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF plot = new RectF();
    private final Path path = new Path();
    private final double[] values = new double[POINTS + 1];
    private List<EqFrequencyResponse.Band> bands = Collections.emptyList();
    private int selected = -1, dragged = -1, rate = 44100;
    private boolean enabled = true;
    private double upper = 24, lower = -24, dragUpper, dragLower;

    EqResponseView(PlayerUi ui, Nodes nodes) {
        super(ui.context);
        this.ui = ui;
        this.nodes = nodes;
        setBackground(ui.box(ui.field, 12, true));
        setContentDescription(UiStrings.t("均衡器频率响应图，可拖动频段节点"));
    }

    void update(List<EqFrequencyResponse.Band> bands, int selected, double preamp, boolean enabled, int rate) {
        this.bands = bands;
        this.selected = selected;
        this.enabled = enabled;
        this.rate = rate;
        EqFrequencyResponse.Curve curve = new EqFrequencyResponse.Curve(bands, preamp, enabled, rate);
        double max = 18, min = -24;
        for (int point = 0; point <= POINTS; point++) {
            double value = curve.db(frequency(point / (double) POINTS));
            values[point] = value;
            min = Math.min(min, value);
            max = Math.max(max, value);
        }
        if (dragged == -1) {
            upper = Math.ceil(max / 12) * 12;
            lower = Math.floor(min / 12) * 12;
        }
        invalidate();
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        plot.set(ui.dp(36), ui.dp(17), width - ui.dp(19), height - ui.dp(27));
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (plot.isEmpty()) return;
        paint.setStrokeWidth(ui.dp(1));
        paint.setTextSize(ui.dp(9));
        paint.setTextAlign(Paint.Align.RIGHT);
        for (double db = lower; db <= upper; db += upper - lower > 72 ? 24 : 12) {
            float y = level(db, lower, upper);
            paint.setColor(db == 0 ? ui.muted : ui.line);
            canvas.drawLine(plot.left, y, plot.right, y, paint);
            paint.setColor(ui.muted);
            canvas.drawText(String.format(Locale.ROOT, "%+.0f", db), plot.left - ui.dp(5), y + ui.dp(3), paint);
        }
        paint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < GRID_HZ.length; i++) {
            int hz = GRID_HZ[i];
            float x = xpos(hz);
            paint.setColor(ui.line);
            canvas.drawLine(x, plot.top, x, plot.bottom, paint);
            if (getWidth() < ui.dp(390) && (i == 1 || i == 3 || i == 6 || i == 8)) continue;
            paint.setColor(ui.muted);
            String label = hz < 1000 ? Integer.toString(hz) : hz / 1000 + "k";
            canvas.drawText(label, x, plot.bottom + ui.dp(15), paint);
        }
        if (rate / 2.0 < EqFrequencyResponse.MAX_HZ) {
            paint.setColor(ui.bg);
            canvas.drawRect(xpos(rate / 2.0), plot.top, plot.right, plot.bottom, paint);
        }
        int stop = (int) Math.min(POINTS, Math.max(0, POINTS * fraction(rate / 2.0)));
        path.reset();
        path.moveTo(plot.left, level(values[0], lower, upper));
        for (int i = 1; i <= stop; i++) {
            path.lineTo(plot.left + plot.width() * i / POINTS, level(values[i], lower, upper));
        }
        paint.setColor(enabled ? ui.accent : ui.muted);
        paint.setStrokeWidth(ui.dp(2));
        paint.setStyle(Paint.Style.STROKE);
        canvas.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < bands.size(); i++) {
            EqFrequencyResponse.Band band = bands.get(i);
            float x = xpos(band.hz), y = level(band.db, lower, upper);
            paint.setColor(i == selected ? ui.accent : band.enabled && enabled ? ui.tint : ui.raised);
            canvas.drawCircle(x, y, ui.dp(i == selected ? 12 : 9), paint);
            paint.setColor(i == selected ? ui.onAccent : ui.ink);
            canvas.drawText(Integer.toString(i + 1), x, y + ui.dp(3), paint);
        }
    }

    static double frequency(double fraction) { return EqFrequencyResponse.MIN_HZ * Math.exp(SPAN * fraction); }

    static double fraction(double hz) { return Math.log(hz / EqFrequencyResponse.MIN_HZ) / SPAN; }

    private float xpos(double hz) {
        return plot.left + plot.width() * (float) EqFrequencyResponse.clamp(fraction(hz), 0, 1);
    }

    private float level(double db, double low, double high) {
        return plot.bottom - plot.height() * (float) EqFrequencyResponse.clamp((db - low) / (high - low), 0, 1);
    }

    @SuppressLint("ClickableViewAccessibility") // Every node also has a labeled, focusable band selector.
    @Override public boolean onTouchEvent(MotionEvent event) {
        if (plot.isEmpty()) return false;
        float x = event.getX(), y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                double best = ui.dp(26);
                int index = -1;
                for (int i = 0; i < bands.size(); i++) {
                    EqFrequencyResponse.Band band = bands.get(i);
                    double distance = Math.hypot(x - xpos(band.hz), y - level(band.db, lower, upper));
                    if (distance < best) { best = distance; index = i; }
                }
                if (index < 0 || !nodes.select(index)) return false;
                dragged = index;
                dragLower = lower;
                dragUpper = upper;
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragged < 0) return false;
                double hz = frequency(EqFrequencyResponse.clamp((x - plot.left) / plot.width(), 0, 1));
                double db = dragLower + (dragUpper - dragLower) * (plot.bottom - y) / plot.height();
                nodes.move(dragged, Math.rint(Math.min(hz, .49 * rate)), Math.rint(10 * EqFrequencyResponse.clamp(db, -24, 24)) / 10);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragged < 0) return false;
                dragged = -1;
                getParent().requestDisallowInterceptTouchEvent(false);
                if (event.getActionMasked() == MotionEvent.ACTION_UP) performClick();
                return true;
            default:
                return false;
        }
    }

    @Override public boolean performClick() { return super.performClick(); }
}

