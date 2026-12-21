package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.function.IntConsumer;

/** Positive offset shows a line earlier. Never edit the original lyric file or the audio clock. */
final class LyricTuning {
    static final int MODE_WATERFALL = 0, MODE_SINGLE_LINE = 1;

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("lyric-tuning", Context.MODE_PRIVATE);
    }
    static int scale(Context context) { return prefs(context).getInt("scale", 100); }
    static void setScale(Context context, int percent) {
        prefs(context).edit().putInt("scale", Math.max(70, Math.min(170, percent))).apply();
    }
    static int offset(Context context, String track) { return prefs(context).getInt("ms:" + track, 0); }
    static int displayMode(Context context) { return prefs(context).getInt("display_mode", MODE_WATERFALL); }
    static void setDisplayMode(Context context, int mode) {
        prefs(context).edit().putInt("display_mode", mode == MODE_SINGLE_LINE ? MODE_SINGLE_LINE : MODE_WATERFALL).apply();
    }
    static boolean bilingualSplit(Context context) { return prefs(context).getBoolean("bilingual_split", true); }
    static void setBilingualSplit(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("bilingual_split", enabled).apply();
    }
    static String aiTask(Context context, String trackId) {
        String specific = trackId == null || trackId.isEmpty() ? "" : prefs(context).getString("ai:" + trackId, "");
        return !specific.isEmpty() ? specific : prefs(context).getString("ai_default", "none");
    }
    static void setAiTask(Context context, String trackId, String taskTag) {
        SharedPreferences.Editor e = prefs(context).edit();
        String clean = taskTag == null || taskTag.isEmpty() ? "none" : taskTag;
        if (trackId == null || trackId.isEmpty()) e.putString("ai_default", clean);
        else if ("none".equals(clean)) e.remove("ai:" + trackId);
        else e.putString("ai:" + trackId, clean);
        e.apply();
    }
    static float size(Context context, int base) { return base * scale(context) / 100f; }
    static long display(long position, int offset) { return position < 0 ? -1 : position + offset; }
    static long seek(long timestamp, int offset) { return Math.max(0, timestamp - offset); }
    static void save(Context c, String id, int percent, int ms) {
        if (id.isEmpty() || percent < 70 || percent > 170 || ms < -15000 || ms > 15000)
            throw new IllegalArgumentException();
        SharedPreferences.Editor e = prefs(c).edit().putInt("scale", percent);
        if (ms == 0) e.remove("ms:" + id); else e.putInt("ms:" + id, ms);
        if (!e.commit() && c instanceof MainActivity host) host.toast(UiStrings.t("无法保存歌词设置"));
    }
    static void show(MainActivity host, String id, Runnable refresh) {
        PlayerUi ui = host.ui();
        LinearLayout body = ui.stack();
        TextView font = ui.label("",16,ui.ink,true);
        body.addView(font);
        SeekBar scale = slider(host,body,20,(scale(host)-70)/5,n -> {
            int pct = 70+5*n;
            font.setText(UiStrings.t("全部歌词字号") + " · " + pct + "%");
            font.setTextSize(16*pct/100f);
        });
        TextView delay = ui.label("",16,ui.ink,true);
        body.addView(delay);
        SeekBar time = slider(host,body,300,150+offset(host,id)/100,n ->
                delay.setText(UiStrings.t("本曲") + " · " +
                (n==150 ? UiStrings.t("原始时间") : UiStrings.t(n<150?"延后":"提前")+" "+Math.abs(n-150)/10.0+" s")));
        LinearLayout buttons = ui.row();
        buttons.addView(ui.chip(UiStrings.t("延后")+" 0.1 s",false,()->time.setProgress(time.getProgress()-1)),ui.weight());
        buttons.addView(ui.chip(UiStrings.t("提前")+" 0.1 s",false,()->time.setProgress(time.getProgress()+1)),ui.weight());
        body.addView(buttons);
        body.addView(ui.chip(UiStrings.t("恢复本曲时间"),false,()->time.setProgress(150)));
        host.dialog().setTitle(UiStrings.t("歌词字号与同步")).setView(body)
                .setNeutralButton(UiStrings.t("恢复默认"),(d,n)->{ save(host,id,100,0); refresh.run(); })
                .setNegativeButton(UiStrings.t("取消"),null).setPositiveButton(UiStrings.t("保存"),(d,n)->{
                    save(host,id,70+5*scale.getProgress(),(time.getProgress()-150)*100); refresh.run();
                }).show();
    }
    private static SeekBar slider(MainActivity c, LinearLayout parent,int max,int initial,IntConsumer label) {
        SeekBar s=new SeekBar(c);s.setMax(max);s.setProgress(initial);
        label.accept(initial);
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar b,int n,boolean user){ label.accept(n); }
            public void onStartTrackingTouch(SeekBar b){}
            public void onStopTrackingTouch(SeekBar b){}
        });
        parent.addView(s,c.ui().size(-1,48));return s;
    }
}
