package org.rlplayer.android;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONObject;

final class DstChecks {
    private static byte[] decode(File file,int start)throws Exception{
        var tmp=File.createTempFile("dst-",".wav",file.getParentFile());
        try(var in=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY);
                var out=ParcelFileDescriptor.open(tmp,ParcelFileDescriptor.MODE_READ_WRITE)){
            JSONObject f=new JSONObject(NativeDsp.probeDsd(in.getFd()));
            CodecChecks.check(f.getBoolean("dstCompressed")==file.getName().contains("compressed")
                    && f.getLong("sourceDsdFrames")==8L*37632 && f.getInt("sourceDsdRate")==2822400,"DST timeline");
            if(start<0)NativeDsp.decodeDsdPcm(in.getFd(),out.getFd(),true);
            else NativeDsdStream.renderRing(in.getFd(),out.getFd(),0,88200,32,"","","raw-dsd-source","",
                    start,9408,n->{},n->{},ignored->{});
            return Files.readAllBytes(tmp.toPath());
        }finally{Files.deleteIfExists(tmp.toPath());}
    }
    static String run(Context c)throws Exception{
        CodecChecks.check(c.getPackageName().endsWith(".qa"),"QA only");
        for(int ch:new int[]{2,6}){
            var raw=new File(c.getCacheDir(),"dst-diff-"+ch+"-raw.dff");
            var compressed=new File(c.getCacheDir(),"dst-diff-"+ch+"-compressed.dff");
            for(int start:ch==2?new int[]{-1,0,2413,8367,718}:new int[]{-1}){
                var left=decode(raw,start);
                var right=decode(compressed,start);
                CodecChecks.check(left.length>44&&Arrays.equals(left,right),"DST mismatch "+ch+" / "+start);
                if(ch==2&&start==0)CodecChecks.check(right.length==44+9408*8,"DST word length");
            }
        }
        return "PASS 8 compressed DSTF frames (301056 bits/ch), stereo and 6ch decoded PCM, stereo raw DSD exact, seeks to word 2413 / 8367 / 718";
    }
}
