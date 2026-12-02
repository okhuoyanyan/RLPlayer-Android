package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.ByteArrayOutputStream;
import org.json.JSONObject;

final class DiscChecks {
    static String run(Context c)throws Exception{
        if(!c.getPackageName().endsWith(".qa"))throw new IllegalStateException();
        MusicLibrary library=new MusicLibrary(c,"disc-check.db");
        StringBuilder log=new StringBuilder();
        for(String name:new String[]{"sacd-raw","sacd-dst","synthetic-dvda","synthetic-dvda-udf102","synthetic-dvda-udf150"}){
            boolean sacd=name.startsWith("sacd");
            File f=new File(c.getCacheDir(),name+".iso");
            Uri file=Uri.fromFile(f);
            var ids=library.indexDisc(file,file,f.getName(),f.length(),f.lastModified(),"file",true,null);
            CodecChecks.check(ids.size()==(sacd?4:5)&&ids.equals(library.indexDisc(file,file,
                    f.getName(),f.length(),f.lastModified(),"file",false,null)),name+" rescan");
            for(int i=0;i<ids.size();i++){
                var row=library.trackById(ids.get(i));
                long expectedMs=sacd?40:i<2?10:i<4?3:25;
                CodecChecks.check(row.durationMs==expectedMs,"duration");
                if(sacd)try(var fd=c.getContentResolver().openFileDescriptor(row.uri,"r")){
                    var probe=new JSONObject(NativeDsp.probeDsd(fd.getFd()));
                    CodecChecks.check(probe.getLong("sourceDsdFrames")==3*37632L,"DFF probe");
                }
                byte[] b;
                try(var in=c.getContentResolver().openInputStream(row.uri)){
                    var sink=new ByteArrayOutputStream();
                    byte[] buf=new byte[4096];int n;
                    while((n=in.read(buf))!=-1)sink.write(buf,0,n);
                    b=sink.toByteArray();
                }
                if(sacd){
                    int ch=i<2?2:6;
                    CodecChecks.check(b.length==108+4*ch+14112*ch,"DFF length "+b.length);
                    if(name.endsWith("dst")){
                        String[] sha={"50d1de742af4070cdbfe6e5b9b9c3a5b2a52014363d291d3c22f67a52c9aee4a",
                                "92745a30cf9845828f819abc75c8a4f657cf4cc2790e32245db3b463ab87d650",
                                "06d8588dd8b5ce15c751b117077416df03c90fa42cd2f5c347bb2e7755093e91",
                                "fa86e6ae77fef9647ae40d1c14e2768cf8192f11bfdfa8dedcec2cde50cdb100"};
                        var digest=java.security.MessageDigest.getInstance("SHA-256");
                        digest.update(b,b.length-14112*ch,14112*ch);
                        String hash=String.format("%064x",new java.math.BigInteger(1,digest.digest()));
                        CodecChecks.check(hash.equals(sha[i]),"DST differs from PC");
                    }
                    if(name.endsWith("raw")) for(int j=0;j<14112*ch;j++){
                        int frame=j/(4704*ch);
                        byte expected=(byte)((j%(4704*ch))*13+frame*17+(i%2)*29+(i/2)*41);
                        if(expected!=b[b.length-14112*ch+j])throw new AssertionError("SACD raw sample");
                    }
                }else{
                    int frames=i<2?480:i<4?320:1200;
                    int width=b[34]/8;
                    CodecChecks.check(b.length==44+frames*2*width,"DVD length "+b.length);
                    for(int j=0;j<frames*2;j++){
                        int n=(i%2)*frames+j/2;
                        int want=((n*43+j%2*991)%20001-10000)<<16,got=0;
                        for(int k=0;k<width;k++)got|=(b[44+j*width+k]&255)<<((k+4-width)*8);
                        if(got!=want)throw new AssertionError("DVD sample "+i+" "+j+" "+got+" "+want);
                    }
                }
                try(var fd=c.getContentResolver().openFileDescriptor(row.uri,"r")){
                    byte[] window=new byte[32];int start=b.length/2;
                    int n=android.system.Os.pread(fd.getFileDescriptor(),window,0,32,start);
                    CodecChecks.check(n==32&&java.util.Arrays.equals(window,java.util.Arrays.copyOfRange(b,start,start+32)),"seek");
                }
            }
            log.append(name).append(" ").append(ids.size()).append(" tracks, ");
        }
        return "PASS "+log+"stable IDs, duration, middle seeks, DST matches PC, raw SACD + LPCM/MLP samples exact";
    }
}
