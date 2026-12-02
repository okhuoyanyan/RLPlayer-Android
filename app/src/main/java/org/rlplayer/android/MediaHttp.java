package org.rlplayer.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONException;
import org.json.JSONObject;

/** All account requests use a non-redirecting client. Never include response text or URLs in errors. */
final class MediaHttp {
    static final OkHttpClient CLIENT = new OkHttpClient.Builder().followRedirects(false)
            .followSslRedirects(false).callTimeout(50, TimeUnit.SECONDS).build();
    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)",Pattern.CASE_INSENSITIVE);
    interface Locator { Request locate(boolean refresh) throws IOException; }
    static final class Busy extends IOException {
        final int seconds;
        Busy(String wait) {
            super(UiStrings.t("服务繁忙，请稍后再试"));
            int n;
            try { n=Integer.parseInt(wait); } catch(NumberFormatException invalid){n=0;}
            seconds=Math.max(n,0);
        }
    }

    static NetworkMusicTransport.TransportFailure fail(String message) {
        return new NetworkMusicTransport.TransportFailure(UiStrings.t(message));
    }
    static void check() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }
    static boolean local(String host) {
        return host.equals("localhost") || host.equals("::1")
            || host.matches("(127|10)\\.\\d+\\.\\d+\\.\\d+|192\\.168\\.\\d+\\.\\d+|172\\.(1[6-9]|2\\d|3[01])\\.\\d+\\.\\d+");
    }

    static JSONObject json(OkHttpClient client, Request request) throws IOException {
        check();
        try (Response response = client.newCall(request).execute()) {
            if(response.code()==429 || response.code()>=500)throw new Busy(response.header("Retry-After","0"));
            if (response.code()==401 || response.code()==403) throw fail("授权失败或已过期，请重新登录");
            if (!response.isSuccessful() || response.body()==null) {
                if (response.code() == 400 && request.url().host().equals("pan.baidu.com")
                        && "listall".equals(request.url().queryParameter("method"))) {
                    throw new Busy(response.header("Retry-After","10"));
                }
                throw new NetworkMusicTransport.TransportFailure(
                        UiStrings.t("服务暂时无法访问，请检查地址和网络")+" (HTTP "+response.code()+")");
            }
            return new JSONObject(new String(bounded(response.body().byteStream(), 16*1024*1024), StandardCharsets.UTF_8));
        } catch (JSONException e) { throw fail("服务器返回的资料格式不正确"); }
    }
    static byte[] bounded(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] copy=new byte[8192];
        for(int n;(n=in.read(copy))>=0;){
            check();
            if(n>limit-out.size())throw fail("服务器返回的内容过大");
            out.write(copy,0,n);
        }
        return out.toByteArray();
    }
    static void add(JSONObject o,String k,Object v) throws IOException {
        try {o.put(k,v);} catch(JSONException e){throw new IOException();}
    }
    static String required(JSONObject value,String key) throws IOException {
        String s=value.optString(key,"");
        if(s.isEmpty() || value.isNull(key))throw fail("服务返回的资料不完整");
        return s;
    }
    static boolean baiduHost(HttpUrl url, boolean cdn) {
        return url!=null && url.isHttps() && url.port()==443 && url.username().isEmpty()
            && url.password().isEmpty() && (url.host().endsWith(".baidu.com")
            || (cdn && url.host().endsWith(".baidupcs.com")));
    }

    /** A small seekable window. Validate every partial response before exposing original media bytes. */
    static NetworkMusicTransport.Reader open(OkHttpClient client, Locator locator, long expected, boolean baidu)
            throws IOException {
        class Reader implements NetworkMusicTransport.Reader {
            Request target;
            long length=expected, start=-1;
            byte[] window=new byte[0];
            Reader() throws IOException {
                target=locator.locate(false);
                if(length<=0) refill(0,1);
            }
            public long size(){return length;}
            public void close(){window=new byte[0];start=-1;}
            public int read(long pos,byte[] data,int size) throws IOException {
                check();
                if(pos<0 || size<0)throw new IOException();
                if(pos>=length || size==0)return 0;
                int count=(int)Math.min(Math.min(data.length,size),length-pos);
                if(start<0 || pos<start || pos-start+count>window.length){
                    boolean consecutive=start>=0 && pos>=start && pos<=start+window.length;
                    int wanted=consecutive ? Math.min(window.length*2,2*1024*1024) : 256*1024;
                    int chunk=(int)Math.min(Math.max(Math.max(wanted,256*1024),count),length-pos);
                    try {refill(pos,chunk);}
                    catch(NetworkMusicTransport.TransportFailure invalid){throw invalid;}
                    catch(IOException transientError){
                        check();
                        refill(pos,(int)Math.min(Math.max(count,256*1024),length-pos));
                    }
                }
                System.arraycopy(window,(int)(pos-start),data,0,count);
                return count;
            }
            void refill(long pos,int count) throws IOException {
                long end=pos+count-1;
                boolean renewed=false;
                for(int attempt=0;attempt<7;attempt++){
                    check();
                    Request req=target.newBuilder().header("Accept-Encoding","identity")
                            .header("Range","bytes="+pos+"-"+end).build();
                    try(Response res=client.newCall(req).execute()){
                        if(res.isRedirect()){
                            HttpUrl next=target.url().resolve(res.header("Location",""));
                            if(baidu && baiduHost(next,true)){
                                target=new Request.Builder().url(next).header("User-Agent","pan.baidu.com").build();
                            } else if(!baidu && next!=null && next.host().equals(target.url().host())
                                    && next.port()==target.url().port() && next.scheme().equals(target.url().scheme())){
                                target=target.newBuilder().url(next).build();
                            } else throw fail("服务器返回了不受信任的下载地址");
                            continue;
                        }
                        if(baidu && !renewed && (res.code()==403 || res.code()==401)){
                            renewed=true;
                            target=locator.locate(true);
                            continue;
                        }
                        var body=res.body();
                        if(body==null || res.header("Content-Type","").matches("(?i).*(json|html|xml).*"))
                            throw fail("服务器没有返回音频数据");
                        if(res.code()==200 && pos==0 && length<=16*1024*1024L){
                            byte[] whole=bounded(body.byteStream(),16*1024*1024);
                            if(whole.length<count || (length>0 && length!=whole.length))throw new IOException();
                            length=whole.length; window=whole;start=0;return;
                        }
                        var m=RANGE.matcher(res.header("Content-Range",""));
                        if(res.code()!=206 || !m.matches() || Long.parseLong(m.group(1))!=pos
                                || Long.parseLong(m.group(2))!=end)throw fail("服务器未正确支持原始音频分段读取");
                        long total=Long.parseLong(m.group(3));
                        if(total<=end || (length>0 && total!=length))throw fail("文件大小有变化，请重新扫描目录");
                        byte[] b=bounded(body.byteStream(),count);
                        if(b.length!=count)throw new IOException();
                        length=total; window=b;start=pos;return;
                    } catch(NumberFormatException invalid){throw new IOException();}
                }
                throw new IOException();
            }
        }
        return new Reader();
    }
}
