package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;

final class CodecChecks {
    static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    static String hash(byte[] data) throws Exception {
        return String.format(java.util.Locale.ROOT,"%064x",new java.math.BigInteger(1,MessageDigest.getInstance("SHA-256").digest(data)));
    }
    static MusicLibrary.Track cue(File file,int rate,int bits,long a,long b){
        return new MusicLibrary.Track("cue"+a,Uri.fromFile(file),"Track","","Album",2000,rate,bits,"audio/x-cue",null,
                "",1,1,false,0,0,file.getName(),a,b);
    }
    static String run(Instrumentation t)throws Exception{
        var c=t.getTargetContext();
        check(c.getPackageName().endsWith(".qa"),"QA only");
        File dir=c.getCacheDir();
        MainActivity host=(MainActivity)t.startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            JSONObject samples=new JSONObject(new String(Files.readAllBytes(new File(dir,"expect.json").toPath())));
            var log=new StringBuilder();
            for(var it=samples.keys();it.hasNext();){
                String key=it.next();
                check(key.matches("[a-z]+\\.[a-z0-9]+"),"filename");
                var file=new File(dir,key);
                var expected=samples.getJSONArray(key);
                check(CueSheet.siblingAudio(key)&&AudioMetadata.candidate(key,"application/octet-stream"),"scan "+key);
                var scratch=File.createTempFile("compare-",".wav",dir);
                var slice=File.createTempFile("slice-",".wav",dir);
                try{
                    JSONObject dec=ContainerAudio.inspect(c,Uri.fromFile(file),scratch,0);
                    byte[] raw=Files.readAllBytes(scratch.toPath());
                    int rate=dec.getInt("rate"),bits=dec.getInt("bits"),stride=bits*2/8;
                    byte[] body=Arrays.copyOfRange(raw,44,raw.length);
                    check(bits==expected.getInt(0)&&body.length==expected.getInt(1)&&hash(body).equals(expected.getString(2)),
                            "decoded PCM "+key+" "+dec+" hash "+hash(body));
                    CueTrackSource.writeWave(c,cue(file,rate,bits,1,74),slice);
                    byte[] cut=Files.readAllBytes(slice.toPath());
                    check(Arrays.equals(Arrays.copyOfRange(body,rate/75*stride,rate*74/75*stride),
                            Arrays.copyOfRange(cut,44,cut.length)),"CUE crop "+key);
                    log.append(key).append(" ").append(bits).append(" bits, ").append(body.length).append(" exact bytes + sample-accurate cue\n");
                } finally {Files.deleteIfExists(scratch.toPath());Files.deleteIfExists(slice.toPath());}
            }
            var bad=File.createTempFile("bad-",".wv",dir);
            var dest=File.createTempFile("invalid-",".wav",dir);
            try{
                byte[] wv=Files.readAllBytes(new File(dir,"signal.wv").toPath());
                Files.write(bad.toPath(),Arrays.copyOf(wv,wv.length/2));
                try{ContainerAudio.inspect(c,Uri.fromFile(bad),dest,0);throw new AssertionError("truncated WV accepted");}
                catch(IOException expected){log.append("truncated WV rejected\n");}
            }finally{Files.deleteIfExists(bad.toPath());Files.deleteIfExists(dest.toPath());}
            var p=host.outputService();
            File silent=new File(dir,"silent.wv");
            var first=cue(silent,48000,16,0,150);
            var second=cue(silent,48000,16,150,-1);
            t.runOnMainSync(()->{p.setShuffle(false);p.setRepeat(0);p.setQueue(List.of(first,second),0,"",1,new JSONObject());});
            LiveCloudChecks.started(t,p,0);
            long ticket=p.playbackTicket();
            long until=SystemClock.elapsedRealtime()+6000;
            while(SystemClock.elapsedRealtime()<until&&LiveCloudChecks.state(t,p).index==0)SystemClock.sleep(50);
            check(LiveCloudChecks.state(t,p).index==1&&ticket==p.playbackTicket(),"continuous transport");
            t.runOnMainSync(()->p.seekTo(1700));
            LiveCloudChecks.started(t,p,1700);
            check(LiveCloudChecks.state(t,p).index==1,"relative seek");
            return "PASS "+log+"WV same transport across cue boundary and relative seek";
        }finally{t.runOnMainSync(()->{if(host.outputService()!=null)host.outputService().clearQueue();host.finish();});}
    }
}
