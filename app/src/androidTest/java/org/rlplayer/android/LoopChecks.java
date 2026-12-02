package org.rlplayer.android;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.SystemClock;
import android.view.MotionEvent;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONObject;

final class LoopChecks {
    private static void check(boolean ok,String reason){if(!ok)throw new AssertionError(reason);}
    private static void drag(LoopEditor.RegionView v,int x,int to,int y){
        for(int action:new int[]{0,2,1}){
            MotionEvent e=MotionEvent.obtain(100,130,action,action==0?x:to,y,0);
            v.onTouchEvent(e);e.recycle();
        }
    }
    static String run(Instrumentation t) throws Exception {
        var c=t.getTargetContext();
        check(c.getPackageName().endsWith(".qa"),"QA only");
        MainActivity host=(MainActivity)t.startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        File file=File.createTempFile("loop-",".wav",c.getCacheDir());
        try {
            for(int i=0;i<100 && host.outputService()==null;i++)SystemClock.sleep(50);
            var p=host.outputService();
            TuningChecks.wave(file,480000,(i,ch)->0);
            var a=new MusicLibrary.Track(file.getName(),android.net.Uri.fromFile(file),
                    "QA-PRIVATE-TITLE","QA-PRIVATE-ARTIST","QA-PRIVATE-ALBUM",10000,48000,32,"audio/wav",null);
            var b=new MusicLibrary.Track("next",a.uri,"Next","","",10000,48000,32,"audio/wav",null);
            t.runOnMainSync(()->{
                var v=new LoopEditor.RegionView(host.ui(),new android.widget.TextView(host),10000,0,new PlaybackService.Region(a.id,2000,5000));
                v.layout(0,0,1000,400);
                drag(v,200,100,60);drag(v,300,400,60);
                check(v.a==2000 && v.b==6000,"handle, region translation");
                drag(v,850,700,60);v.zoom(.5);drag(v,600,400,390);
                check(v.a==7000&&v.b==8500&&v.span==5000&&v.offset==3000,"selection zoom pan");
                p.setShuffle(false);host.play(List.of(a,b),0);
            });
            LiveCloudChecks.started(t,p,0);
            String preview=LocalFeedback.snapshot(0,LiveCloudChecks.state(t,p));
            check(!preview.contains("QA-PRIVATE")&&!preview.contains(file.getName())&&!preview.contains("/data/")
                    && preview.contains("48000"),"diagnostic allow-list");
            var out=new java.io.ByteArrayOutputStream();LocalFeedback.zip(out,preview);
            try(var zip=new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(out.toByteArray()))){
                check("RLPlayer.txt".equals(zip.getNextEntry().getName()) &&
                        java.util.Arrays.equals(zip.readAllBytes(),preview.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        && zip.getNextEntry()==null,"ZIP differs from preview");
            }
            Intent chooser=LocalFeedback.share(preview);
            Intent send=chooser.getParcelableExtra(Intent.EXTRA_INTENT);
            check(Intent.ACTION_CHOOSER.equals(chooser.getAction())&&send!=null&&send.getPackage()==null
                    &&send.getComponent()==null&&preview.equals(send.getStringExtra(Intent.EXTRA_TEXT)),"explicit sharing");
            t.runOnMainSync(()->{
                check(!p.loop(a.id,2000,2001)&&!p.loop(b.id,500,1500),"invalid range");
                check(p.loop(a.id,1000,2000),"apply");
            });
            long latest=0,peak=0;
            int turns=0;
            long limit=SystemClock.elapsedRealtime()+10000;
            while(SystemClock.elapsedRealtime()<limit&&turns<3){
                var s=LiveCloudChecks.state(t,p);
                if(s.positionMs>=1000 && s.positionMs<latest-400)turns++;
                peak=Math.max(peak,s.positionMs);latest=s.positionMs;
                SystemClock.sleep(35);
            }
            check(turns>=3 && peak<2250,"loop "+turns+", max "+peak+" at "+latest);
            JSONObject gain=new JSONObject().put("volumeDb",-5);
            t.runOnMainSync(()->{
                int other=(host.bank()+1)%4;
                ListeningMode.useStudio(host);
                host.saveStudioBank(other,host.studioSettings(other).withPcm(1,"",gain));
                host.selectBank(other);
            });
            SystemClock.sleep(1600);
            t.runOnMainSync(()->{
                check(p.region()!=null&&p.region().start()==1000&&p.state().playing&&p.position()<=2250,"bank lost region");
                p.clearLoop();p.seekTo(3500);
            });
            SystemClock.sleep(500);
            t.runOnMainSync(()->{
                check(p.position()>3000&&p.region()==null,"clear");
                p.loop(a.id,1000,2000);p.next();
                check(p.region()==null,"different song");
            });
            return "PASS diagnostic allow-list, ZIP = preview, unaddressed chooser. Drag, zoom, pan, "+turns+" repeats 1000..2000 ms, max observed "+peak+" ms, bank switch, clear, next";
        } finally {
            t.runOnMainSync(()->{if(host.outputService()!=null)host.outputService().clearQueue();host.finish();});
            Files.deleteIfExists(file.toPath());
        }
    }
}
