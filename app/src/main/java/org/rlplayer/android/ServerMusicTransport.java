package org.rlplayer.android;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import okhttp3.*;
import org.json.*;
import org.rlplayer.android.NetworkMusicSource.Connection;
import static org.rlplayer.android.MediaHttp.*;

/** Read-only original media. Server ids are part of document identity, never the visible file name. */
final class ServerMusicTransport implements NetworkMusicTransport {
    private final Connection account;
    private final OkHttpClient client;
    private final boolean emby;
    private final HttpUrl root;
    private static final int PAGE=250;
    private record Item(Entry entry, JSONObject item) {}
    private record Key(Connection c,String name) {}
    private static final Map<Key,Item> cache=Collections.synchronizedMap(new LinkedHashMap<>(128,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Key,Item> e){return size()>3072;}
    });
    private static final Map<Key,byte[]> pictures=Collections.synchronizedMap(new LinkedHashMap<>(4,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Key,byte[]> e){return size()>3;}
    });

    ServerMusicTransport(Connection account, OkHttpClient client){
        this.account=account;this.client=client;
        this.emby=NetworkMusicSource.EMBY.equals(account.protocol());
        this.root=HttpUrl.get(account.endpoint().toString());
    }
    static void forget(Connection c){
        synchronized(cache){cache.keySet().removeIf(k->k.c().equals(c));}
        synchronized(pictures){pictures.keySet().removeIf(k->k.c().equals(c));}
    }
    private static String hex(String algorithm,String text){
        try{
            byte[] digest=MessageDigest.getInstance(algorithm).digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out=new StringBuilder();
            for(byte b:digest)out.append(Character.forDigit((b&255)>>4,16)).append(Character.forDigit(b&15,16));
            return out.toString();
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private String auth(){
        return "MediaBrowser Client=\"RLPlayer\", Device=\"Android\", DeviceId=\""+account.domain()+"\", Version=\"1.0\"";
    }
    static Connection login(Connection form,OkHttpClient client)throws IOException{
        if(form.user().isEmpty())throw fail("请输入用户名");
        if(!NetworkMusicSource.EMBY.equals(form.protocol())){
            new ServerMusicTransport(form,client).data("ping");return form;
        }
        String device=UUID.randomUUID().toString();
        Connection anonymous=new Connection(form.protocol(),form.endpoint(),device,"","");
        ServerMusicTransport api=new ServerMusicTransport(anonymous,client);
        JSONObject login=new JSONObject();add(login,"Username",form.user());add(login,"Pw",form.password());
        Request request=new Request.Builder().url(api.root.newBuilder().addPathSegments("Users/AuthenticateByName").build())
                .header("X-Emby-Authorization",api.auth())
                .post(RequestBody.create(login.toString(), MediaType.get("application/json"))).build();
        JSONObject result=json(client,request);
        JSONObject user=result.optJSONObject("User");
        if(user==null)throw fail("Emby 未返回用户信息");
        String id=safeId(required(user,"Id"));
        String token=required(result,"AccessToken");
        if(!token.matches("[A-Za-z0-9_.-]{1,4096}"))throw fail("Emby 授权格式无效");
        return new Connection(form.protocol(),form.endpoint(),device,id,token);
    }
    private Request request(String method,String...args){
        HttpUrl.Builder url=root.newBuilder();
        Request.Builder req=new Request.Builder();
        if(emby){
            url.addPathSegments(method);
            req.header("X-Emby-Authorization",auth()).header("X-Emby-Token",account.password());
        }else{
            String salt=UUID.randomUUID().toString().replace("-","");
            url.addPathSegments("rest/"+method+".view").addQueryParameter("v","1.16.1")
                .addQueryParameter("c","RLPlayer").addQueryParameter("f","json")
                .addQueryParameter("u",account.user()).addQueryParameter("s",salt)
                .addQueryParameter("t",hex("MD5",account.password()+salt));
        }
        for(int i=0;i<args.length;i+=2)url.addQueryParameter(args[i],args[i+1]);
        return req.url(url.build()).build();
    }
    private JSONObject data(String method,String...args)throws IOException{
        JSONObject o=json(client,request(method,args));
        if(emby)return o;
        o=o.optJSONObject("subsonic-response");
        if(o==null || !"ok".equals(o.optString("status")))throw fail("音乐服务拒绝请求，请检查账号或权限");
        return o;
    }
    private static String safeId(String s)throws IOException{
        if(s==null || s.length()>256 || !s.matches("[A-Za-z0-9_:.@+\\-=]+") || s.equals(".") || s.equals(".."))
            throw fail("音乐服务器返回了无效标识");
        return s;
    }
    private static String name(String id,String visible)throws IOException{
        String text=visible.trim().replace('/','／').replace('\\','＼').replace('\0',' ');
        return safeId(id)+"!"+text;
    }
    static String display(String name){return name.substring(name.indexOf('!')+1);}
    private static String id(String name)throws IOException{
        int at=name.indexOf('!');
        if(at<=0)throw new IOException();
        return safeId(name.substring(0,at));
    }
    private void append(List<Entry> entries,Set<String> seen,JSONObject row,boolean albums)throws IOException{
        String key=required(row,emby?"Id":"id");
        if(!seen.add(key))throw fail("分页返回重复项目，请重新扫描");
        String label=row.optString(emby?"Name":albums?"name":"title",key);
        long size=-1;
        if(albums){
            String artist=row.optString(emby?"AlbumArtist":"artist");
            if(!artist.isEmpty())label+=" — "+artist;
        }else{
            String ext=row.optString(emby?"Container":"suffix","").toLowerCase(Locale.ROOT);
            size=row.optLong(emby?"Size":"size",-1);
            JSONArray sources=row.optJSONArray("MediaSources");
            if(emby && sources!=null && sources.optJSONObject(0)!=null){
                var source=sources.optJSONObject(0);
                size=source.optLong("Size",size);
                ext=source.optString("Container",ext).toLowerCase(Locale.ROOT);
            }
            if(!ext.matches("[a-z0-9]{1,9}")){
                String path=row.optString(emby?"Path":"path","");
                ext=path.substring(path.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
            }
            if(!ext.matches("[a-z0-9]{1,9}"))ext="audio";
            label+="."+ext;
        }
        Entry e=new Entry(name(key,label),albums,size,0);
        entries.add(e);cache.put(new Key(account,e.name()),new Item(e,row));
    }
    private void cover(List<Entry> entries,String image)throws IOException{
        if(!image.isEmpty())entries.add(new Entry(name(image,"cover.jpg"),false,-1,0));
    }
    // Prefix cannot occur in a normal safeId. Preserve all older album-only paths.
    private static final String VIEW="~";
    List<Entry> libraries()throws IOException{
        if(!emby)throw new IOException();
        var items=data("Users/"+safeId(account.user())+"/Views").optJSONArray("Items");
        List<Entry> result=new ArrayList<>();
        for(int i=0;items!=null && i<items.length();i++){
            var row=items.optJSONObject(i);
            if(row!=null && "music".equalsIgnoreCase(row.optString("CollectionType")))
                result.add(new Entry(VIEW+name(required(row,"Id"),required(row,"Name")),true,-1,0));
        }
        return result;
    }
    private boolean hasView(List<String> p){return emby && !p.isEmpty() && p.get(0).startsWith(VIEW);}

    public List<Entry> list(List<String> path)throws IOException{
        String view=null;
        if(hasView(path)){
            view=id(path.get(0).substring(1));
            path=path.subList(1,path.size());
        }
        boolean albums=path.isEmpty();
        if(path.size()>1)throw new IOException();
        List<Entry> out=new ArrayList<>();Set<String> seen=new HashSet<>();
        int start=0;
        while(start<100000){
            check();
            JSONArray items;int total=-1;
            if(emby){
                String method="Users/"+safeId(account.user())+"/Items";
                List<String> args=new ArrayList<>(Arrays.asList("IncludeItemTypes",albums?"MusicAlbum":"Audio","Recursive","true",
                        "Fields","Path,MediaSources,MediaStreams","SortBy","SortName","SortOrder","Ascending",
                        "StartIndex",""+start,"Limit",""+PAGE));
                if(!albums){args.add("ParentId");args.add(id(path.get(0)));}
                else if(view!=null){args.add("ParentId");args.add(view);}
                JSONObject data=data(method,args.toArray(new String[0]));
                items=data.optJSONArray("Items");total=data.optInt("TotalRecordCount",-1);
                if(!albums && start==0)cover(out,id(path.get(0)));
            }else if(albums){
                JSONObject data=data("getAlbumList2","type","alphabeticalByName","offset",""+start,"size",""+PAGE).optJSONObject("albumList2");
                if(data==null)throw new IOException();
                items=data.optJSONArray("album");if(items==null)return out;
            }else{
                JSONObject data=data("getAlbum","id",id(path.get(0))).optJSONObject("album");
                if(data==null)throw new IOException();
                items=data.optJSONArray("song");if(items==null)return out;
                total=items.length();cover(out,data.optString("coverArt",""));
            }
            if(items==null)throw new IOException();
            for(int n=0;n<items.length();n++){
                JSONObject row=items.optJSONObject(n);if(row==null)throw new IOException();
                append(out,seen,row,albums);
            }
            start+=items.length();
            if(total>=0?start>=total:items.length()<PAGE)return out;
            if(items.length()==0)throw fail("音乐服务器未返回后续分页");
        }
        throw fail("曲库太大，请选择单张专辑");
    }
    public Entry stat(List<String> p)throws IOException{
        if(hasView(p)){
            if(p.size()==1)return new Entry(p.get(0),true,-1,0);
            p=p.subList(1,p.size());
        }
        if(p.isEmpty() || p.size()>2)throw new IOException();
        String leaf=p.get(p.size()-1);
        Item row=cache.get(new Key(account,leaf));
        return row==null?new Entry(leaf,p.size()==1,-1,0):row.entry();
    }
    static AudioMetadata metadata(Connection c,String leaf,String mime){
        Item found=cache.get(new Key(c,leaf));if(found==null)return null;
        JSONObject v=found.item();AudioMetadata m=new AudioMetadata();
        boolean em=NetworkMusicSource.EMBY.equals(c.protocol());
        m.title=v.optString(em?"Name":"title",display(leaf));m.mime=mime;
        JSONArray artists=v.optJSONArray("Artists");
        m.artist=em?(artists==null?"":artists.optString(0)):v.optString("artist");
        m.album=v.optString(em?"Album":"album");m.albumArtist=v.optString(em?"AlbumArtist":"albumArtist",m.artist);
        m.duration=em?v.optLong("RunTimeTicks")/10000:v.optLong("duration")*1000;
        m.trackNumber=v.optInt(em?"IndexNumber":"track");m.discNumber=v.optInt(em?"ParentIndexNumber":"discNumber");
        m.sampleRate=v.optInt("samplingRate");m.bits=v.optInt("bitDepth");
        JSONArray streams=v.optJSONArray("MediaStreams");
        if(streams!=null)for(int i=0;i<streams.length();i++){
            JSONObject s=streams.optJSONObject(i);
            if(s!=null && "Audio".equalsIgnoreCase(s.optString("Type"))){
                m.sampleRate=s.optInt("SampleRate");m.bits=s.optInt("BitDepth");break;
            }
        }
        return m;
    }
    public Reader open(List<String> path)throws IOException{
        if(hasView(path))path=path.subList(1,path.size());
        if(path.size()!=2)throw new IOException();
        String name=path.get(1),id=id(name);
        if(!display(name).equals("cover.jpg")){
            return MediaHttp.open(client,renew->emby?request("Items/"+id+"/File"):request("download","id",id),stat(path).size(),false);
        }
        Key key=new Key(account,name);
        byte[] bytes=pictures.get(key);
        if(bytes==null){
            Request req=emby?request("Items/"+id+"/Images/Primary","maxWidth","720"):
                    request("getCoverArt","id",id,"size","720");
            try(Response r=client.newCall(req).execute()){
                if(!r.isSuccessful()||r.body()==null)throw new IOException();
                bytes=bounded(r.body().byteStream(),4*1024*1024);pictures.put(key,bytes);
            }
        }
        byte[] cover=bytes;
        return new Reader(){
            public long size(){return cover.length;}
            public int read(long position,byte[] b,int n)throws IOException{
                if(position<0)throw new IOException();
                if(position>=cover.length)return 0;
                n=Math.min(n,Math.min(b.length,cover.length-(int)position));
                System.arraycopy(cover,(int)position,b,0,n);return n;
            }
            public void close(){}
        };
    }
    public void close(){}
}
