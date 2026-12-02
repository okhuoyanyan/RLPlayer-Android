package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.json.JSONObject;

final class AnalysisChecks {
    private static void check(boolean ok,String why) {if(!ok)throw new AssertionError(why);}
    static MusicLibrary.Track song(File file) {
        return new MusicLibrary.Track(file.getName(),Uri.fromFile(file),"Test","","",0,48000,32,"audio/wav",null);
    }
    static String run(Context c) throws Exception {
        check(c.getPackageName().endsWith(".qa"),"QA only");
        File a=File.createTempFile("reference-",".wav",c.getCacheDir());
        File b=File.createTempFile("version-",".wav",c.getCacheDir());
        try {
            int n=480000;
            Random r=new Random(928);
            double[] white=new double[65536], band=new double[65536];
            for(int i=0;i<white.length;i++)white[i]=r.nextGaussian()*.12;
            double[] taps=new double[241];
            for(int d=-120;d<=120;d++)
                taps[120+d]=(d==0?.625:Math.sin(.625*Math.PI*d)/(Math.PI*d))*(.5+.5*Math.cos(Math.PI*d/120));
            for(int i=0;i<white.length;i++)
                for(int d=0;d<taps.length;d++)band[i]+=white[(i+d)&65535]*taps[d];
            TuningChecks.Signal original=(i,ch)->Math.rint(32768*band[(i+ch*1001)&65535]*
                    (.55+.42*Math.sin(.00008*i+Math.pow(i/41000.,2))))/32768;
            TuningChecks.wave(a,n,original);
            JSONObject one=TrackAnalysis.inspect(c,List.of(song(a))).getJSONArray("versions").getJSONObject(0);
            check(one.getInt("used")==16 && one.getInt("bits")==32 && one.getDouble("dr")>5 &&
                    one.getInt("verdict")==1 && Math.abs(one.getDouble("cutoff")-15000)<1000, "reference "+one);
            int delay=19200;
            TuningChecks.wave(b,n+delay,(i,ch)->i<delay?0:.5*original.sample(i-delay,ch));
            JSONObject compare=TrackAnalysis.inspect(c,List.of(song(a),song(b)));
            JSONObject shifted=compare.getJSONArray("versions").getJSONObject(1);
            check(Math.abs(shifted.getDouble("lag")-.4)<=.011 && shifted.getDouble("corr")>.94
                    && compare.getDouble("window")>9.98 && Math.abs(shifted.getDouble("peak")-one.getDouble("peak")+6.0206)<.02,
                    "aligned "+compare);
            TuningChecks.wave(b,n,(i,ch)->white[(i+ch*77)&65535]);
            JSONObject full=TrackAnalysis.inspect(c,List.of(song(b))).getJSONArray("versions").getJSONObject(0);
            check(full.getInt("verdict")==0,"full band "+full);
            try {
                TrackAnalysis.inspect(c,List.of(song(a),song(b)));
                throw new AssertionError("unrelated tracks ranked");
            } catch(IOException expected){check(expected.getMessage().contains("对齐"),"wrong error");}
            return String.format(Locale.ROOT,
                    "PASS 16 in 32; DR %.2f; cutoff %.0f Hz; full band clear; lag %.3fs corr %.3f window %.3fs gain %.3fdB; unrelated refused",
                    one.getDouble("dr"),one.getDouble("cutoff"),shifted.getDouble("lag"),shifted.getDouble("corr"),
                    compare.getDouble("window"),shifted.getDouble("peak")-one.getDouble("peak"));
        } finally {Files.deleteIfExists(a.toPath());Files.deleteIfExists(b.toPath());}
    }
}
