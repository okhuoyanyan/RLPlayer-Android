package org.rlplayer.android;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class BatchFilesChecks {
    static final class Memory implements BatchAudioExport.Directory{
        final Map<String,ByteArrayOutputStream> files=new HashMap<>();
        Runnable writing;
        public BatchAudioExport.Target create(String stem,String ext,String type)throws IOException{
            var names=new HashSet<String>();
            for(String name:files.keySet())names.add(BatchAudioExport.nameKey(name));
            String name=BatchAudioExport.availableName(names,stem,ext);
            var stream=new ByteArrayOutputStream(){
                @Override public void write(byte[] data,int pos,int n){
                    super.write(data,pos,n);
                    if(writing!=null)writing.run();
                }
            };
            if(files.putIfAbsent(name,stream)!=null)throw new AssertionError(name);
            return new BatchAudioExport.Target(){
                public String name(){return name;}
                public OutputStream open(){return stream;}
                public boolean delete(){return files.remove(name,stream);}
            };
        }
    }
    public static void main(String[] args)throws Exception{
        // All file and activity results are dispatched by MainActivity.
        var routes=List.of(MainActivity.BATCH_EXPORT_DIRECTORY, MainActivity.FILES, MainActivity.DIRECTORY,
                MainActivity.EXPORT, MainActivity.TRANSFER, MainActivity.EQ_IMPORT, MainActivity.HEADPHONE_IMPORT,
                MainActivity.IR_IMPORT, MainActivity.STUDIO_PCM_FILE, MainActivity.STUDIO_DSD_FILE,
                MainActivity.LOCAL_COVER_IMAGE, MainActivity.CAST_SCREEN, LocalFeedback.SAVE,
                RecorderPanel.SAVE, TagWritePanel.PICK, TagWritePanel.RESTORE, TagWritePanel.EXPORT,
                RemotePlaybackViews.PICK_PEQ, LyricsScreen.PICK);
        assert new HashSet<>(routes).size()==routes.size() : "duplicate activity result code";
        var scratch=Files.createTempFile(Paths.get(".tools/tmp"),"batch-",".bin");
        byte[] bytes=new byte[170003];
        new Random(123).nextBytes(bytes);
        try{
            Files.write(scratch,bytes);
            var batch=new BatchAudioExport();
            var dir=new Memory();
            var file=scratch.toFile();
            assert batch.save(file,dir,"../Title",0).equals("_Title-RLPlayer.wav");
            assert batch.save(file,dir,"../title",0).equals("_title-RLPlayer (2).wav");
            assert batch.save(file,dir,"AUX",256).equals("_AUX-DSD256.dsf");
            assert batch.saveExperiment(file,dir,"合成",new MultilevelExport(8,5,64)).endsWith(".rlmultilevel");
            for(var stream:dir.files.values())assert Arrays.equals(stream.toByteArray(),bytes);
            assert batch.begin();
            dir.writing=batch::cancel;
            try{batch.save(file,dir,"cancelled",0);throw new AssertionError();}
            catch(IOException expected){assert batch.cancelled();}
            finally{batch.end();}
            assert dir.files.size()==4;
            System.out.println("PASS file names, multi-block copy, case collision and partial write cancellation");
        }finally{Files.delete(scratch);}
    }
}
