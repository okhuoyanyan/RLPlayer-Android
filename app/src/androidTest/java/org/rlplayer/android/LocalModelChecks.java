package org.rlplayer.android;

import android.content.Context;
import android.os.SystemClock;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;
import okhttp3.OkHttpClient;
import org.json.JSONObject;
import static org.rlplayer.android.CodecChecks.check;

/** Trust one temporary loopback-only certificate for this isolated fixture.
 * The production network clients and the system trust store are never changed. */
final class LocalModelChecks {
    static String run(Context c,String mode)throws Exception{
        check(c.getPackageName().endsWith(".qa"),"QA only");
        var keys=KeyStore.getInstance(KeyStore.getDefaultType());keys.load(null,null);
        try(var file=new FileInputStream(new File(c.getCacheDir(),"qa-local-cert.pem"))){
            keys.setCertificateEntry("fixture",CertificateFactory.getInstance("X.509").generateCertificate(file));
        }
        var trust=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        X509TrustManager root=(X509TrustManager)trust.getTrustManagers()[0];
        SSLContext tls=SSLContext.getInstance("TLS");tls.init(null,trust.getTrustManagers(),null);
        OkHttpClient client=new OkHttpClient.Builder().sslSocketFactory(tls.getSocketFactory(),root)
                .followRedirects(false).retryOnConnectionFailure(false).readTimeout(45,TimeUnit.SECONDS).build();
        String origin="https://127.0.0.1:18766/";
        long at=SystemClock.elapsedRealtime();
        if(mode.equals("update")){
            String url=origin+"android.json";
            var bytes=new ByteArrayOutputStream();
            UpdatePanel.get(client,url,bytes,16384);
            var manifest=VerifiedUpdate.parse(url,new JSONObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8)),c.getPackageName());
            File file=File.createTempFile("update-", ".apk",c.getCacheDir());
            try{
                try(var out=new FileOutputStream(file)){UpdatePanel.get(client,manifest.url(),out,manifest.size());}
                VerifiedUpdate.verify(c,manifest,file,BuildConfig.VERSION_CODE,VerifiedUpdate.installedCert(c));
                File dir=VerifiedUpdate.dir(c);dir.mkdirs();
                check(file.setReadOnly()&&file.renameTo(new File(dir,manifest.hash()+".apk")),"stage");
                return "PASS real HTTPS manifest and signed QA update "+BuildConfig.VERSION_CODE+" -> "+manifest.code()
                        +" "+manifest.size()+" bytes, "+(SystemClock.elapsedRealtime()-at)+" ms, system handler "
                        +VerifiedUpdate.installer(c,manifest.hash()).getComponent().getPackageName();
            }finally{file.delete();}
        }
        var source=new MusicLibrary.Tags("纸灯 (现场版)","纸灯乐队","雨夜  手记","纸灯乐队");
        var service=new TagOrganizer.Service(origin+"chat/completions","Qwen2.5-0.5B-Instruct","");
        TagOrganizer.Exchange post=(u,k,j)->PrivateLookup.json(client,u,k,j);
        try{TagOrganizer.organize(service,source,false,(u,k,j)->{throw new AssertionError("unauthorized request");});
            throw new AssertionError("no consent");}
        catch(IOException expected){}
        var result=TagOrganizer.organize(service,source,true,post);
        check(result.title().contains("现场版")&&result.album().equals("雨夜 手记")
                &&result.artist().equals(source.artist())&&result.albumArtist().equals(source.albumArtist()),"four labels "+result);
        return "PASS real Qwen2.5-0.5B via HTTPS, four synthetic fields, live version retained, whitespace normalized, "
                +(SystemClock.elapsedRealtime()-at)+" ms, no calls without consent";
    }
}
