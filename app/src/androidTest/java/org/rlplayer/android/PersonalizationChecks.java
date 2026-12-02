package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.widget.AbsListView;
import android.widget.ListView;
import android.widget.TextView;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONObject;

final class PersonalizationChecks {
    private static final String ID="qa-personalization-a";
    private static void check(boolean yes,String why){if(!yes)throw new AssertionError(why);}
    private static Object get(Object from,String name){
        try{var f=from.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(from);}
        catch(Exception e){throw new AssertionError(e);}
    }
    private static long now(){return SystemClock.elapsedRealtime();}
    private static void waitUi(Instrumentation t,java.util.function.BooleanSupplier done,String why){
        boolean[] result={false};
        long limit=now()+20000;
        do {
            t.runOnMainSync(()->result[0]=done.getAsBoolean());
            if(result[0])return;
            SystemClock.sleep(60);
        }while(now()<limit);
        throw new AssertionError(why);
    }
    static String run(Instrumentation t,String task)throws Exception {
        Context c=t.getTargetContext();
        check(c.getPackageName().endsWith(".qa"),"QA required");
        var eq=new EqSlots(c);
        if(task.equals("seed")){
            for(int i=0;i<16;i++)check(eq.title(i).isEmpty()||eq.title(i).startsWith("QA"),"occupied");
            for(int i=0;i<16;i++){
                JSONObject fx=new JSONObject("{\"eq\":[{\"type\":\"HS\",\"hz\":3150,\"q\":0.71,\"db\":-1.5}],"
                        +"\"volumeDb\":-53,\"headphoneEq\":{\"enabled\":false,\"eq\":[]}}");
                fx.put("eqPreampDb",-i);
                eq.save(i,"QA"+i,fx);
            }
            eq.rename(15,"QA耳机");
            LyricTuning.save(c,ID,130,1200);
            return "PASS seed 16 slots, rename, per-song timing, scale";
        }
        MainActivity host=(MainActivity)t.startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try{
            waitUi(t,()->host.outputService()!=null,"bind");
            if(task.equals("browse"))return browse(t,host);
            check(eq.title(15).equals("QA耳机"),"name persisted");
            for(int i=0;i<16;i++){
                JSONObject loaded=eq.load(i,new JSONObject().put("volumeDb",-4).put("crossfeed","off"));
                check(loaded.getDouble("volumeDb")==-4 && loaded.getDouble("eqPreampDb")==-i
                        && loaded.getString("crossfeed").equals("off") && loaded.getJSONArray("eq").getJSONObject(0).getDouble("q")==0.71
                        && !loaded.getJSONObject("headphoneEq").getBoolean("enabled"),"EQ layers");
            }
            try{eq.load(15,new JSONObject().put("volumeDb",-60).put("headroomDb",24));throw new AssertionError("overload");}
            catch(IllegalArgumentException rejected){}
            try{eq.title(16);throw new AssertionError("17th slot");}catch(IllegalArgumentException rejected){}
            var prefs=c.getSharedPreferences("qa-test-banks",0);
            for(int i=0;i<4;i++)new StudioBank(1,"poly-sinc-short-lp",eq.load(i,new JSONObject())).save(prefs,i);
            for(int i=0;i<4;i++)check(StudioBank.load(prefs,i).effects.getDouble("eqPreampDb")==-i,"bank");
            prefs.edit().clear().commit();
            check(LyricTuning.scale(c)==130 && LyricTuning.offset(c,ID)==1200 && LyricTuning.offset(c,"other")==0,"persisted");
            exercise(t,host);
            for(int i=0;i<16;i++){eq.remove(i);check(eq.title(i).isEmpty(),"delete");}
            LyricTuning.save(c,ID,100,0);
            check(LyricTuning.offset(c,ID)==0 && LyricTuning.scale(c)==100,"reset");
            return "PASS 16 slots / process restart / 4 banks / gain rejection / remove; queue insert move remove shuffle clear while playing; adjusted LRC seek, font and paused highlight";
        }finally{t.runOnMainSync(host::finish);}
    }
    private static String browse(Instrumentation t,MainActivity host) {
        long begin=now();
        t.runOnMainSync(()->host.navigate(MainActivity.LIBRARY));
        long enter=now()-begin;
        View root=host.getWindow().getDecorView();
        String[] tags={"local-album-grid","library-tracks","library-artists"};
        for(int i:new int[]{0,1,2,0,1}){
            long start=now();
            t.runOnMainSync(()->root.findViewWithTag("library-category-"+i).performClick());
            long dispatch=now()-start;
            int[] count={0};
            waitUi(t,()->{
                AbsListView rows=root.findViewWithTag(tags[i]);
                if(rows==null)return false;
                count[0]=rows.getCount();return rows.getChildCount()>0;
            },"catalog "+i);
            LiveCloudChecks.log(t,"category="+i+" dispatch_ms="+dispatch+" visible_ms="+(now()-start)+" count="+count[0]);
            if(i==1)check(count[0]>10000,"large library");
        }
        return "PASS browse dispatch_ms="+enter;
    }
    private static void exercise(Instrumentation t,MainActivity host)throws Exception {
        File file=File.createTempFile("silent-queue-",".wav",host.getCacheDir());
        int bytes=44100*4*25;
        try(var w=new RandomAccessFile(file,"rw")){
            byte[] header=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x46464952).putInt(bytes+36).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                    .putShort((short)1).putShort((short)2).putInt(44100).putInt(44100*4)
                    .putShort((short)4).putShort((short)16).putInt(0x61746164).putInt(bytes).array();
            w.write(header);w.setLength(44+bytes);
        }
        var a=new MusicLibrary.Track(ID,Uri.fromFile(file),"QA A","","",25000,44100,16,"audio/wav",null);
        var b=new MusicLibrary.Track("qa-b",a.uri,"QA B","","",25000,44100,16,"audio/wav",null);
        var lrc=MetadataLocalLyrics.boundFile(host,a);
        var out=lrc.startWrite();
        out.write("[00:01.00]alpha\n[00:08.00]bravo\n[00:15.00]charlie\n".getBytes(StandardCharsets.UTF_8));
        lrc.finishWrite(out);
        var p=host.outputService();
        try{
            t.runOnMainSync(()->{p.setShuffle(false);host.play(List.of(a),0);});
            LiveCloudChecks.started(t,p,0);
            var before=LiveCloudChecks.state(t,p);
            t.runOnMainSync(()->{p.enqueue(b);p.playNext(a);p.moveQueueItem(0,2);p.setShuffle(true);p.removeQueueItem(0);});
            var s=LiveCloudChecks.state(t,p);
            check(s.queue.size()==2&&s.index==1&&s.track.id.equals(ID)&&s.playing&&s.positionMs>=before.positionMs,"continuity");
            t.runOnMainSync(()->{p.setShuffle(false);p.playPause();host.showLyrics(a);});
            var screen=(LyricsScreen)get(host,"lyrics");
            waitUi(t,()->get(screen,"rows") instanceof ListView l && l.getCount()==3 && l.getChildCount()>0,"LRC");
            float[] sp={0};
            t.runOnMainSync(()->{
                ListView list=(ListView)get(screen,"rows");
                TextView row=(TextView)list.getAdapter().getView(1,null,list);
                sp[0]=row.getTextSize()/host.getResources().getDisplayMetrics().scaledDensity;
                list.performItemClick(row,1,1);
            });
            check(Math.abs(sp[0]-26)<1.5,"font "+sp[0]);
            waitUi(t,()->Math.abs(p.state().positionMs-6800)<200 && p.state().paused,"inverse lyric seek");
            t.runOnMainSync(()->{p.seekTo(7000);screen.sync(a,7000);});
            waitUi(t,()->((Integer)get(screen,"active"))==1,"early");
            t.runOnMainSync(()->{LyricTuning.save(host,ID,130,-1200);screen.sync(a,7000);});
            waitUi(t,()->((Integer)get(screen,"active"))==0,"late");
            t.runOnMainSync(()->{p.clearQueue();p.enqueue(a);p.removeQueueItem(0);});
            s=LiveCloudChecks.state(t,p);
            check(s.queue.isEmpty()&&s.track==null&&!s.playing,"empty");
        }finally{t.runOnMainSync(p::clearQueue);lrc.delete();file.delete();}
    }
}
