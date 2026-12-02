package org.rlplayer.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.json.JSONObject;

/** Small HTTPS JSON exchanges. No shared cookies, redirects, cached responses or response-body logging. */
final class PrivateLookup {
    private static final OkHttpClient CLIENT=new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(50, TimeUnit.SECONDS).readTimeout(45,TimeUnit.SECONDS).build();
    static JSONObject json(String url,String authorization,JSONObject data)throws Exception{
        return json(CLIENT,url,authorization,data);
    }
    static JSONObject json(OkHttpClient client,String url,String authorization,JSONObject data)throws Exception{
        Request.Builder b=new Request.Builder().url(url).header("User-Agent","RLPlayer-Android/"+BuildConfig.VERSION_NAME)
                .header("Accept","application/json");
        if(!authorization.isEmpty())b.header("Authorization",authorization);
        if(data!=null)b.post(RequestBody.create(data.toString(),okhttp3.MediaType.get("application/json; charset=utf-8")));
        var request=b.build();
        if(!request.url().isHttps())throw new IOException("资料查询只支持 HTTPS");
        if(Thread.currentThread().isInterrupted())throw new InterruptedException();
        try(var response=client.newCall(request).execute()){
            if(!response.isSuccessful()||response.body()==null)throw new IOException("服务返回 HTTP "+response.code());
            var in=response.body().byteStream();
            var out=new ByteArrayOutputStream();
            byte[] buffer=new byte[8192];
            for(int n;(n=in.read(buffer))!=-1;){
                if(Thread.currentThread().isInterrupted())throw new InterruptedException();
                if(out.size()+n>1048576)throw new IOException("服务返回内容过大");
                out.write(buffer,0,n);
            }
            return new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));
        }
    }
}
