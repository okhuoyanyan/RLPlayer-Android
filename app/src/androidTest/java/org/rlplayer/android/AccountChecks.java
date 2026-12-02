package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.*;
import org.json.JSONObject;
import static org.rlplayer.android.NetworkDirectoryChecks.*;

final class AccountChecks {
    private static void require(boolean value,String label){if(!value)throw new AssertionError(label);}
    static String run(Instrumentation test,String port)throws Exception{
        Context context=test.getTargetContext();
        require(context.getPackageName().endsWith(".qa"),"Tests require an isolated QA build");
        baidu(context);
        if(port==null||port.equals("baidu"))return "BAIDU_MOCK pass";
        MainActivity activity=(MainActivity)test.startActivitySync(new Intent(context,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try{
            await(()->activity.outputService()!=null&&!activity.library().scanState().running,"service");
            server(test,activity,NetworkMusicSource.EMBY,port);
            server(test,activity,NetworkMusicSource.SUBSONIC,port);
        }finally{test.runOnMainSync(activity::finish);}
        return "QA_ACCOUNTS_PASS baiduMock login/renew/seek/cache/invalid-origin; Emby and Subsonic HTTP fixtures login/error/pages/twins/cover/seek/online play/cache integrity/offline play/removal";
    }
    private static void server(Instrumentation test, MainActivity host,String protocol,String port)throws Exception{
        String endpoint="http://127.0.0.1:"+Integer.parseInt(port)+"/";
        var wrong=NetworkMusicSource.connection(protocol,endpoint,"","test","wrong");
        try{ServerMusicTransport.login(wrong,MediaHttp.CLIENT);throw new AssertionError("wrong login");}
        catch(NetworkMusicTransport.TransportFailure expected){}
        var account=ServerMusicTransport.login(NetworkMusicSource.connection(protocol,endpoint,"","test","fixture"),MediaHttp.CLIENT);
        var lib=host.library();var player=host.outputService();
        String folder;
        try(var t=account.connect(host)){
            var albums=t.list(Collections.emptyList());
            require(albums.size()==251,"pagination");
            folder=albums.get(250).name();
            require(account.display(folder).contains("测试专辑"),"Unicode");
        }
        var root=NetworkMusicSource.remember(host,account,Collections.singletonList(folder));
        try{
            test.runOnMainSync(()->lib.scanNetworkDirectory(root.id()));
            await(()->!lib.scanState().running&&lib.tracks().size()>=2,"scan");
            var tracks=lib.tracks();
            require(tracks.size()==2 && !tracks.get(0).id.equals(tracks.get(1).id),"colliding titles");
            var song=tracks.get(0);
            require(song.sourceName.equals("同名曲目.wav") && song.durationMs>=5000&&song.artwork!=null,"metadata/cover");
            play(test,host,song);
            OfflineMusic.fetch(host,song.uri,(n,l)->{});
            var copy=OfflineMusic.saved(host,song.uri);
            byte[] expected=Files.readAllBytes(copy.toPath());
            require(expected.length==44+44100*6*4 && expected[0]=='R',"offline size");
            try{OfflineMusic.fetch(host,song.uri,(n,l)->Thread.currentThread().interrupt());throw new AssertionError("cancel");}
            catch(IOException cancelled){Thread.interrupted();}
            require(Arrays.equals(expected,Files.readAllBytes(copy.toPath())),"atomic cancellation");
            // Replacing only this QA source with an invalid login proves that cached playback does not require a live session.
            var disabled=NetworkMusicSource.connection(protocol,endpoint,account.domain(),account.user(),"invalid");
            require(root.id().equals(NetworkMusicSource.remember(host,disabled,root.path()).id()),"stable re-login");
            try(var fd=host.getContentResolver().openFileDescriptor(song.uri,"r")){
                require(fd.getStatSize()==expected.length,"offline descriptor");
            }
            play(test,host,song);
        }finally{
            test.runOnMainSync(()->{
                player.setQueue(Collections.emptyList(),0,"",1,new JSONObject());
                lib.removeNetworkDirectory(root.id(),ok->{});
            });
            await(()->!NetworkMusicSource.exists(host,root.id())&&lib.tracks().isEmpty(),"logout");
        }
    }
    private static void play(Instrumentation test,MainActivity host,MusicLibrary.Track song){
        var p=host.outputService();
        test.runOnMainSync(()->host.play(Collections.singletonList(song),0));
        await(()->playerPosition(test,p,song.id,160),"online or cached playback");
        test.runOnMainSync(()->p.seekTo(2500));
        await(()->playerPosition(test,p,song.id,2650),"seek");
        test.runOnMainSync(()->p.setQueue(Collections.emptyList(),0,"",1,new JSONObject()));
    }
    private static void baidu(Context ctx)throws Exception{
        byte[] audio=new byte[742400];
        for(int i=0;i<audio.length;i++)audio[i]=(byte)(i%51);
        AtomicInteger refresh=new AtomicInteger();
        OkHttpClient mock=MediaHttp.CLIENT.newBuilder().addInterceptor(chain->{
            Request req=chain.request(); HttpUrl url=req.url();
            String op=url.queryParameter("method"),reply;
            var response=new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK");
            if("api.oplist.org".equals(url.host())){
                require(url.encodedPath().equals("/baiduyun/renewapi"),"renew origin");
                int seq=refresh.incrementAndGet();
                reply="{\"refresh_token\":\"fixture-refresh-"+seq+"\",\"access_token\":\"fixture-access-"+seq+"\"}";
            }else if("uinfo".equals(op))reply="{\"errno\":0,\"uk\":7733}";
            else if("list".equals(op)){
                reply=refresh.get()==1?"{\"errno\":-6}":
                    "{\"errno\":0,\"list\":[{\"server_filename\":\"测试.flac\",\"fs_id\":5678,\"size\":742400}]}";
            }else if("filemetas".equals(op))reply="{\"errno\":0,\"list\":[{\"dlink\":\"https://d.pcs.baidu.com/file\"}]}";
            else {
                require(url.host().equals("d.pcs.baidu.com") && req.header("User-Agent").equals("pan.baidu.com"),"file origin");
                String[] range=req.header("Range").substring(6).split("-");
                int from=Integer.parseInt(range[0]),to=Integer.parseInt(range[1]);
                return response.code(206).header("Content-Range","bytes "+from+"-"+to+"/"+audio.length)
                    .body(ResponseBody.create(Arrays.copyOfRange(audio,from,to+1),null)).build();
            }
            return response.body(ResponseBody.create(reply,MediaType.get("application/json"))).build();
        }).build();
        var con=BaiduMusicTransport.authorize(ctx,mock,"fixture-refresh");
        var source=NetworkMusicSource.remember(ctx,con,Collections.emptyList());
        Uri uri=DocumentsContract.buildDocumentUriUsingTree(NetworkMusicSource.tree(ctx,source.id()),
                NetworkMusicSource.documentId(source.id(),Collections.singletonList("测试.flac")));
        try(var t=new BaiduMusicTransport(ctx,con,mock)){
            var files=t.list(Collections.emptyList());
            require(files.size()==1&&refresh.get()==2,"expired access renewal");
            require(NetworkMusicSource.read(ctx,source.id()).connection().password().contains("fixture-refresh-2"),"persist rotation");
            String cipher=ctx.getSharedPreferences("network-music-directories",0).getString(source.id(),"");
            require(!cipher.isEmpty()&&!cipher.contains("fixture"),"encrypted grant");
            try(var r=t.open(Collections.singletonList(files.get(0).name()))){
                byte[] sample=new byte[56];
                require(r.read(740501,sample,56)==56 && Arrays.equals(sample,Arrays.copyOfRange(audio,740501,740557)),"range");
                OfflineMusic.cache(ctx,uri,r,(a,b)->{});
                require(Arrays.equals(audio, Files.readAllBytes(OfflineMusic.saved(ctx,uri).toPath())),"cache data");
            }
            require(!MediaHttp.baiduHost(HttpUrl.get("https://pan.baidu.com.example.org"),true),"origin rejected");
        }finally{NetworkMusicSource.forget(ctx,source.id());}
        require(OfflineMusic.saved(ctx,uri)==null,"cache removed");
    }
}
