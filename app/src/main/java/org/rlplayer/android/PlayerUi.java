package org.rlplayer.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class PlayerUi {
    final Context context;
    public final int bg, side, panel, raised, field, ink, copy, muted, line, accent, onAccent, tint;
    final boolean lightTheme;

    public PlayerUi(Context context, boolean studio, boolean light) {
        this.context = context;
        this.lightTheme = light;
        String[] colors;
        boolean remote = context instanceof MainActivity && ((MainActivity) context).remoteMode();
        if (remote) colors = light
                ? new String[]{"eaf0f7","dce6f0","f7faff","d9e5f1","ffffff","1b3045","304b62","4a6178","afc2d4",studio ? "796039" : "285d86","ffffff","d2e4f3"}
                : new String[]{"172332","101b29","203146","2a3e54","182a3c","edf4fc","c8d8e8","a5bbcf","42596f",studio ? "efcb94" : "a3cbed","122537","2b435a"};
        else if (studio) colors = light
                ? new String[]{"eff2ea","edf2ed","f8f8ee","e6efe4","fffdf6","182e29","344f46","4f665d","bdc9ba","795d30","fff9ef","e5e8d9"}
                : new String[]{"1b2523","122124","28312d","343e37","192522","eff2e9","ccdad3","adc2bc","43534b","e5c38a","342618","3c4034"};
        else colors = light
                ? new String[]{"f3f6f1","edf2ed","ffffff","e6efe8","ffffff","182e29","344f46","4f665d","b8c9be","295d4c","ffffff","dceade"}
                : new String[]{"101c1e","122124","1c3032","213739","132629","eff4ed","ccdad3","adc2bc","3a5050","b9dcc6","132f26","2b4443"};
        bg = color(colors[0]); side = color(colors[1]); panel = color(colors[2]); raised = color(colors[3]);
        field = color(colors[4]); ink = color(colors[5]); copy = color(colors[6]); muted = color(colors[7]);
        line = color(colors[8]); accent = color(colors[9]); onAccent = color(colors[10]); tint = color(colors[11]);
    }

    public boolean largeScreen() { return context instanceof MainActivity activity && activity.largeScreen(); }

    int textSp(int sp) {
        if (!largeScreen() || sp >= 24) return sp;
        int increase = sp <= 12 ? 4 : sp <= 17 ? 3 : 4;
        return sp + (context.getResources().getConfiguration().fontScale >= 1.35f ? increase / 2 : increase);
    }

    public int dp(float n) { return Math.round(context.getResources().getDisplayMetrics().density * n); }
    static int color(String hex) { return Color.parseColor("#" + hex); }
    public LinearLayout stack() { return layout(LinearLayout.VERTICAL); }
    public LinearLayout row() { return layout(LinearLayout.HORIZONTAL); }
    public android.widget.EditText input(String hint) {
        android.widget.EditText value = new android.widget.EditText(context);
        value.setSingleLine(true); value.setHint(hint); value.setTextSize(textSp(15));
        value.setMinHeight(dp(largeScreen() ? 54 : 44)); value.setPadding(dp(12), dp(3), dp(10), dp(3));
        value.setTextColor(ink); value.setHintTextColor(muted);
        value.setBackground(box(field, 9, true));
        return value;
    }
    void inputError(android.widget.EditText field, String message) {
        LinearLayout group = (LinearLayout) field.getParent();
        TextView error = group.findViewWithTag(field);
        if (error == null) {
            error = label("", 13, lightTheme ? 0xff913e27 : 0xfff0ba9e, false);
            error.setTag(field);
            error.setPadding(dp(3), dp(4), 0, dp(5));
            error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            group.addView(error, group.indexOfChild(field) + 1);
            TextView notice = error;
            field.addTextChangedListener(new android.text.TextWatcher() {
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                public void onTextChanged(CharSequence s, int start, int before, int count) { notice.setVisibility(View.GONE); }
                public void afterTextChanged(android.text.Editable editable) {}
            });
        }
        error.setText(message); error.setVisibility(View.VISIBLE); field.requestFocus();
    }
    private LinearLayout layout(int orientation) {
        LinearLayout result = new LinearLayout(context);
        result.setOrientation(orientation);
        if (orientation == LinearLayout.HORIZONTAL) result.setGravity(Gravity.CENTER_VERTICAL);
        return result;
    }

    public TextView label(String value, int sp, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(textSp(sp));
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    TextView oneLine(String value, int sp, int color, boolean bold) {
        TextView view = label(value, sp, color, bold);
        view.setSingleLine();
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    public LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, -2, 1); }
    public LinearLayout.LayoutParams size(int width, int height) {
        return new LinearLayout.LayoutParams(width < 0 ? width : dp(width), height < 0 ? height : dp(height));
    }
    public void gap(LinearLayout parent, int amount) {
        View gap = new View(context);
        parent.addView(gap, parent.getOrientation() == LinearLayout.VERTICAL ? size(1, amount) : size(amount, 1));
    }
    public void rule(LinearLayout parent) {
        View rule = new View(context);
        rule.setBackgroundColor(line);
        parent.addView(rule, new LinearLayout.LayoutParams(-1, 1));
    }

    public GradientDrawable box(int fill, int radius, boolean stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (stroke) drawable.setStroke(1, line);
        return drawable;
    }

    public void click(View view, String description, Runnable action) {
        if (description != null) view.setContentDescription(description);
        focusControl(view);
        view.setOnClickListener(v -> action.run());
    }

    void focusControl(View view) {
        android.graphics.drawable.StateListDrawable focus = new android.graphics.drawable.StateListDrawable();
        focus.addState(new int[]{android.R.attr.state_enabled, android.R.attr.state_focused}, focusRing());
        focus.addState(new int[0], new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        view.setForeground(new RippleDrawable(ColorStateList.valueOf(0x2988a892), focus, box(Color.WHITE, 9, false)));
        view.setFocusable(true);
    }

    void focusList(android.widget.AbsListView list) {
        android.graphics.drawable.StateListDrawable selector = new android.graphics.drawable.StateListDrawable();
        selector.addState(new int[]{android.R.attr.state_pressed}, box(tint, 9, false));
        selector.addState(new int[]{android.R.attr.state_focused}, focusRing());
        selector.addState(new int[0], new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        list.setDrawSelectorOnTop(true);
        list.setSelector(selector);
    }

    private GradientDrawable focusRing() {
        GradientDrawable ring = box(Color.TRANSPARENT, 9, false);
        ring.setStroke(dp(largeScreen() ? 3 : 2), ink);
        return ring;
    }

    public TextView chip(String value, boolean active, Runnable action) {
        TextView result = label(value, 13, active ? onAccent : copy, active);
        result.setGravity(Gravity.CENTER);
        result.setMinHeight(dp(largeScreen() ? 49 : 40));
        result.setPadding(dp(14), dp(8), dp(14), dp(8));
        result.setBackground(box(active ? accent : field, 10, !active));
        result.setSelected(active);
        if (action != null) click(result, null, action);
        return result;
    }

    public TextView pill(String value, boolean active, Runnable action) {
        TextView result = label(value, 12, active ? onAccent : copy, active);
        result.setGravity(Gravity.CENTER);
        result.setMinHeight(dp(largeScreen() ? 42 : 34));
        result.setPadding(dp(12), dp(5), dp(12), dp(5));
        result.setBackground(box(active ? accent : field, 20, !active));
        result.setSelected(active);
        if (action != null) click(result, null, action);
        return result;
    }

    public TextView badge(String value, boolean highlight) {
        TextView view = label(value, 11, highlight ? accent : muted, highlight);
        view.setPadding(dp(8), dp(3), dp(8), dp(3));
        view.setBackground(box(highlight ? tint : raised, 8, false));
        return view;
    }

    public LinearLayout card() {
        LinearLayout box = stack();
        box.setPadding(dp(16), dp(14), dp(16), dp(14));
        box.setBackground(box(panel, 14, true));
        return box;
    }

    public LinearLayout softCard() {
        LinearLayout box = stack();
        box.setPadding(dp(16), dp(14), dp(16), dp(14));
        box.setBackground(box(tint, 14, false));
        return box;
    }

    Icon icon(String name, int color) { return new Icon(context, name, color); }
    public View symbol(String name, int color) { return icon(name, color); }
    public View iconButton(String name, String description, Runnable action) {
        Icon icon = icon(name, copy);
        click(icon, description, action);
        return icon;
    }
    View disc(boolean playing, Runnable action) {
        Icon icon = icon(playing ? "pause" : "play", onAccent);
        icon.setBackground(box(accent, 70, false));
        click(icon, playing ? UiStrings.t("暂停") : UiStrings.t("播放"), action);
        return icon;
    }

    static final class Icon extends View {
        private String name;
        private int color;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path outline = new Path();

        Icon(Context context, String name, int color) { super(context); this.name = name; this.color = color; }
        void change(String name, int color) {
            if (this.name.equals(name) && this.color == color) return;
            this.name = name;
            this.color = color;
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float scale = Math.min(getWidth(), getHeight()) * .50f / 24f;
            canvas.save();
            canvas.translate((getWidth() - 24 * scale) / 2, (getHeight() - 24 * scale) / 2);
            canvas.scale(scale, scale);
            if (getLayoutDirection() == View.LAYOUT_DIRECTION_RTL && ("back".equals(name) || "forward".equals(name)))
                canvas.scale(-1, 1, 12, 12);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.65f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            switch (name) {
                case "listen":
                    canvas.drawArc(3, 2, 21, 21, 180, 180, false, paint);
                    rect(canvas, 3, 11, 8, 20); rect(canvas, 16, 11, 21, 20); break;
                case "library":
                    rect(canvas, 3, 3, 7, 21); rect(canvas, 8, 3, 12, 21);
                    path(canvas, 13,4, 17,3, 22,20, 18,21, 13,4); break;
                case "studio":
                    path(canvas,3,5,12,5); path(canvas,16,5,21,5); path(canvas,12,2,12,8);
                    path(canvas,3,12,8,12); path(canvas,12,12,21,12); path(canvas,8,9,8,15);
                    path(canvas,3,19,15,19); path(canvas,19,19,21,19); path(canvas,15,16,15,22); break;
                case "device":
                    rect(canvas, 2,4,13,17); rect(canvas, 15,6,22,21); path(canvas,5,20,11,20);
                    canvas.drawCircle(18.5f,17, .6f, paint); break;
                case "search":
                    canvas.drawCircle(10,10,6.5f,paint); path(canvas,15,15,21,21); break;
                case "back": path(canvas,15,4,7,12,15,20); break;
                case "forward": path(canvas,9,5,16,12,9,19); break;
                case "check": path(canvas,3,12,9,18,21,5); break;
                case "lyrics":
                    path(canvas,3,5,21,5); path(canvas,3,10,16,10); path(canvas,3,15,20,15); path(canvas,3,20,13,20); break;
                case "speaker":
                    rect(canvas,5,2,19,22); canvas.drawCircle(12,15,4,paint); canvas.drawCircle(12,6,1,paint); break;
                case "bluetooth":
                    path(canvas,6,7,18,17,12,22,12,2,18,7,6,17); break;
                case "usb":
                    rect(canvas,6,9,18,20); rect(canvas,8,4,16,9); path(canvas,10,6,10,7); path(canvas,14,6,14,7);
                    path(canvas,12,20,12,23); break;
                case "pc":
                    rect(canvas,2,3,22,16); path(canvas,12,16,12,21); path(canvas,7,21,17,21); break;
                case "artist":
                    canvas.drawCircle(12,7,4,paint); canvas.drawArc(3,13,21,27,180,180,false,paint); break;
                case "playlistAdd":
                    path(canvas,2,5,17,5); path(canvas,2,10,13,10); path(canvas,2,15,9,15);
                    path(canvas,17,12,17,22); path(canvas,12,17,22,17); break;
                case "close": path(canvas,5,5,19,19); path(canvas,19,5,5,19); break;
                case "down": path(canvas,5,9,12,16,19,9); break;
                case "next": path(canvas,20,4,20,20); triangle(canvas,4,4,16,12,4,20); break;
                case "prev": path(canvas,4,4,4,20); triangle(canvas,20,4,8,12,20,20); break;
                case "play": triangle(canvas,6,3,21,12,6,21); break;
                case "pause":
                    paint.setStyle(Paint.Style.FILL); rect(canvas,5,4,10,20); rect(canvas,14,4,19,20); break;
                case "stop":
                    paint.setStyle(Paint.Style.FILL); rect(canvas,5,5,19,19); break;
                case "queue":
                    path(canvas,3,6,15,6); path(canvas,3,11,12,11); path(canvas,3,16,9,16);
                    path(canvas,16,17,16,8,21,7); canvas.drawOval(11,15,16,20,paint); break;
                case "chain": path(canvas,2,12,7,12,10,4,14,20,17,12,22,12); break;
                case "heart": case "heartFill":
                    outline.rewind();
                    outline.moveTo(12,21); outline.cubicTo(6,16,2,13,2,8); outline.cubicTo(2,3,8,2,12,7);
                    outline.cubicTo(16,2,22,3,22,8); outline.cubicTo(22,13,18,16,12,21);
                    if (name.equals("heartFill")) paint.setStyle(Paint.Style.FILL);
                    canvas.drawPath(outline, paint); break;
                case "shuffle":
                    path(canvas,2,6,6,6,16,18,22,18,19,15); path(canvas,22,18,19,21);
                    path(canvas,2,18,6,18,16,6,22,6,19,3); path(canvas,22,6,19,9); break;
                case "repeat": case "repeatOne":
                    path(canvas,3,10,3,6,20,6,17,3); path(canvas,20,6,17,9);
                    path(canvas,21,14,21,18,4,18,7,15); path(canvas,4,18,7,21);
                    if (name.equals("repeatOne")) path(canvas,11,11,13,10,13,15); break;
                case "folder": path(canvas,2,19,2,5,10,5,13,8,22,8,22,19,2,19); break;
                case "cast": path(canvas,2,5,22,5,22,19,13,19); canvas.drawArc(0,11,16,27,270,90,false,paint);
                    canvas.drawArc(0,15,8,23,270,90,false,paint); canvas.drawCircle(2,21,.7f,paint); break;
                case "more":
                    paint.setStyle(Paint.Style.FILL); for (int x = 5; x <= 19; x += 7) canvas.drawCircle(x,12,1.5f,paint);
                    break;
                case "plus": path(canvas,3,12,21,12); path(canvas,12,3,12,21); break;
                case "eq":
                    path(canvas,5,4,5,20); path(canvas,12,4,12,20); path(canvas,19,4,19,20);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(5,9,2.2f,paint);
                    canvas.drawCircle(12,15,2.2f,paint);
                    canvas.drawCircle(19,8,2.2f,paint);
                    paint.setStyle(Paint.Style.STROKE);
                    break;
                case "info":
                    canvas.drawCircle(12,12,9,paint);
                    path(canvas,12,11,12,17);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(12,7.5f,1.1f,paint);
                    paint.setStyle(Paint.Style.STROKE);
                    break;
                case "battery":
                    rect(canvas,3,6,19,18);
                    path(canvas,21,10,21,14);
                    path(canvas,11,9,9,12,13,12,11,15);
                    break;
                case "headset":
                    canvas.drawArc(4,3,20,19,180,180,false,paint);
                    rect(canvas,3,11,7,18); rect(canvas,17,11,21,18);
                    path(canvas,17,18,17,20,13,21);
                    break;
                case "music": path(canvas,10,17,10,5,21,2,21,14); canvas.drawOval(3,15,10,21,paint); canvas.drawOval(14,12,21,18,paint); break;
                default:
                    canvas.drawCircle(12,12,8,paint); canvas.drawCircle(12,12,3,paint);
                    for (int i=0; i<8; i++) { path(canvas,12,1,12,3.5f); canvas.rotate(45,12,12); }
            }
            canvas.restore();
        }
        private void rect(Canvas c,float left,float top,float right,float bottom) {
            c.drawRoundRect(left,top,right,bottom,1.5f,1.5f,paint);
        }
        private void path(Canvas c,float... points) {
            outline.rewind();
            outline.moveTo(points[0], points[1]);
            for (int i=2;i<points.length;i+=2) outline.lineTo(points[i], points[i+1]);
            c.drawPath(outline,paint);
        }
        private void triangle(Canvas c,float x,float y,float a,float b,float d,float e) {
            paint.setStyle(Paint.Style.FILL); path(c,x,y,a,b,d,e,x,y); paint.setStyle(Paint.Style.STROKE);
        }
    }
}
