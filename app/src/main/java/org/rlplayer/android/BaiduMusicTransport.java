package org.rlplayer.android;

import android.content.Context;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.*;
import org.json.*;
import static org.rlplayer.android.MediaHttp.*;
import org.rlplayer.android.NetworkMusicSource.Connection;

/** Directory and file operations go to Baidu. Only OpenList-issued grants go to the renewal endpoint. */
final class BaiduMusicTransport implements NetworkMusicTransport {
    static final String ORIGIN = "https://pan.baidu.com/";
    static final String AUTHORIZE = "https://api.oplist.org/";
    private static final String RENEW = "https://api.oplist.org/baiduyun/renewapi";
    private static final ConcurrentHashMap<String,Connection> active = new ConcurrentHashMap<>();
    private static final Object renewal = new Object();
    private record FileInfo(Entry entry, String id) {}
    private record Key(String user, String path) {}
    private static final Map<Key,FileInfo> files = Collections.synchronizedMap(
            new LinkedHashMap<>(128,.75f,true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Key,FileInfo> e){return size()>8192;}
            });
    private final Context context;
    private final Connection account;
    private final OkHttpClient client;

    BaiduMusicTransport(Context context, Connection account, OkHttpClient client){
        this.account=account;this.context=context;this.client=client;
    }
    static Connection latest(Connection c){
        return NetworkMusicSource.BAIDU.equals(c.protocol())?active.getOrDefault(c.user(),c):c;
    }
    static void forget(Connection account){
        if(!NetworkMusicSource.BAIDU.equals(account.protocol()))return;
        active.remove(account.user());
        synchronized(files){ files.keySet().removeIf(k->k.user().equals(account.user())); }
    }
    private static String token(JSONObject obj,String key)throws IOException{
        String s=required(obj,key).trim();
        if(s.length()>4096 || s.length()<8 || s.chars().anyMatch(c->c<=32 || c>=127))
            throw fail("授权信息格式错误，请重新前往 OpenList 官网获取");
        return s;
    }
    private static String renew(OkHttpClient client, String refresh)throws IOException{
        HttpUrl url=HttpUrl.get(RENEW).newBuilder().addQueryParameter("server_use","true")
                .addQueryParameter("driver_txt","baiduyun_go").addQueryParameter("refresh_ui",refresh).build();
        JSONObject data=json(client,new Request.Builder().url(url).build());
        JSONObject pair=new JSONObject();
        add(pair,"access_token",token(data,"access_token"));
        add(pair,"refresh_token",token(data,"refresh_token"));
        return pair.toString();
    }
    private static JSONObject parse(String s)throws IOException{
        try {return new JSONObject(s);}catch(JSONException e){throw fail("授权信息无效，请重新授权");}
    }
    static Connection authorize(Context context, OkHttpClient client, String input)throws IOException{
        JSONObject data;
        input=input.trim();
        if(input.startsWith("{"))data=parse(input);
        else {data=new JSONObject();add(data,"refresh_token",input);}
        String refresh=token(data,"refresh_token");
        String pair=renew(client,refresh);
        String access=token(parse(pair),"access_token");
        JSONObject result=query(client,"xpan/nas","uinfo",access);
        if(result.optInt("errno",-1)!=0)throw fail("百度未确认账号，请重新授权");
        String accountId=required(result,"uk");
        Connection c=NetworkMusicSource.connection(NetworkMusicSource.BAIDU,ORIGIN,"",accountId,pair);
        synchronized(renewal){active.put(accountId,c);NetworkMusicSource.rotate(context,c);}
        return c;
    }
    private static JSONObject query(OkHttpClient client,String endpoint,String method,String access,String... args)throws IOException{
        HttpUrl.Builder url=HttpUrl.get(ORIGIN+"rest/2.0/"+endpoint).newBuilder()
                .addQueryParameter("method",method).addQueryParameter("access_token",access);
        for(int i=0;i<args.length;i+=2)url.addQueryParameter(args[i],args[i+1]);
        return json(client,new Request.Builder().url(url.build()).header("User-Agent","pan.baidu.com").build());
    }
    private String access()throws IOException{return token(parse(latest(account).password()),"access_token");}
    private void rotate(String rejected)throws IOException{
        synchronized(renewal){
            if(!access().equals(rejected))return;
            String refresh=token(parse(latest(account).password()),"refresh_token");
            Connection next=NetworkMusicSource.connection(NetworkMusicSource.BAIDU,ORIGIN,"",account.user(),renew(client,refresh));
            active.put(account.user(),next);
            NetworkMusicSource.rotate(context,next);
        }
    }
    private JSONArray objects(String endpoint,String method,String... args)throws IOException{
        for(int attempt=0;attempt<2;attempt++){
            String access=access();
            JSONObject o=query(client,endpoint,method,access,args);
            int err=o.optInt("errno",o.optInt("error_code",-1));
            if(err==0 && o.optJSONArray("list")!=null)return o.optJSONArray("list");
            if(attempt==0 && (err==110 || err==111 || err==-6)){rotate(access);continue;}
            if(err==31034 || err==429)throw fail("网盘请求过于频繁，请稍后重试");
            throw fail("百度网盘未允许访问此目录，请检查目录和授权");
        }
        throw new IOException();
    }
    private Key key(List<String> path){return new Key(account.user(),"/"+String.join("/",path));}
    public List<Entry> list(List<String> path)throws IOException{
        List<Entry> out=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        for(int start=0;start<250000;start+=1000){
            JSONArray batch=objects("xpan/file","list","dir",key(path).path(),"order","name","web","web",
                    "start",""+start,"limit","1000");
            for(int i=0;i<batch.length();i++){
                JSONObject v=batch.optJSONObject(i);if(v==null)throw new IOException();
                String name=required(v,"server_filename"),id=required(v,"fs_id");
                if(!id.matches("[0-9]{1,20}") || !NetworkMusicSource.validName(name) || !seen.add(name))
                    throw fail("网盘目录发生变化，请重新扫描");
                Entry entry=new Entry(name,v.optInt("isdir")==1,v.optLong("size",-1),1000L*v.optLong("server_mtime"));
                ArrayList<String> p=new ArrayList<>(path);p.add(name);
                files.put(key(p),new FileInfo(entry,id));out.add(entry);
            }
            if(batch.length()<1000)return out;
        }
        throw fail("目录过大，请选择子目录");
    }
    private FileInfo lookup(List<String> p)throws IOException{
        if(p.isEmpty())throw new IOException();
        FileInfo f=files.get(key(p));
        if(f==null){list(p.subList(0,p.size()-1));f=files.get(key(p));}
        if(f==null)throw fail("文件已移动或删除，请重新扫描");
        return f;
    }
    public Entry stat(List<String> p)throws IOException{return lookup(p).entry();}
    public Reader open(List<String> p)throws IOException{
        FileInfo f=lookup(p);
        if(f.entry.directory())throw new IOException();
        return MediaHttp.open(client,renew->{
            JSONArray array=objects("xpan/multimedia","filemetas","fsids","["+f.id()+"]","dlink","1");
            JSONObject row=array.optJSONObject(0);
            if(row==null || !f.id().equals(row.optString("fs_id",f.id())))throw new IOException();
            HttpUrl url=HttpUrl.parse(required(row,"dlink"));
            if(!baiduHost(url,false)) throw fail("百度返回了不受信任的下载地址");
            return new Request.Builder().url(url.newBuilder().setQueryParameter("access_token",access()).build())
                    .header("User-Agent","pan.baidu.com").build();
        },f.entry().size(),true);
    }
    public void close(){}
}
