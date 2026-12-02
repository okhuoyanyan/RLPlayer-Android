package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

final class OfflineMusic {
    static boolean cacheOnly(Context c,String id){
        return c.getSharedPreferences("cloud-options",0).getBoolean("offline."+id,false);
    }
    static void setCacheOnly(Context c,String id,boolean enabled){
        c.getSharedPreferences("cloud-options",0).edit().putBoolean("offline."+id,enabled).apply();
        if(enabled)CloudAudioBuffer.forget(id);
    }
    interface Progress {void show(long done,long total);}
    private static File directory(Context context,String id) {
        if(!UUID.fromString(id).toString().equals(id))throw new IllegalArgumentException();
        return new File(new File(context.getNoBackupFilesDir(),"network-audio"),id);
    }
    private static File file(Context context,Uri uri){
        String id=NetworkMusicSource.location(uri).id();
        try{
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(uri.toString().getBytes(StandardCharsets.UTF_8));
            return new File(directory(context,id),java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash)+".media");
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    static File saved(Context context,Uri uri){
        File f=file(context,uri);
        return f.isFile() && f.length()>0?f:null;
    }
    static boolean remove(Context context,Uri uri){
        File f=file(context,uri);return !f.exists()||f.delete();
    }
    static void forget(Context context,String id){
        File d=directory(context,id);File[] list=d.listFiles();
        if(list!=null)for(File f:list)if(f.isFile())f.delete();
        d.delete();
    }
    static long fetch(Context context,Uri uri,Progress progress)throws IOException{
        var loc=NetworkMusicSource.location(uri);
        var source=NetworkMusicSource.read(context,loc.id());
        try(var t=source.connection().connect(context);var r=t.open(NetworkMusicProvider.path(source,loc))){
            return cache(context,uri,r,progress);
        }
    }
    static long cache(Context context,Uri uri,NetworkMusicTransport.Reader reader, Progress progress)throws IOException{
        long size=reader.size();
        File dest=file(context,uri);
        // The staging file is automatically reclaimable if Android kills the app during transfer.
        File temp=File.createTempFile("download-",".partial",context.getCacheDir());
        try{
            if(size<=0 || size>temp.getUsableSpace()-32*1024*1024)throw MediaHttp.fail("手机存储空间不足或文件大小未知");
            try(FileOutputStream out=new FileOutputStream(temp)){
                byte[] bytes=new byte[256*1024];
                long pos=0,last=0;
                while(pos<size){
                    MediaHttp.check();
                    int wanted=(int)Math.min(bytes.length,size-pos);
                    int n=reader.read(pos,bytes,wanted);
                    if(n<=0||n>wanted)throw new IOException();
                    out.write(bytes,0,n);pos+=n;
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(now-last>=120 || pos==size){progress.show(pos,size);last=now;}
                }
                out.getFD().sync();
            }
            synchronized(NetworkMusicSource.class){
                MediaHttp.check();
                if(!NetworkMusicSource.exists(context,NetworkMusicSource.location(uri).id()))throw new IOException();
                Files.createDirectories(dest.toPath().getParent());
                Files.move(temp.toPath(),dest.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            }
            return size;
        }finally{temp.delete();}
    }
}
