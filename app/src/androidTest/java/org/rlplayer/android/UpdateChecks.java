package org.rlplayer.android;

import android.content.Context;
import java.io.*;
import java.nio.file.Files;
import org.json.JSONObject;
import static org.rlplayer.android.CodecChecks.check;

final class UpdateChecks {
    interface Action{void run()throws Exception;}
    static void rejected(Action a)throws Exception{
        try{a.run();}catch(Exception expected){return;}
        throw new AssertionError("invalid update accepted");
    }
    static String run(Context c)throws Exception{
        String pkg=c.getPackageName();
        check(pkg.endsWith(".qa"),"QA only");
        var src=new File(c.getApplicationInfo().sourceDir);
        String hash=VerifiedUpdate.hash(src),url="https://example.org/updates/android.json";
        byte[] cert=VerifiedUpdate.installedCert(c);
        var j=new JSONObject().put("size",src.length()).put("sha256",hash).put("packageName",pkg)
                .put("versionCode",BuildConfig.VERSION_CODE).put("versionName",BuildConfig.VERSION_NAME).put("apk","RLPlayer.apk");
        var candidate=VerifiedUpdate.parse(url,j,pkg);
        check(candidate.url().equals("https://example.org/updates/RLPlayer.apk"),"URL");
        rejected(()->VerifiedUpdate.parse("http://example.org/test",j,pkg));
        rejected(()->VerifiedUpdate.parse(url,j,"wrong.pkg"));
        rejected(()->VerifiedUpdate.parse(url,new JSONObject(j.toString()).put("apk","../file.apk"),pkg));
        VerifiedUpdate.verify(c,candidate,src,BuildConfig.VERSION_CODE-1,cert);
        rejected(()->VerifiedUpdate.verify(c,candidate,src,BuildConfig.VERSION_CODE,cert));
        rejected(()->VerifiedUpdate.verify(c,candidate,src,1,new byte[1]));
        File folder=VerifiedUpdate.dir(c);folder.mkdirs();
        var file=new File(folder,hash+".apk");
        Files.copy(src.toPath(),file.toPath());
        try{
            var install=VerifiedUpdate.installer(c,hash);
            check(install.getComponent()!=null&&(install.getFlags()&1)!=0,"system handler");
            try(var read=c.getContentResolver().openFileDescriptor(install.getData(),"r")){
                check(read.getStatSize()==src.length(),"install grant");
            }
            rejected(()->c.getContentResolver().openFileDescriptor(install.getData(),"rw").close());
            try(var mutate=new RandomAccessFile(file,"rw")){
                mutate.seek(210000);int data=mutate.read();mutate.seek(210000);mutate.write(data^1);
            }
            rejected(()->VerifiedUpdate.verify(c,candidate,file,1,cert));
            var forged=VerifiedUpdate.parse(url,j.put("sha256",VerifiedUpdate.hash(file)),pkg);
            rejected(()->VerifiedUpdate.verify(c,forged,file,1,cert));
            return "PASS signed APK from QA, same certificate, rejected tamper incl recalculated checksum, version, wrong package/signer/URL. Read-only system installer "+install.getComponent().getPackageName();
        }finally{file.delete();}
    }
}
