package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.util.AtomicFile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;
import org.rlplayer.android.MusicLibrary.Tags;

/** SAF cannot atomically replace a document. Keep a synced, app-private undo copy
 * and a write-ahead record until the user explicitly discards it. */
final class TagBackup {
    static final List<String> EXT=Arrays.asList("flac","mp3","ogg","opus","m4a","wma","wav","wv");
    record Edit(String id,Uri uri,String name,Tags before,Tags after){}
    static int type(String name){return EXT.indexOf(name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT));}
    static boolean local(Context c,Uri uri){
        if(BuildConfig.DEBUG&&c.getPackageName().endsWith(".qa")&&"file".equals(uri.getScheme()))return true;
        return "content".equals(uri.getScheme()) && ("com.android.externalstorage.documents".equals(uri.getAuthority())
                ||"com.android.providers.media.documents".equals(uri.getAuthority())
                ||"com.android.providers.downloads.documents".equals(uri.getAuthority()));
    }
    static JSONArray fields(Tags t){
        return new JSONArray().put(t.title()).put(t.artist()).put(t.album()).put(t.albumArtist());
    }
    static Tags tags(JSONObject record,String key)throws Exception{
        JSONArray a=record.getJSONArray(key);
        return new Tags(a.getString(0),a.getString(1),a.getString(2),a.getString(3));
    }
    static File root(Context c){return new File(c.getNoBackupFilesDir(),"tag-history");}
    static List<File> records(Context c){
        var files=root(c).listFiles(f->f.isDirectory()&&new File(f,"undo.json").exists());
        if(files==null)return Collections.emptyList();
        Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed());
        return Arrays.asList(files);
    }
    static JSONObject journal(File dir)throws Exception{
        return new JSONObject(new String(new AtomicFile(new File(dir,"undo.json")).readFully(),StandardCharsets.UTF_8));
    }
    static void mark(File dir,JSONObject record,String state)throws Exception{
        record.put("state",state);
        AtomicFile file=new AtomicFile(new File(dir,"undo.json"));
        var out=file.startWrite();
        try{out.write(record.toString().getBytes(StandardCharsets.UTF_8));out.getFD().sync();file.finishWrite(out);}
        catch(Exception ex){file.failWrite(out);throw ex;}
    }
    static String copy(FileDescriptor in,FileDescriptor out,int interruptAfter)throws Exception{
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        byte[] b=new byte[65536];long offset=0;
        for(;;){
            int n=Os.pread(in,b,0,b.length,offset);
            if(n==0)break;
            if(out!=null&&Os.pwrite(out,b,0,n,offset)!=n)throw new IOException("文件写入不完整");
            offset+=n;digest.update(b,0,n);
            if(interruptAfter>0&&offset>=interruptAfter)throw new IOException("中断模拟");
        }
        if(out!=null){Os.ftruncate(out,offset);Os.fsync(out);}
        return android.util.Base64.encodeToString(digest.digest(),android.util.Base64.NO_WRAP);
    }
    static String hash(File file)throws Exception{
        try(var f=new FileInputStream(file)){return copy(f.getFD(),null,0);}
    }
    static synchronized File apply(Context c,Edit e,int interruptAfter)throws Exception{
        if(!local(c,e.uri)||type(e.name)<0||!MusicLibrary.trackId(c,e.uri).equals(e.id))
            throw new IOException("只支持已选中的本地原始曲目");
        if(interruptAfter!=0&&!c.getPackageName().endsWith(".qa"))throw new IOException();
        for(File prior:records(c)){
            var r=journal(prior);
            if(r.getString("id").equals(e.id)&&!Arrays.asList("applied","restored").contains(r.getString("state")))
                throw new IOException("请先恢复上一次中断的写入");
        }
        JSONArray before=fields(e.before),after=fields(TagOrganizer.validate(e.after));
        byte[][] changed=new byte[4][];
        for(int i=0;i<4;i++)if(!after.getString(i).equals(before.getString(i)))
            changed[i]=after.getString(i).getBytes(StandardCharsets.UTF_8);
        File dir=new File(root(c),UUID.randomUUID().toString());
        if(!dir.mkdirs())throw new IOException("无法建立备份");
        File backup=new File(dir,"original"),candidate=new File(dir,"candidate");
        boolean locked=false;
        try(var fd=c.getContentResolver().openFileDescriptor(e.uri,"rw")){
            long size=fd.getStatSize();
            if(size<=0||size>0xffff0000L||dir.getUsableSpace()<2*size+16777216L)throw new IOException("备份空间不足或文件过大");
            FileDescriptor source=fd.getFileDescriptor();
            String old;
            try(var out=new FileOutputStream(backup)){old=copy(source,out.getFD(),0);}
            if(!old.equals(hash(backup)))throw new IOException("备份校验失败");
            int rw=ParcelFileDescriptor.MODE_CREATE|ParcelFileDescriptor.MODE_READ_WRITE;
            long frames;
            try(var in=ParcelFileDescriptor.open(backup,ParcelFileDescriptor.MODE_READ_ONLY);
                var out=ParcelFileDescriptor.open(candidate,rw)){
                JSONObject sourceTags=new JSONObject(new String(NativeDsp.containerAudio(in.getFd(),-1,0),StandardCharsets.UTF_8));
                String[] keys={"title","artist","album","albumArtist"};
                for(int i=0;i<4;i++){
                    String actual=sourceTags.optString(keys[i]);
                    if(changed[i]!=null&&!actual.isEmpty()&&!actual.equals(before.getString(i)))
                        throw new IOException("原件资料和预览不同，请先重新扫描");
                }
                frames=NativeDsp.copyTags(in.getFd(),out.getFd(),type(e.name),changed);
                Os.fsync(out.getFileDescriptor());
            }
            String target=hash(candidate);
            JSONObject record=new JSONObject().put("id",e.id).put("name",e.name).put("old",old).put("target",target)
                    .put("before",before).put("after",after).put("frames",frames).put("time",System.currentTimeMillis());
            if(!copy(source,null,0).equals(old))throw new IOException("文件已被修改，取消写入");
            mark(dir,record,"writing");locked=true;
            try(var in=new FileInputStream(candidate)){
                copy(in.getFD(),source,interruptAfter);
                if(!copy(source,null,0).equals(target))throw new IOException("原件回读失败");
                mark(dir,record,"applied");
            }catch(Exception error){
                // QA can leave a pending write behind to exercise recovery after restart.
                if(interruptAfter==0)restore(c,dir,e.uri);
                throw error;
            }
            candidate.delete();
            return dir;
        }finally{if(!locked){backup.delete();candidate.delete();dir.delete();}}
    }
    // After abrupt termination, the same descriptor can hold a prefix of the
    // candidate and an old suffix. Never overwrite unrelated third-party edits.
    private static void checkPartial(FileDescriptor fd,File a,File b)throws Exception{
        long size=Os.fstat(fd).st_size;
        if(size<Math.min(a.length(),b.length())||size>Math.max(a.length(),b.length()))throw new IOException("原件大小冲突");
        byte[] current=new byte[65536],left=current.clone(),right=current.clone();
        try(var l=new RandomAccessFile(a,"r");var r=new RandomAccessFile(b,"r")){
            long offset=0;
            while(offset<size){
                int n=Os.pread(fd,current,0,(int)Math.min(current.length,size-offset),offset);
                if(n<=0)throw new IOException("无法读取原件");
                int ln=(int)Math.max(0,Math.min(n,a.length()-offset)),rn=(int)Math.max(0,Math.min(n,b.length()-offset));
                l.readFully(left,0,ln);r.readFully(right,0,rn);
                for(int i=0;i<n;i++)
                    if((i>=ln||current[i]!=left[i])&&(i>=rn||current[i]!=right[i]))
                        throw new IOException("文件已被其他程序修改，请导出备份");
                offset+=n;
            }
        }
    }
    static synchronized void restore(Context c,File dir,Uri uri)throws Exception{
        JSONObject r=journal(dir);
        if(!local(c,uri)||!MusicLibrary.trackId(c,uri).equals(r.getString("id")))throw new IOException("不是原来的文件");
        File backup=new File(dir,"original"),candidate=new File(dir,"candidate");
        String old=r.getString("old"),target=r.getString("target");
        if(!old.equals(hash(backup)))throw new IOException("备份校验失败");
        try(var file=c.getContentResolver().openFileDescriptor(uri,"rw")){
            FileDescriptor fd=file.getFileDescriptor();
            String actual=copy(fd,null,0);
            if(!old.equals(actual)){
                if(!target.equals(actual)){
                    if(!Arrays.asList("writing","restoring").contains(r.getString("state"))||!candidate.exists()||!target.equals(hash(candidate)))
                        throw new IOException("原件已变化，请导出备份");
                    checkPartial(fd,backup,candidate);
                }else if(!candidate.exists()){
                    try(var out=new FileOutputStream(candidate)){copy(fd,out.getFD(),0);}
                    if(!target.equals(hash(candidate)))throw new IOException("无法保存恢复记录");
                }
                mark(dir,r,"restoring");
                try(var in=new FileInputStream(backup)){copy(in.getFD(),fd,0);}
                if(!old.equals(copy(fd,null,0)))throw new IOException("恢复回读失败，备份已保留");
            }
            mark(dir,r,"restored");
            candidate.delete();
        }
    }
    static synchronized void discard(File dir)throws Exception{
        if(!Arrays.asList("restored","applied").contains(journal(dir).getString("state")))throw new IOException("请先恢复中断的写入");
        Files.deleteIfExists(new File(dir,"original").toPath());
        Files.deleteIfExists(new File(dir,"candidate").toPath());
        new AtomicFile(new File(dir,"undo.json")).delete();
        dir.delete();
    }
}
