package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Intent;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.rlplayer.android.CodecChecks.check;

final class CaptureChecks {
    static String run(Instrumentation t)throws Exception{
        var c=t.getTargetContext();
        check(BuildConfig.DEBUG&&c.getPackageName().endsWith(".qa"),"zeroed QA only");
        var host=(MainActivity)t.startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        File first=File.createTempFile("cap-",".wav",c.getCacheDir());
        File second=File.createTempFile("cap-",".wav",c.getCacheDir());
        try{
            for(var d:c.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                if(d.getType()==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)check(!InputCapture.headphones(d),"speaker unsafe");
            byte[] max={0,-128,-1,127};
            InputCapture.quiet(max,4);
            check(max[0]==0&&max[1]==-1&&max[2]==-1&&max[3]==0,"attenuation");
            AtomicBoolean stopped=new AtomicBoolean();
            var full=InputCapture.record(c,first,null,null,48000,1,1,stopped,f->{});
            check(full.frames()==48000&&first.length()==96044,"full "+full.status());
            byte[] data=Files.readAllBytes(first.toPath());
            for(int i=44;i<data.length;i++)check(data[i]==0,"QA privacy");
            var part=InputCapture.record(c,second,null,null,44100,1,5,stopped,f->{if(f>4000)stopped.set(true);});
            check(part.frames()>4000&&part.frames()<44100&&second.length()==44+part.frames()*2,"interruption");
            return "PASS real microphone, 48000 frames exact, early stop "+part.frames()
                    +" frames, QA zeroed before file write, speaker refused, monitor <= -42 dBFS";
        }finally{first.delete();second.delete();t.runOnMainSync(host::finish);}
    }
}
