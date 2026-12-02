package org.rlplayer.android;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

final class FirChart extends View {
    private static final AtomicBoolean busy=new AtomicBoolean();
    private final PlayerUi ui;
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final JSONArray curve;
    private final int column;
    private final float top,bottom,end;
    private int marker=-1;

    static void show(MainActivity a, StudioBank config, int in){
        if(in<=0){a.toast("请先选择歌曲");return;}
        if(!busy.compareAndSet(false,true)){a.toast("正在计算上一次测量");return;}
        JSONObject e=config.effects;
        a.toast("正在计算滤波曲线");
        new Thread(()->{
            try{
                JSONObject values=new JSONObject(NativeDsp.measureFir(in,in*config.multiplier,config.preset,
                        e.optInt("taps"),e.optInt("twoStage"),e.optDouble("phaseMix",-1),
                        e.optDouble("firAtten",0),e.optDouble("firTransition",0)));
                a.runOnUiThread(()->{
                    if(a.isFinishing()||a.isDestroyed())return;
                    PlayerSheet sheet=new PlayerSheet(a,"数字滤波测量");
                    PlayerUi ui=a.ui();
                    sheet.body.addView(ui.label(String.format(Locale.ROOT,"%s · %d → %d Hz\n%d 级 · %d 系数 · 目标 %.0f dB / %.2f%%\n从 %d Hz 到输出频带上限，峰值 %.1f dB（%.1f Hz）。扫描间隔 %.2f Hz。",
                            config.preset,in,in*config.multiplier,values.optInt("stages"),values.optInt("coefficients"),
                            values.optDouble("atten"),100*values.optDouble("transition"),in/2,values.optDouble("stop"),
                            values.optDouble("peakHz"),values.optDouble("step")),13,ui.ink,false));
                    sheet.body.addView(ui.label("触摸曲线读数。每段显示幅度最大的点，低于 −60 dB 的群延迟不显示。",13,ui.muted,false));
                    for(int i=0;i<3;i++){
                        String name=i==0?"输入频带 · 幅度 dB":i==1?"全频带 · 幅度 dB":"输入频带 · 群延迟 ms";
                        sheet.body.addView(ui.label(name,14,ui.ink,true));
                        FirChart chart=new FirChart(a,values.optJSONArray(i==1?"full":"focus"),i==2?2:1);
                        chart.setContentDescription(name);
                        sheet.body.addView(chart,-1,ui.dp(160));
                    }
                    sheet.present();
                });
            }catch(Exception x){a.runOnUiThread(()->a.toast("测量失败 · "+x.getMessage()));}
            finally{busy.set(false);}
        },"filter-measure").start();
    }
    private FirChart(MainActivity a,JSONArray data,int col){
        super(a);
        ui=a.ui();curve=data;column=col;
        float lo=0,hi=0;
        for(int i=0;i<data.length();i++){
            float v=value(i,col);if(!Float.isFinite(v))continue;
            lo=Math.min(lo,v);hi=Math.max(hi,v);
        }
        end=value(curve.length()-1,0);
        top=col==1?Math.max(3,hi):Math.max(.01f,hi*1.1f);
        bottom=col==1?Math.max(-260,Math.min(-120,lo)):lo;
    }
    private float value(int i,int c){return (float)curve.optJSONArray(i).optDouble(c);}
    @Override public boolean onTouchEvent(MotionEvent event){
        if(event.getActionMasked()==MotionEvent.ACTION_UP)performClick();
        marker=Math.max(0,Math.min(curve.length()-1,Math.round((curve.length()-1)
                *(event.getX()-ui.dp(48))/Math.max(1,getWidth()-ui.dp(54)))));
        invalidate();return true;
    }
    @Override public boolean performClick(){super.performClick();return true;}
    @Override protected void onDraw(Canvas canvas){
        float l=ui.dp(48),r=getWidth()-ui.dp(6),t=ui.dp(22),b=getHeight()-ui.dp(22);
        p.setTextSize(ui.dp(11));p.setStrokeWidth(ui.dp(1));
        for(int j=0;j<5;j++){
            float y=b-(b-t)*j/4;
            p.setColor(ui.line);canvas.drawLine(l,y,r,y,p);
            p.setColor(ui.muted);String s=String.format(Locale.ROOT,column==1?"%.0f":"%.3g",bottom+(top-bottom)*j/4);
            canvas.drawText(s,l-ui.dp(4)-p.measureText(s),y+ui.dp(4),p);
        }
        String tail=String.format(Locale.ROOT,"%.2f kHz",end/1000);
        canvas.drawText("0",l,b+ui.dp(15),p);canvas.drawText(tail,r-p.measureText(tail),b+ui.dp(15),p);
        float prevX=0,prevY=Float.NaN;
        p.setColor(ui.accent);
        for(int i=0;i<curve.length();i++){
            float x=l+(r-l)*value(i,0)/end,v=value(i,column);
            float y=b-(b-t)*(Math.max(bottom,v)-bottom)/(top-bottom);
            if(Float.isFinite(prevY)&&Float.isFinite(y))canvas.drawLine(prevX,prevY,x,y,p);
            if(i==marker){
                p.setColor(ui.ink);canvas.drawLine(x,t,x,b,p);
                String text=String.format(Locale.ROOT,"%.1f Hz   ",value(i,0))+(Float.isFinite(v)
                        ?String.format(Locale.ROOT,"%.3f %s",v,column==1?"dB":"ms"):"—");
                canvas.drawText(text,l,ui.dp(15),p);p.setColor(ui.accent);
            }
            prevX=x;prevY=y;
        }
    }
}
