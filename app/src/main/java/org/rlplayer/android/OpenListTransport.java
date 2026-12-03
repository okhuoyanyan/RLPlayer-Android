package org.rlplayer.android;

import android.content.Context;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import org.rlplayer.android.NetworkMusicSource.Connection;
import static org.rlplayer.android.MediaHttp.*;

/** Access only the cloud providers selected in the app. No arbitrary driver, path, or grant endpoint. */
final class OpenListTransport implements NetworkMusicTransport {
    record Vendor(String id,String title,String driver,String origin,String fields,boolean grant){}
    static final Vendor[] vendors={
        new Vendor("115","115 网盘","115 Open","https://115.com/","refresh_token access_token",true),
        new Vendor("123","123 云盘","123 Open","https://www.123pan.com/","ClientID ClientSecret",true),
        new Vendor("onedrive","OneDrive","Onedrive","https://onedrive.live.com/","client_id refresh_token ?client_secret ?tenant ?region ?redirect_uri",true),
        new Vendor("google","Google Drive","GoogleDrive","https://drive.google.com/","client_id client_secret refresh_token",true),
        new Vendor("aliyun","阿里云盘","AliyundriveOpen","https://www.alipan.com/","client_id client_secret refresh_token ?drive_type",false),
        new Vendor("quark","夸克网盘","QuarkOpen","https://pan.quark.cn/","app_id sign_key access_token",false),
        new Vendor("189","天翼云盘","189CloudOpen","https://cloud.189.cn/","app_secret access_token",false),
        new Vendor("139","中国移动云盘","139CloudOpen","https://yun.139.com/","app_id app_secret device_id channel_id ?access_token ?refresh_token ?owner_msisdn",false),
        new Vendor("baidu","百度网盘","BaiduNetdisk","https://pan.baidu.com/","client_id client_secret refresh_token",false),
        new Vendor("xunlei","迅雷云盘","","","",false)
    };
    static final String INSTANCE="OpenListReadOnly";
    static final String CLOUD="OpenList";
    static Vendor vendor(String id)throws IOException{
        for(Vendor v:vendors)if(v.id().equals(id))return v;
        throw fail("未知网盘");
    }
    static String fields(Vendor v,int mode){
        return mode==0?(v.id.equals("115")?"refresh_token ?access_token":"refresh_token"):
                mode==1?v.fields:"url ?username ?password ?otp_code ?meta_password";
    }
    static Connection account(Vendor v,int mode,String name,String root,JSONObject form)throws IOException {
        if(mode<0 || mode>2 || mode==0 && !v.grant || mode==1 && v.driver.isEmpty())
            throw fail("当前网盘不支持该授权方式");
        JSONObject addition=new JSONObject();
        if(mode==0){
            OpenListGrant grant;
            try{grant=OpenListGrant.parse(v.id(),form.optString("refresh_token",""),form.optString("access_token",""));}
            catch(IOException invalid){throw fail(invalid.getMessage());}
            add(addition,"refresh_token",grant.refresh());
            if("115".equals(v.id()))add(addition,"access_token",grant.access());
            add(addition,"auth_source","openlist");
        }else for(String raw:fields(v,mode).split(" ")){
            String key=raw.replace("?","");
            String x=form.optString(key,"");
            if(x.trim().isEmpty()){
                if(raw.startsWith("?"))continue;
                throw fail("请填写必填项目");
            }
            add(addition,key,x);
        }
        if(mode==2)add(addition,"vendor",v.id);
        JSONObject cfg=new JSONObject();
        add(cfg,"vendor",v.id);add(cfg,"driver",mode==2?INSTANCE:v.driver);
        add(cfg,"addition",addition);
        if(!root.isEmpty())add(cfg,"root",root);
        String origin=mode==2?form.optString("url"):v.origin;
        var con=NetworkMusicSource.connection(CLOUD,origin,name.trim().isEmpty()?v.title:v.title+" · "+name.trim(),
                UUID.randomUUID().toString(),cfg.toString());
        validate(con);
        return con;
    }
    private static JSONObject validate(Connection c)throws IOException{
        JSONObject cfg;
        try{cfg=new JSONObject(c.password());}catch(JSONException invalid){throw new IOException();}
        Vendor v=vendor(cfg.optString("vendor"));
        String driver=cfg.optString("driver");
        JSONObject a=cfg.optJSONObject("addition");
        if(a==null || driver.isEmpty() || c.password().length()>48000 || !CLOUD.equals(c.protocol()))
            throw new IOException();
        if(driver.equals(INSTANCE)){
            if(!v.id.equals(a.optString("vendor")))throw new IOException();
            if(!"https".equals(c.endpoint().getScheme()) && !"127.0.0.1".equals(c.endpoint().getHost()))
                throw fail("OpenList 服务器需要 HTTPS");
            add(a,"url",c.endpoint().toString());
        }else if(!driver.equals(v.driver) || !c.endpoint().toString().equals(v.origin)
                || (a.has("auth_source")&&!v.grant))throw new IOException();
        return cfg;
    }
    static byte[] utf8(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static JSONObject result(byte[] b)throws IOException {
        if(b!=null)try{
            var result=new JSONObject(new String(b,StandardCharsets.UTF_8));
            if(result.optBoolean("ok"))return result;
        }catch(JSONException ignored){}
        throw fail("网盘未能完成请求，请检查目录权限和授权");
    }
    private static final Map<String,Session> sessions=new ConcurrentHashMap<>();
    private static final ScheduledThreadPoolExecutor expiry=new ScheduledThreadPoolExecutor(1);
    static {expiry.setRemoveOnCancelPolicy(true);}
    private static class Session{
        volatile Connection config;
        int handle, users;
        ScheduledFuture<?> idle;
        Session(Connection c){config=c;}
    }
    private final Context context;
    private final Session session;
    private boolean closed;
    static Connection latest(Connection c){
        Session s=CLOUD.equals(c.protocol())?sessions.get(c.user()):null;
        return s==null?c:s.config;
    }
    static void forget(Connection c){
        if(!CLOUD.equals(c.protocol()))return;
        Session s=sessions.remove(c.user());
        if(s!=null)expiry.execute(()->retire(s));
    }
    private static void retire(Session s){
        synchronized(s){
            if(s.users!=0)return;
            sessions.remove(s.config.user(),s);
            if(s.handle>0){OpenListBridge.drop(s.handle);s.handle=0;}
        }
    }
    OpenListTransport(Context context,Connection c)throws IOException{
        if(context==null || !OpenListBridge.available)throw fail("此版本未包含 OpenList 模块");
        this.context=context.getApplicationContext();
        Session s=sessions.computeIfAbsent(c.user(),ignored->new Session(c));
        session=s;
        synchronized(s){
            if(sessions.get(c.user())!=s)throw fail("连接已更新，请重试");
            if(s.idle!=null)s.idle.cancel(false);
            if(s.handle==0){
                try{
                    JSONObject cfg=validate(s.config);
                    add(cfg,"data_dir",this.context.getNoBackupFilesDir().getPath());
                    add(cfg,"mount_id",c.user());
                    int h=OpenListBridge.mount(utf8(cfg.toString()));
                    if(h<=0)throw fail("无法登录，请检查网盘类型、应用权限及授权有效期");
                    s.handle=h;
                    rotate();
                }catch(IOException ex){retire(s);throw ex;}
            }
            s.users++;
        }
    }
    private void rotate()throws IOException{
        synchronized(session){
            Connection c=session.config;
            if(sessions.get(c.user())!=session)return;
            var update=result(OpenListBridge.snapshot(session.handle)).optJSONObject("addition");
            if(update==null || update.length()==0)return;
            JSONObject cfg=validate(c),a=cfg.optJSONObject("addition");
            boolean changed=false;
            for(String key:new String[]{"access_token","refresh_token","expires_at","token"}){
                String next=update.optString(key);
                if(next.isEmpty() || next.equals(a.optString(key)))continue;
                if("token".equals(key) && INSTANCE.equals(cfg.optString("driver"))){
                    a.remove("password");a.remove("otp_code");
                }
                add(a,key,next);
                changed=true;
            }
            if(changed){
                var config=new Connection(c.protocol(),c.endpoint(),c.domain(),c.user(),cfg.toString());
                NetworkMusicSource.rotate(context,config);
                session.config=config;
            }
        }
    }
    private int handle()throws IOException{
        check();
        if(closed || sessions.get(session.config.user())!=session)throw fail("网盘目录已退出");
        return session.handle;
    }
    static byte[] path(List<String> path)throws IOException{
        for(String name:path)if(!NetworkMusicSource.validName(name))throw new IOException();
        return utf8("/"+String.join("/",path));
    }
    public List<Entry> list(List<String> path)throws IOException{
        byte[] bytes=OpenListBridge.directory(handle(),path(path));
        rotate();
        JSONArray items=result(bytes).optJSONArray("items");
        if(items==null)throw new IOException();
        List<Entry> out=new ArrayList<>();
        Set<String> names=new HashSet<>();
        for(int i=0;i<items.length();i++){
            check();
            JSONObject o=items.optJSONObject(i);
            if(o==null)throw new IOException();
            String name=o.optString("name");
            if(!NetworkMusicSource.validName(name)||!names.add(name))throw fail("同一目录下存在重复或不支持的文件名");
            long mtime=0;
            try{mtime=java.time.Instant.parse(o.optString("modified")).toEpochMilli();}catch(RuntimeException ignored){}
            out.add(new Entry(name,o.optBoolean("is_dir"),o.optLong("size",-1),mtime));
        }
        return out;
    }
    public Entry stat(List<String> path)throws IOException{
        if(!path.isEmpty())for(Entry e:list(path.subList(0,path.size()-1)))
            if(e.name().equals(path.get(path.size()-1)))return e;
        throw new IOException();
    }
    public Reader open(List<String> path)throws IOException{
        long[] pair=OpenListBridge.open(handle(),path(path));
        if(pair==null){rotate();throw fail("无法读取原始音频，请检查下载权限");}
        int id=(int)pair[0];
        try{rotate();}catch(IOException ex){OpenListBridge.release(id);throw ex;}
        return new Reader(){
            private boolean finished;
            private byte[] window=new byte[0];
            private long first=-1;
            public long size(){return pair[1];}
            public synchronized int read(long pos,byte[] data,int count)throws IOException{
                handle();
                if(finished||pos<0||count<0)throw new IOException();
                int n=(int)Math.min(size()-Math.min(pos,size()),Math.min(data.length,count));
                if(n==0)return 0;
                n=Math.min(n,2*1024*1024);
                if(first<0 || pos<first || pos-first>window.length-n){
                    byte[] next=new byte[(int)Math.min(size()-pos,Math.max(n,256*1024))];
                    if(!OpenListBridge.read(id,pos,next,next.length))throw fail("网盘分段读取失败，请重试");
                    first=pos;window=next;
                }
                System.arraycopy(window,(int)(pos-first),data,0,n);return n;
            }
            public synchronized void close()throws IOException{
                if(!finished){finished=true;OpenListBridge.release(id);rotate();}
            }
        };
    }
    public void close(){
        synchronized(session){
            if(closed)return;
            closed=true;
            if(--session.users==0){
                session.idle=expiry.schedule(()->retire(session),
                        sessions.get(session.config.user())==session?180:0,TimeUnit.SECONDS);
            }
        }
    }
}
