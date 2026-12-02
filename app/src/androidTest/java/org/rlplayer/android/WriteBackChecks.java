package org.rlplayer.android;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import android.content.Context;
import android.os.ParcelFileDescriptor;
import static org.rlplayer.android.CodecChecks.check;

final class WriteBackChecks {
    static String run(Context c)throws Exception{
        if(!c.getPackageName().endsWith(".qa"))throw new IllegalStateException();
        String[] formats={"flac","mp3","ogg","opus","m4a","wma","wav","wv"};
        StringBuilder log=new StringBuilder();
        int fail=0;
        for(String name:new String[]{"wb","cover"})for(int i=0;i<formats.length;i++){
            File source=new File(c.getCacheDir(),name+"."+formats[i]);
            if(!source.isFile()&&name.equals("cover")&&i!=0&&i!=1&&i!=4)continue;
            File dest=File.createTempFile("write-",".tmp",c.getCacheDir());
            log.append(source.getName()).append(" ");
            try(var in=ParcelFileDescriptor.open(source,ParcelFileDescriptor.MODE_READ_ONLY);
                var out=ParcelFileDescriptor.open(dest,ParcelFileDescriptor.MODE_READ_WRITE)){
                long frames=NativeDsp.copyTags(in.getFd(),out.getFd(),i,
                        new byte[][]{"测试🎧".getBytes(StandardCharsets.UTF_8),null,null,null});
                check(frames>90000,"frames");
                log.append(frames).append(", ");
            }catch(Exception x){fail++;log.append(x.getMessage()).append(", ");}
            finally{Files.deleteIfExists(dest.toPath());}
        }
        File file=File.createTempFile("undo-",".wav",c.getCacheDir());
        try{
            Files.copy(new File(c.getCacheDir(),"wb.wav").toPath(),file.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            String old=TagBackup.hash(file);
            var uri=android.net.Uri.fromFile(file);
            var edit=new TagBackup.Edit(MusicLibrary.trackId(c,uri),uri,file.getName(),
                    new MusicLibrary.Tags("Original","Old artist","",""),new MusicLibrary.Tags("曲名🎧","艺术家","新专辑",""));
            try{TagBackup.apply(c,edit,65536);throw new AssertionError("no interruption");}
            catch(java.io.IOException expected){check("中断模拟".equals(expected.getMessage()),expected.getMessage());}
            File dir=TagBackup.records(c).stream().filter(d->{
                try{return TagBackup.journal(d).optString("id").equals(edit.id());}catch(Exception bad){return false;}
            }).findFirst().get();
            check(!old.equals(TagBackup.hash(file)),"partial write never happened");
            TagBackup.restore(c,dir,uri);
            check(old.equals(TagBackup.hash(file)),"recovery mismatch");
            TagBackup.discard(dir);
            dir=TagBackup.apply(c,edit,0);
            byte[] written=Files.readAllBytes(file.toPath());
            try(var out=new java.io.RandomAccessFile(file,"rw")){out.write(9);}
            try{TagBackup.restore(c,dir,uri);throw new AssertionError("external modification lost");}
            catch(java.io.IOException expected){}
            check(Files.readAllBytes(file.toPath())[0]==9,"external change");
            Files.write(file.toPath(),written);
            TagBackup.restore(c,dir,uri);
            check(old.equals(TagBackup.hash(file)),"undo mismatch");
            TagBackup.discard(dir);
            log.append("interrupted mid-write, recovered, refused external modification, successful undo");
        }finally{file.delete();}
        check(fail==0,log.toString());
        return "PASS "+log.toString();
    }
}
