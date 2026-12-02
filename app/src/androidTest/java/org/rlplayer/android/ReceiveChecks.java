package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.SystemClock;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.*;
import static org.rlplayer.android.CodecChecks.check;

final class ReceiveChecks {
    private static String send(String location,String action,String args,int expected)throws Exception{
        String ns="urn:schemas-upnp-org:service:AVTransport:1";
        var req=(HttpURLConnection)new URL(location.replace("device.xml","av")).openConnection(Proxy.NO_PROXY);
        try{
            req.setConnectTimeout(3000);req.setReadTimeout(3000);
            req.setRequestMethod("POST");req.setDoOutput(true);
            req.setRequestProperty("SOAPAction","\""+ns+"#"+action+"\"");
            String xml="<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:"
                    +action+" xmlns:u=\""+ns+"\"><InstanceID>0</InstanceID>"+args+"</u:"+action+"></s:Body></s:Envelope>";
            try(var out=req.getOutputStream()){out.write(xml.getBytes(StandardCharsets.UTF_8));}
            check(req.getResponseCode()==expected,"receiver "+action+" "+req.getResponseCode());
            if(expected!=200)return "";
            try(var in=req.getInputStream();var out=new ByteArrayOutputStream()){
                byte[] bytes=new byte[1024];int n;
                while((n=in.read(bytes))!=-1)out.write(bytes,0,n);
                return out.toString("UTF-8");
            }
        }finally{req.disconnect();}
    }
    static String run(Instrumentation t)throws Exception{
        var c=t.getTargetContext();
        check(c.getPackageName().endsWith(".qa"),"isolated QA only");
        System.setProperty("rlplayer.test.silent","true");
        var host=(MainActivity)t.startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        var local=InetAddress.getByName("127.0.0.1");
        var session=new ReceivePanel.Session(host,null,local,local);
        var p=host.outputService();
        var original=LiveCloudChecks.state(t,p);
        File wav=File.createTempFile("receive-source-",".wav",c.getCacheDir());
        try(var sender=new ServerSocket(0,4,local);var receiver=new LanRenderer(local,local,session::dispatch,()->{})){
            String where=receiver.location;
            TuningChecks.wave(wav,48000*8,(i,ch)->0);
            var serve=new FutureTask<>(()->{
                try(var socket=sender.accept()){
                    socket.setSoTimeout(3000);
                    var r=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
                    check(r.readLine().startsWith("GET /test.wav "),"wrong path");
                    while(!r.readLine().isEmpty()){}
                    var out=socket.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: "+wav.length()+"\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    Files.copy(wav.toPath(),out);
                }
                return true;
            });
            new Thread(serve).start();
            String uri="http://127.0.0.1:"+sender.getLocalPort()+"/test.wav";
            String args="<CurrentURI>"+uri+"</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>";
            send(where,"SetAVTransportURI",args.replace("127.0.0.1","127.0.0.2"),400);
            send(where,"SetAVTransportURI",args,200);
            send(where,"Play","<Speed>1</Speed>",200);
            check(serve.get(10,TimeUnit.SECONDS),"no request");
            long deadline=SystemClock.elapsedRealtime()+10000;
            while(!send(where,"GetTransportInfo","",200).contains(">PLAYING<")){
                check(SystemClock.elapsedRealtime()<deadline,"play timeout");SystemClock.sleep(50);
            }
            var playing=LiveCloudChecks.state(t,p);
            check(playing.track.id.startsWith("lan:")&&playing.durationMs==8000,"received format");
            send(where,"Pause","",200);
            check(send(where,"GetTransportInfo","",200).contains("PAUSED_PLAYBACK"),"pause");
            send(where,"Seek","<Unit>REL_TIME</Unit><Target>00:00:02</Target>",200);
            send(where,"Stop","",200);
            var restored=LiveCloudChecks.state(t,p);
            check(restored.track==original.track&&restored.queue.size()==original.queue.size()
                    &&restored.repeat==original.repeat&&!restored.playing,"restore");
            check(!new File(playing.track.uri.getPath()).exists(),"cleanup");
            return "PASS loopback UPnP control, peer check, WAV download and silent playback, pause/seek, stop, queue restored";
        }finally{
            t.runOnMainSync(()->{session.close();host.finish();});
            wav.delete();System.clearProperty("rlplayer.test.silent");
        }
    }
}
