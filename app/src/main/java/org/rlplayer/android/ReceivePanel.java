package org.rlplayer.android;

import android.net.*;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.TextView;
import java.io.*;
import java.net.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import okhttp3.Call;
import okhttp3.OkHttpClient;

/** One selected sender, one active WAV and no standing permission. All
 * queue operations run on the UI thread; downloads never touch the library. */
final class ReceivePanel implements AutoCloseable {
    private final MainActivity host;
    private Session active;
    ReceivePanel(MainActivity host){this.host=host;}
    void show(){
        if(active!=null||host.outputService()==null||host.remoteMode()||host.castActive()){
            host.toast("请先退出投放或遥控，回到本机模式");return;
        }
        var body=host.ui().stack();
        var input=host.ui().input("发送端的局域网 IPv4 地址");
        input.setSingleLine();body.addView(input);
        body.addView(host.ui().label("仅在可信的家庭网络使用。UPnP 只核对地址，不加密。开启后仅这台设备可投放和控制收到的曲目。"
                +"每首 WAV 最多 512 MiB，收完才播放。请先调低输出音量。"
                +"\n保持本页打开，最长 1 小时。结束后恢复原队列并保持暂停。",14,host.ui().ink,false));
        host.dialog().setTitle("手机接收投放").setView(body).setNegativeButton("取消",null)
            .setPositiveButton("允许本次接收",(d,k)->{
                try{
                    InetAddress peer=LanRenderer.address(input.getText().toString().trim());
                    var net=host.getSystemService(ConnectivityManager.class);
                    Network network=wifi(net,peer);
                    InetAddress local=localAddress(net.getLinkProperties(network),peer);
                    active=new Session(host,network,local,peer);
                    var session=active;
                    session.present(()->{if(active==session)close();});
                }catch(Exception bad){close();host.toast("无法开始接收，请核对 Wi-Fi 网段与局域网访问权限");}
            }).show();
    }
    // A VPN is often the app's default network even while the LAN is
    // reachable. Obtain only the Wi-Fi address. Do not bind outgoing HTTP
    // to an underlying network or change the system VPN policy.
    static Network wifi(ConnectivityManager net,InetAddress peer)throws IOException{
        Network active=net.getActiveNetwork();
        var caps=net.getNetworkCapabilities(active);
        if(caps==null)throw new IOException("网络已断开");
        if(!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)){
            if(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))return active;
            throw new IOException("请连接 Wi-Fi");
        }
        Network selected=null;
        for(Network item:net.getAllNetworks()){
            var c=net.getNetworkCapabilities(item);
            if(c==null||!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    ||c.hasTransport(NetworkCapabilities.TRANSPORT_VPN))continue;
            try{localAddress(net.getLinkProperties(item),peer);}catch(IOException different){continue;}
            if(selected!=null)throw new IOException("多个 Wi-Fi 网段重叠");
            selected=item;
        }
        if(selected==null)throw new IOException("没有可用的 Wi-Fi 网段");
        return selected;
    }
    static InetAddress localAddress(LinkProperties properties,InetAddress peer)throws IOException{
        if(properties!=null)for(LinkAddress a:properties.getLinkAddresses()){
            InetAddress ip=a.getAddress();
            int prefix=a.getPrefixLength();
            if(!(ip instanceof Inet4Address)||!ip.isSiteLocalAddress()||ip.equals(peer)||prefix<1||prefix>30)continue;
            int other=java.nio.ByteBuffer.wrap(peer.getAddress()).getInt();
            int netmask=-1<<(32-prefix);
            if((other&~netmask)==0||(other&~netmask)==~netmask)continue;
            if((java.nio.ByteBuffer.wrap(ip.getAddress()).getInt()&netmask)==(other&netmask))return ip;
        }
        throw new IOException("没有同网段地址");
    }
    @Override public void close(){
        var old=active;active=null;
        if(old!=null)old.close();
    }

    static final class Session implements AutoCloseable{
        final MainActivity host;
        final PlaybackService player;
        final Handler main=new Handler(Looper.getMainLooper());
        final InetAddress local,peer;
        final Network network,defaultRoute;
        final OkHttpClient client;
        final long until=SystemClock.elapsedRealtime()+3600000L;
        final ExecutorService worker=Executors.newSingleThreadExecutor();
        LanRenderer server;
        WifiManager.MulticastLock lock;
        PlayerDialog dialog;
        TextView status;
        MusicLibrary.PlaybackCheckpoint saved;
        MusicLibrary.Track track;
        ReceiverSoap.Request pending;
        boolean closed,play,failed;
        Call fetch;
        File file;

        Session(MainActivity host,Network network,InetAddress local,InetAddress peer){
            this.host=host;this.network=network;this.local=local;this.peer=peer;player=host.outputService();
            var builder=new OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
                    .proxy(java.net.Proxy.NO_PROXY).callTimeout(4,TimeUnit.MINUTES);
            defaultRoute=host.getSystemService(ConnectivityManager.class).getActiveNetwork();
            if(network==null&&(!BuildConfig.DEBUG||!host.getPackageName().endsWith(".qa")
                    ||!local.isLoopbackAddress()||!peer.isLoopbackAddress()))throw new IllegalStateException();
            client=builder.build();
        }
        void present(Runnable finish){
            lock=host.getApplicationContext().getSystemService(WifiManager.class).createMulticastLock("RLPlayer Receive");
            lock.acquire();
            status=host.ui().label("正在准备接收",16,host.ui().ink,false);
            dialog=host.dialog().setTitle("局域网接收中").setView(status).setNegativeButton("结束接收",null).show();
            dialog.setOnDismissListener(d->finish.run());
            status.setKeepScreenOn(true);
            worker.execute(()->{
                try{
                    var listener=new LanRenderer(local,peer,this::dispatch,()->main.post(this::networkLost));
                    main.post(()->{if(closed)listener.close();else{server=listener;tick();}});
                }catch(Exception unavailable){main.post(this::networkLost);}
            });
        }
        boolean valid(){
            if(closed||SystemClock.elapsedRealtime()>=until||player==null||player!=host.outputService()
                    ||host.castActive()||host.remoteMode())return false;
            if(network==null)return true;
            var net=host.getSystemService(ConnectivityManager.class);
            if(defaultRoute==null||!defaultRoute.equals(net.getActiveNetwork()))return false;
            try{return local.equals(localAddress(net.getLinkProperties(network),peer));}
            catch(IOException changed){return false;}
        }
        void networkLost(){
            if(!closed){host.toast("本次接收已结束");close();}
        }
        void tick(){
            if(!valid()){networkLost();return;}
            var s=snapshot();
            String text=s.error()?"接收失败，请检查 WAV 格式、大小和输出设备":
                    fetch!=null?"正在接收 WAV":track==null?"等待投放":track.title+"  ·  "+s.positionMs()/1000+" / "+s.durationMs()/1000+" 秒";
            status.setText("请在电脑 UPnP 输出中选择 RLPlayer Android\n仅接收来自 "+peer.getHostAddress()+" 的歌曲\n\n"+text);
            main.postDelayed(this::tick,1000);
        }
        ReceiverSoap.Snapshot dispatch(ReceiverSoap.Request r)throws Exception{
            var task=new FutureTask<>(()->handle(r));
            main.post(task);
            try{return task.get(2,TimeUnit.SECONDS);}
            catch(TimeoutException e){task.cancel(false);throw e;}
        }
        private boolean owns(){return track!=null&&player.state().track==track;}
        ReceiverSoap.Snapshot snapshot(){
            if(fetch!=null)return new ReceiverSoap.Snapshot(play?"TRANSITIONING":"STOPPED",0,0,failed);
            if(!owns())return new ReceiverSoap.Snapshot(pending==null?"NO_MEDIA_PRESENT":"STOPPED",0,0,failed);
            var s=player.state();
            return new ReceiverSoap.Snapshot(s.preparing?"TRANSITIONING":s.playing?"PLAYING":s.paused?"PAUSED_PLAYBACK":"STOPPED",
                    s.positionMs,s.durationMs,failed||!s.error.isEmpty());
        }
        ReceiverSoap.Snapshot handle(ReceiverSoap.Request r)throws Exception{
            if(!valid())throw new IOException();
            switch(r.action()){
                case "SetAVTransportURI" -> {
                    LanRenderer.media(r.uri(),peer);
                    reset();pending=r;failed=false;
                }
                case "Play" -> {
                    if(pending==null)throw new IOException();
                    play=true;failed=false;
                    if(owns()){
                        var s=player.state();
                        if(!s.playing&&!s.preparing)player.playPause();
                    }else if(fetch==null){
                        var url=LanRenderer.media(pending.uri(),peer).toASCIIString();
                        var call=client.newCall(new okhttp3.Request.Builder().url(url).header("Accept-Encoding","identity").build());
                        fetch=call;worker.execute(()->download(call));
                    }
                }
                case "Stop" -> {reset();failed=false;}
                case "Pause" -> {
                    play=false;
                    if(owns()&&(player.state().playing||player.state().preparing))player.playPause();
                    else if(fetch!=null)reset();
                }
                case "Seek" -> {
                    if(!owns())throw new IOException();
                    player.seekTo(r.seekMs());
                }
            }
            return snapshot();
        }
        void download(Call job){
            File temp=null;
            try(var response=job.execute()){
                var body=response.body();
                if(response.code()!=200||body==null)throw new IOException();
                long length=body.contentLength();
                if(length<44||length>512L*1024*1024||host.getCacheDir().getUsableSpace()<length+32L*1024*1024)
                    throw new IOException();
                temp=File.createTempFile("received-",".wav",host.getCacheDir());
                try(var input=body.byteStream();var out=new FileOutputStream(temp)){
                    byte[] buf=new byte[65536];
                    long left=length;
                    while(left>0){
                        int n=input.read(buf,0,(int)Math.min(left,buf.length));
                        if(n<=0||job.isCanceled())throw new IOException();
                        out.write(buf,0,n);left-=n;
                    }
                }
                PcmTrackOutput.Wave format;
                try(var wav=new RandomAccessFile(temp,"r")){format=PcmTrackOutput.Wave.readInput(wav);}
                if(format.frames<1||format.offset+format.frameBytes*format.frames>length)throw new IOException();
                File received=temp;
                main.post(()->accept(job,received,format));temp=null;
            }catch(Exception error){main.post(()->{if(fetch==job){fetch=null;failed=true;}});}
            finally{if(temp!=null)temp.delete();}
        }
        void accept(Call job,File received,PcmTrackOutput.Wave wav){
            if(!valid()||fetch!=job||!play){received.delete();return;}
            fetch=null;
            try{
                var settings=host.listeningSettings();
                file=received;
                track=new MusicLibrary.Track("lan:"+UUID.randomUUID(),Uri.fromFile(file),
                        pending.title().isEmpty()?"接收的音频":pending.title(),"","局域网投放",wav.durationMs(),
                        wav.rate,wav.bits,"audio/wav",null);
                if(!StudioBank.isSupportedFactor(settings.multiplier))throw new IllegalStateException();
                saved=player.beforeReceive();
                player.setQueue(List.of(track),0,settings.preset,settings.multiplier,settings.playbackEffects());
            }catch(Exception error){reset();received.delete();failed=true;}
        }
        void reset(){
            play=false;
            if(fetch!=null){fetch.cancel();fetch=null;}
            if(owns()){
                player.stop();
                try{player.restoreFrom(saved);}
                catch(org.json.JSONException error){host.toast("请回到本机曲库重新选择歌曲");}
            }
            track=null;saved=null;
            if(file!=null){file.delete();file=null;}
        }
        @Override public void close(){
            if(closed)return;
            closed=true;reset();
            worker.shutdownNow();
            if(server!=null)server.close();
            if(lock!=null&&lock.isHeld())lock.release();
            if(dialog!=null)dialog.dismiss();
        }
    }
}
