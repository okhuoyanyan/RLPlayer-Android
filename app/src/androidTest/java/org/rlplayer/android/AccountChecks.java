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
        if("grant".equals(port)){
            grants(test);
            return "PASS masked multiline field, four offline grant configurations and Baidu mock login, renewal and cache";
        }
        if(port==null||port.equals("baidu"))return "BAIDU_MOCK pass";
        MainActivity activity=(MainActivity)test.startActivitySync(new Intent(context,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try{
            await(()->activity.outputService()!=null&&!activity.library().scanState().running,"service");
            if(port.startsWith("live-"))return realServer(test,activity,port);
            if(port.startsWith("prepare-offline-")) {
                require(NetworkMusicSource.list(activity).isEmpty()&&!activity.library().hasTracks(),
                        "offline test needs an empty QA library");
                openList(test,activity,port.substring(16),true);
                return "QA_ACCOUNTS_PASS OpenList indexed, played online and cached. pid="+android.os.Process.myPid();
            }
            if(port.startsWith("verify-offline-")) {
                offlineRestart(test,activity,Integer.parseInt(port.substring(15)));
                return "QA_ACCOUNTS_PASS source unreachable, cache-only off, play/seek after restart, logout. pid="+android.os.Process.myPid();
            }
            if(port.startsWith("openlist-")) {
                openList(test,activity,port.substring(9),false);
                return "QA_ACCOUNTS_PASS OpenList native drivers enumerated, fixture login/rotation, Unicode directory, online play/seek, offline play/seek and logout";
            }
            server(test,activity,NetworkMusicSource.EMBY,port);
            server(test,activity,NetworkMusicSource.SUBSONIC,port);
        }finally{test.runOnMainSync(activity::finish);}
        return "QA_ACCOUNTS_PASS baiduMock login/renew/seek/cache/invalid-origin; Emby and Subsonic HTTP fixtures login/error/pages/twins/cover/seek/online play/cache integrity/offline play/removal";
    }
    private static void grants(Instrumentation test) throws Exception {
        String input="115 网盘\n访问令牌：fixture-alpha\n刷新令牌：fixture-delta";
        test.runOnMainSync(()->{
            var field=new android.widget.EditText(test.getTargetContext());
            OpenListLogin.grantInput(field);
            field.setText(input);
            require(input.contentEquals(field.getText())&&!field.isSaveEnabled()&&!field.isSaveFromParentEnabled()
                    &&field.getImportantForAutofill()==android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                    &&field.getTransformationMethod() instanceof android.text.method.PasswordTransformationMethod,
                    "password field must retain line breaks and disable state capture");
        });
        int count=0;
        for(var v:OpenListTransport.vendors)if(v.grant()){
            String text=v.id().equals("115")?input:"https://api.oplist.org/#"
                    +java.util.Base64.getUrlEncoder().encodeToString(new JSONObject().put("driver",v.id())
                            .put("refresh_token","fixture-delta").put("access_token","fixture-alpha")
                            .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var form=new JSONObject().put("refresh_token",text);
            var c=OpenListTransport.account(v,0,"QA","",form);
            var a=new JSONObject(c.password()).getJSONObject("addition");
            require("fixture-delta".equals(a.optString("refresh_token")),"missing refresh");
            require(v.id().equals("115")?"fixture-alpha".equals(a.optString("access_token")):!a.has("access_token"),
                    "unexpected access credential");
            require(a.optString("auth_source").equals("openlist")&&text.equals(form.get("refresh_token")),"input changed");
            form.put("refresh_token","122.fixture");
            try{OpenListTransport.account(v,0,"QA","",form);throw new AssertionError("mixed provider");}
            catch(IOException expected){}
            count++;
        }
        require(count==4,"additional providers");
        try{OpenListGrant.parse("baidu","{\"refresh_token\":\"fixture-one\",\"refresh_token\":\"fixture-two\"}","");
            throw new AssertionError("duplicate property");}catch(IOException expected){}
    }
    private static String realServer(Instrumentation test,MainActivity host,String spec)throws Exception{
        String[] args=spec.split("-");
        boolean emby=args[1].equals("emby");
        String endpoint="http://127.0.0.1:"+Integer.parseInt(args[2])+"/";
        String protocol=emby?NetworkMusicSource.EMBY:NetworkMusicSource.SUBSONIC;
        java.io.File pipe=new java.io.File(host.getCacheDir(),"rl-server-input");
        require(android.system.OsConstants.S_ISFIFO(android.system.Os.lstat(pipe.getPath()).st_mode),"pipe");
        String password;
        try(var input=new java.io.FileInputStream(pipe)){
            password=new String(MediaHttp.bounded(input,128),java.nio.charset.StandardCharsets.UTF_8);
        }
        require(password.length()>=24,"temporary login");
        try{ServerMusicTransport.login(NetworkMusicSource.connection(protocol,endpoint,"","qa","wrong"),MediaHttp.CLIENT);
            throw new AssertionError("wrong login accepted");}
        catch(IOException expected){}
        var account=ServerMusicTransport.login(NetworkMusicSource.connection(protocol,endpoint,"","qa",password),MediaHttp.CLIENT);
        var path=new java.util.ArrayList<String>();
        try(var api=(ServerMusicTransport)account.connect(host)){
            if(emby){
                var views=api.libraries();
                require(!views.isEmpty(),"no music library");
                path.add(views.get(0).name());
            }
            var albums=api.list(path);
            LiveCloudChecks.log(test,protocol+" albums="+albums.size());
            require(albums.size()==251,"pagination");
            path.add(albums.stream().filter(x->account.display(x.name()).contains("测试专辑")).findFirst()
                    .orElseThrow(IllegalStateException::new).name());
        }
        var src=NetworkMusicSource.remember(host,account,path);
        var lib=host.library();
        try{
            test.runOnMainSync(()->lib.scanNetworkDirectory(src.id()));
            await(()->!lib.scanState().running&&lib.hasTracks(),"real scan");
            var tracks=lib.tracks();
            require(tracks.size()==2,"song count "+tracks.size());
            var song=tracks.get(0);
            require(!song.id.equals(tracks.get(1).id) && song.title.equals(tracks.get(1).title),"same titles");
            require(song.artwork!=null,"cover");
            LiveCloudChecks.log(test,"reported ms="+song.durationMs+" rate="+song.sampleRate);
            var remotePath=NetworkMusicProvider.path(src,NetworkMusicSource.location(song.uri));
            var drops=new AtomicInteger();
            var recovery=MediaHttp.CLIENT.newBuilder().addInterceptor(chain->{
                if(chain.request().header("Range")!=null&&drops.getAndIncrement()==1)throw new IOException("QA connection drop");
                return chain.proceed(chain.request());
            }).build();
            try(var api=new ServerMusicTransport(account,recovery);var r=api.open(remotePath)){
                byte[] b=new byte[4096];
                require(r.read(0,b,b.length)==b.length,"header");
                require(r.read(r.size()-b.length,b,b.length)==b.length&&drops.get()>=3,"reconnect");
                LiveCloudChecks.log(test,"original size="+r.size()+" range requests="+drops.get());
            }
            play(test,host,song);
            OfflineMusic.fetch(host,song.uri,(a,b)->{});
            OfflineMusic.setCacheOnly(host,src.id(),true);
            play(test,host,song);
        }finally{
            test.runOnMainSync(()->{host.outputService().clearQueue();lib.removeNetworkDirectory(src.id(),ok->{});});
            await(()->!NetworkMusicSource.exists(host,src.id())&&!lib.hasTracks(),"logout");
        }
        return "LIVE_SERVER_PASS "+protocol+" wrong login, pages, cover, duplicate title, interrupted range, playback/seek, offline, logout";
    }

    private static void offlineRestart(Instrumentation test, MainActivity host, int port) throws Exception {
        var sources=NetworkMusicSource.list(host);
        require(sources.size()==1,"expected one temporary source");
        var root=sources.get(0);
        var account=root.connection();
        require(OpenListTransport.CLOUD.equals(account.protocol())&&account.domain().endsWith(" · RLP-offline-test")
                && "127.0.0.1".equals(account.endpoint().getHost())&&port==account.endpoint().getPort(),
                "wrong offline fixture");
        var lib=host.library();
        Uri cached=null;
        try{
            try(var socket=new java.net.Socket()){
                socket.connect(new java.net.InetSocketAddress("127.0.0.1",port),1000);
                throw new AssertionError("test server still reachable");
            }catch(java.net.ConnectException refused){}
            require(!OfflineMusic.cacheOnly(host,root.id()),"cache-only must be off");
            require(lib.tracks().size()==1,"lost track after restart");
            var song=lib.tracks().get(0);
            require(NetworkMusicSource.location(song.uri).id().equals(root.id()),"wrong cached track");
            cached=song.uri;
            require(OfflineMusic.saved(host,cached).length()==44+44100*6*4,"missing cached WAV");
            play(test,host,song);
        }finally{
            test.runOnMainSync(()->{host.outputService().clearQueue();lib.removeNetworkDirectory(root.id(),ok->{});});
            await(()->!NetworkMusicSource.exists(host,root.id())&&!lib.hasTracks(),"offline logout");
        }
        require(OfflineMusic.saved(host,cached)==null,"cache still present after logout");
    }
    private static void openList(Instrumentation test,MainActivity host,String port,boolean restart)throws Exception{
        require(OpenListBridge.available,"missing native bridge");
        String names=OpenListTransport.result(OpenListBridge.names()).getJSONArray("drivers").toString();
        for(var v:OpenListTransport.vendors)if(!v.driver().isEmpty())require(names.contains(v.driver()),"driver "+v.id());
        var vendor=OpenListTransport.vendor("aliyun");
        var form=new JSONObject().put("url","http://127.0.0.1:"+Integer.parseInt(port))
                .put("username","test").put("password","fixture");
        var con=OpenListTransport.account(vendor,2,restart?"RLP-offline-test":"QA","/音乐",form);
        try(var t=con.connect(host)){
            require(t.list(Collections.emptyList()).get(0).name().equals("云端🎧.wav"),"Unicode");
        }
        var root=NetworkMusicSource.remember(host,con,Collections.emptyList());
        var lib=host.library();
        boolean prepared=false;
        try{
            var data=new JSONObject(root.connection().password()).getJSONObject("addition");
            require(!data.has("password") && "synthetic".equals(data.optString("token")),"discard original login");
            OpenListTransport.forget(con);
            test.runOnMainSync(()->lib.scanNetworkDirectory(root.id()));
            await(()->!lib.scanState().running && lib.hasTracks(),"index");
            var song=lib.tracks().get(0);
            require(song.sourceName.equals("云端🎧.wav"),"index name");
            play(test,host,song);
            OfflineMusic.fetch(host,song.uri,(n,l)->{});
            require(OfflineMusic.saved(host,song.uri).length()==44+44100*6*4,"length");
            if(restart){prepared=true;return;}
            OfflineMusic.setCacheOnly(host,root.id(),true);
            play(test,host,song);
        }finally{
            if(!prepared){
                test.runOnMainSync(()->{host.outputService().clearQueue();lib.removeNetworkDirectory(root.id(),ok->{});});
                await(()->!NetworkMusicSource.exists(host,root.id())&&!lib.hasTracks(),"logout");
            }
        }
    }
    private static void server(Instrumentation test, MainActivity host,String protocol,String port)throws Exception{
        String endpoint="http://127.0.0.1:"+Integer.parseInt(port)+"/";
        var wrong=NetworkMusicSource.connection(protocol,endpoint,"","test","wrong");
        try{ServerMusicTransport.login(wrong,MediaHttp.CLIENT);throw new AssertionError("wrong login");}
        catch(NetworkMusicTransport.TransportFailure expected){}
        var account=ServerMusicTransport.login(NetworkMusicSource.connection(protocol,endpoint,"","test","fixture"),MediaHttp.CLIENT);
        var lib=host.library();var player=host.outputService();
        java.util.List<String> selected=new java.util.ArrayList<>();
        try(var t=account.connect(host)){
            if(protocol.equals(NetworkMusicSource.EMBY)){
                var views=((ServerMusicTransport)t).libraries();
                require(views.size()==1,"music libraries");
                selected.add(views.get(0).name());
            }
            var albums=t.list(selected);
            require(albums.size()==251,"pagination");
            String folder=albums.get(250).name();
            require(account.display(folder).contains("测试专辑"),"Unicode");
            selected.add(folder);
        }
        var root=NetworkMusicSource.remember(host,account,selected);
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
        try{BaiduMusicTransport.authorize(ctx,mock,"115 网盘\n刷新令牌：fixture-refresh");
            throw new AssertionError("wrong provider sent");}catch(IOException expected){}
        require(refresh.get()==0,"wrong provider contacted renewal");
        var con=BaiduMusicTransport.authorize(ctx,mock,"百度网盘\n刷新令牌：fixture-refresh");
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
