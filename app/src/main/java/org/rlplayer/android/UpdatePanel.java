package org.rlplayer.android;

import android.content.Intent;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.json.JSONObject;
import org.rlplayer.android.VerifiedUpdate.Release;

final class UpdatePanel {
    private static final AtomicBoolean busy=new AtomicBoolean();
    private static final OkHttpClient client=new OkHttpClient.Builder().followSslRedirects(false)
            .callTimeout(15,java.util.concurrent.TimeUnit.MINUTES).build();

    static void show(MainActivity a){
        var p=a.getSharedPreferences("updater",0);
        var ui=a.ui();var body=ui.stack();
        var address=ui.input("HTTPS 更新清单地址");
        address.setSingleLine(true);address.setText(p.getString("source",""));
        body.addView(ui.label("当前版本 "+BuildConfig.VERSION_NAME+" · "+BuildConfig.VERSION_CODE+
                "\n手动填写发布者提供的 android.json 地址。只接受同包名、同签名且版本更高的安装包。",14,ui.ink,false));
        body.addView(address);
        a.dialog().setTitle("检查更新").setView(body).setNegativeButton("取消",null)
                .setNeutralButton("清除地址",(d,i)->p.edit().remove("source").apply())
                .setPositiveButton("检查",(d,i)->{
                    String url=address.getText().toString().trim();
                    work(a,"正在读取版本清单",()->{
                        VerifiedUpdate.https(url);
                        var b=new ByteArrayOutputStream();
                        get(url,b,16384);
                        Release release=VerifiedUpdate.parse(url,new JSONObject(new String(b.toByteArray(),StandardCharsets.UTF_8)),a.getPackageName());
                        p.edit().putString("source",url).apply();
                        return ()->{
                            if(release.code()<=BuildConfig.VERSION_CODE){a.toast("没有更高版本");return;}
                            a.dialog().setTitle("发现 "+release.name()).setMessage(String.format(Locale.ROOT,
                                    "版本号 %d · %.1f MiB\n下载后会核对签名和完整性。",release.code(),release.size()/1048576.))
                                    .setNegativeButton("取消",null).setPositiveButton("下载并验证",(v,k)->stage(a,release)).show();
                        };
                    });
                }).show();
    }
    static long get(String url,OutputStream target,long maximum)throws Exception{
        return get(client,url,target,maximum);
    }
    static long get(OkHttpClient transport,String url,OutputStream target,long maximum)throws Exception{
        VerifiedUpdate.https(url);
        var request=new Request.Builder().url(url).build();
        try(var result=transport.newCall(request).execute()){
            var body=result.body();
            if(result.code()!=200||body==null||body.contentLength()>maximum||!result.request().url().isHttps())
                throw new IOException("无法读取更新或超出大小限制");
            var stream=body.byteStream();
            byte[] data=new byte[65536];long count=0;int n;
            while((n=stream.read(data))!=-1){
                if((count+=n)>maximum)throw new IOException("超过更新大小限制");
                target.write(data,0,n);
            }
            return count;
        }
    }
    private static void stage(MainActivity a,Release manifest){
        work(a,"正在下载和验证安装包",()->{
            File dir=VerifiedUpdate.dir(a);
            if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("无可用缓存");
            File target=new File(dir,manifest.hash()+".apk");
            byte[] trusted=VerifiedUpdate.installedCert(a);
            if(!target.isFile()){
                File temp=File.createTempFile("checking-",".apk",dir);
                try{
                    try(var stream=new FileOutputStream(temp)){
                        get(manifest.url(),stream,manifest.size());
                        stream.getFD().sync();
                    }
                    VerifiedUpdate.verify(a,manifest,temp,BuildConfig.VERSION_CODE,trusted);
                    if(!temp.setReadOnly()||!temp.renameTo(target))throw new IOException("无法保存安装包");
                }finally{temp.delete();}
            }else VerifiedUpdate.verify(a,manifest,target,BuildConfig.VERSION_CODE,trusted);
            File[] old=dir.listFiles();
            if(old!=null)for(File f:old)if(!f.equals(target))f.delete();
            return ()->a.dialog().setTitle("更新验证通过").setMessage(manifest.name()+"\nSHA-256\n"+manifest.hash()
                    +"\n请在系统界面核对并决定是否安装。").setNegativeButton("取消",null)
                    .setPositiveButton("系统安装",(v,i)->{
                        try{a.startActivity(VerifiedUpdate.installer(a,manifest.hash()));}
                        catch(RuntimeException error){a.toast("系统安装器不可用或未授权");}
                    }).show();
        });
    }
    private static void work(MainActivity a,String title,java.util.concurrent.Callable<Runnable> operation){
        if(!busy.compareAndSet(false,true)){a.toast("上一次检查尚未结束");return;}
        a.toast(title);
        new Thread(()->{
            Runnable completion;
            try{completion=operation.call();}
            catch(Exception x){completion=()->a.toast("更新已停止 · "+(x instanceof IOException?x.getMessage():"无法验证清单或安装包"));}
            finally{busy.set(false);}
            Runnable r=completion;
            a.runOnUiThread(()->{if(!a.isDestroyed()&&!a.isFinishing())r.run();});
        },"apk-update").start();
    }
}
