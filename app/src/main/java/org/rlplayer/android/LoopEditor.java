package org.rlplayer.android;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;

/** The draft belongs to the sheet; only an explicit apply changes playback. */
final class LoopEditor {
    static void show(MainActivity host) {
        PlaybackService service=host.outputService();
        if(service==null || host.castActive() || host.remoteMode()) {
            host.toast("请在本机播放歌曲后选段");return;
        }
        PlaybackService.State s=service.state();
        if(s.track==null || s.durationMs<500){host.toast("请等歌曲时长确定后再选段");return;}
        PlayerUi ui=host.ui();
        PlayerSheet sheet=new PlayerSheet(host,"波形选段循环");
        sheet.body.addView(ui.label(s.track.title,18,ui.ink,true));
        TextView label=ui.label("",15,ui.ink,true);
        RegionView graph=new RegionView(ui,label,s.durationMs,s.positionMs,service.region());
        sheet.body.addView(label);
        sheet.body.addView(graph,ui.size(-1,135));
        LinearLayout controls=ui.row();
        controls.addView(ui.chip("放大",false,()->graph.zoom(.5)),ui.weight());
        controls.addView(ui.chip("缩小",false,()->graph.zoom(2)),ui.weight());
        controls.addView(ui.chip("全曲",false,()->graph.zoom(Double.POSITIVE_INFINITY)),ui.weight());
        sheet.body.addView(controls);
        TextView detail=ui.label("拖两端调整边界，拖选区整体移动。在空白处拖出新选区。放大后拖底部时间条平移。",13,ui.muted,false);
        sheet.body.addView(detail);
        sheet.option("应用循环","最短半秒 · 从选段开头开始，暂停时保持暂停",service.region()!=null,()->{
            if(!service.loop(s.track.id,graph.a,graph.b)) host.toast("歌曲已更换或选段过短");
        });
        sheet.option("清除循环","恢复整曲播放",service.region()==null,service::clearLoop);
        sheet.present();
        var job=host.analysisWorker().submit(()->{
            float[] samples;
            try {
                samples=PlaybackWaveform.extract(s.track,host,new LocalAudio(host,host.getCacheDir()),host.getCacheDir(),1024);
            } catch (Exception | LinkageError unavailable) { samples=new float[0]; }
            float[] done=samples;
            host.runOnUiThread(()->{
                if(host.closed()||!graph.isAttachedToWindow())return;
                graph.samples=done;graph.invalidate();
                if(done.length==0)detail.append("\n此音源暂无波形，可以按时间选段。");
            });
        });
        sheet.onDismiss(()->job.cancel(true));
    }

    static final class RegionView extends View {
        final PlayerUi ui;
        final TextView label;
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        final long duration;
        long a,b,offset,span;
        float[] samples=new float[0];
        private int drag;
        private float down;
        private long left,right,oldOffset;
        RegionView(PlayerUi ui,TextView label,long duration,long position,PlaybackService.Region region){
            super(ui.context);
            this.ui=ui;this.label=label;this.duration=duration;span=duration;
            a=clamp(region==null?position:region.start(),0,duration-500);
            b=clamp(region==null?a+10000:region.end(),a+500,duration);
            setContentDescription("波形选段");refresh();
        }
        private static long clamp(long x,long lo,long hi){return Math.max(lo,Math.min(x,hi));}
        void zoom(double factor){
            long center=(a+b)/2;
            span=clamp(Math.round(span*factor),Math.min(duration,2000),duration);
            offset=clamp(center-span/2,0,duration-span);refresh();
        }
        private static String time(long t){
            return String.format(Locale.ROOT,"%d:%02d.%03d",t/60000,(t/1000)%60,t%1000);
        }
        private void refresh(){
            label.setText("循环 "+time(a)+" → "+time(b)+"\n视窗 "+time(offset)+" → "+time(offset+span));
            invalidate();
        }
        private float x(long t){return getWidth()*(float)(t-offset)/span;}
        private long t(float x){return clamp(offset+Math.round(span*(double)x/getWidth()),0,duration);}
        @Override protected void onDraw(Canvas c){
            int w=getWidth(),h=getHeight()-ui.dp(29);
            paint.setColor(ui.accent);paint.setAlpha(46);
            c.drawRect(x(a),0,x(b),h,paint);
            for(int i=0;i<w;i+=2){
                long at=t(i);
                float value=samples.length==0?0:samples[(int)Math.min(samples.length-1,at*samples.length/duration)];
                float amp=Math.max(1,h*.42f*value);
                paint.setColor(at>=a&&at<=b?ui.accent:ui.muted);paint.setStrokeWidth(1);
                c.drawLine(i,h*.5f-amp,i,h*.5f+amp,paint);
            }
            paint.setColor(ui.accent);paint.setStrokeWidth(ui.dp(2));
            c.drawLine(x(a),0,x(a),h,paint);c.drawLine(x(b),0,x(b),h,paint);
            c.drawCircle(x(a),ui.dp(8),ui.dp(7),paint);c.drawCircle(x(b),h-ui.dp(8),ui.dp(7),paint);
            paint.setStrokeWidth(ui.dp(6));paint.setColor(ui.line);
            float y=(h+getHeight())*.5f;c.drawLine(0,y,w,y,paint);
            paint.setColor(ui.accent);c.drawLine(w*(float)offset/duration,y,w*(float)(offset+span)/duration,y,paint);
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            float x=event.getX();
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN:
                    if(getParent()!=null)getParent().requestDisallowInterceptTouchEvent(true);
                    down=x;left=a;right=b;oldOffset=offset;
                    float da=Math.abs(x-x(a)), db=Math.abs(x-x(b));
                    drag=event.getY()>=getHeight()-ui.dp(29)?4:Math.min(da,db)<ui.dp(14)
                            ?(da<db?1:2):t(x)>a&&t(x)<b?3:5;
                    return true;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_UP:
                    long delta=Math.round((x-down)*(double)span/getWidth());
                    switch(drag){
                        case 1 -> a=clamp(left+delta,0,b-500);
                        case 2 -> b=clamp(right+delta,a+500,duration);
                        case 3 -> {a=clamp(left+delta,0,duration-(right-left));b=a+right-left;}
                        case 4 -> offset=clamp(oldOffset+Math.round((x-down)*(double)duration/getWidth()),0,duration-span);
                        case 5 -> {a=Math.min(duration-500,Math.min(t(down),t(x)));b=Math.max(a+500,Math.max(t(down),t(x)));}
                    }
                    refresh();
                    if(event.getActionMasked()==MotionEvent.ACTION_UP){drag=0;performClick();}
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    a=left;b=right;offset=oldOffset;drag=0;refresh();return true;
                default:return true;
            }
        }
        @Override public boolean performClick(){super.performClick();return true;}
    }
}
