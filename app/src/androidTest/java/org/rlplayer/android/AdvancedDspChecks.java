package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;
import static org.rlplayer.android.CodecChecks.check;

final class AdvancedDspChecks {
    private static byte[] digest(LocalAudio.Rendered r)throws Exception{
        try{return java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(r.wav.toPath()));}
        finally{r.wav.delete();}
    }
    static String run(Context c)throws Exception{
        String name="poly-sinc-short-lp";
        JSONObject m=new JSONObject(NativeDsp.measureFir(48000,96000,name,0,0,-1,110,.11));
        double delay=m.getJSONArray("focus").getJSONArray(12).getDouble(2);
        check(Math.abs(m.getJSONArray("focus").getJSONArray(1).getDouble(1))<.05
                && Math.abs(delay-m.getJSONArray("focus").getJSONArray(202).getDouble(2))<.001
                && m.getJSONArray("full").getJSONArray(512).getInt(0)==48000
                && delay>0&&m.getDouble("stop")<-60,"FIR response "+m.optDouble("stop"));
        JSONObject cascaded=new JSONObject(NativeDsp.measureFir(48000,384000,"poly-sinc-short-2s",0,2,-1,0,0));
        check(cascaded.getInt("stages")==2&&cascaded.getDouble("stop")<-40,"cascade");
        try{NativeDsp.measureFir(48000,96000,name,0,0,-1,20,.11);throw new AssertionError("bad fir");}
        catch(java.io.IOException expected){}
        LocalAudio audio=new LocalAudio(c,c.getCacheDir());
        File wave=File.createTempFile("pulse-",".wav",c.getCacheDir());
        try{
            TuningChecks.wave(wave,4096,(i,ch)->i==1024?.1:0);
            Uri file=Uri.fromFile(wave);
            byte[] normal=digest(audio.render(file,96000,name,new JSONObject()));
            byte[] changed=digest(audio.render(file,96000,name,new JSONObject().put("firAtten",110).put("firTransition",.11)));
            check(!java.util.Arrays.equals(normal,changed),"override not applied");
            var custom=audio.renderDsd(file,64,new JSONObject().put("sdmDither","custom:120000:200"));
            changed=digest(custom);
            check(custom.facts.optInt("sdmCornerHz")==120000&&Math.abs(custom.facts.optDouble("sdmDitherLsb")-.0002)<1e-9,"DSD custom facts");
            check(!java.util.Arrays.equals(changed,digest(audio.renderDsd(file,64,new JSONObject()))),"DSD unchanged");
            for(String bad:new String[]{"custom:50000:500","custom:100000:2000","custom:NaN:5","custom:100000:3junk"})
                try{digest(audio.renderDsd(file,64,new JSONObject().put("sdmDither",bad)));throw new AssertionError("bad SDM");}
                catch(java.io.IOException expected){}
        }finally{wave.delete();}
        return "PASS FIR 1+2 stages, LP delay "+delay+"ms, measured stop peak "+m.getDouble("stop")
                +"dB, tuned impulse and DSD output changed, verified 120kHz / .0002 LSB, invalid values rejected";
    }
}
