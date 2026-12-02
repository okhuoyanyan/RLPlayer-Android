package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

final class BatchAudioExportChecks {
    static String run(Context context) throws Exception {
        require(context.getPackageName().endsWith(".qa"),"QA only");
        File work = Files.createTempDirectory(context.getCacheDir().toPath(), "batch-audio-check-").toFile();
        try {
            File source = new File(work, "source.wav");
            Files.write(source.toPath(), wave());
            LocalAudio audio = new LocalAudio(context, work);
            File wav = audio.render(Uri.fromFile(source), 0, "", new org.json.JSONObject()).wav;
            File dsf = audio.renderDsd(Uri.fromFile(source), 64).wav;
            File destination = new File(work, "exports");
            require(destination.mkdir(), "创建隔离测试目录");
            File existing = new File(destination, "_歌曲-RLPlayer.wav");
            byte[] original = {4, 5, 6};
            Files.write(existing.toPath(), original);
            require("_CON.demo".equals(BatchAudioExport.safeStem("CON.demo")), "设备保留名处理");

            BatchAudioExport export = new BatchAudioExport();
            String wavName = export.save(wav, localDirectory(destination, null), "../歌曲", 0);
            require("_歌曲-RLPlayer (2).wav".equals(wavName), "文件名安全且冲突自动编号");
            require(Arrays.equals(original, Files.readAllBytes(existing.toPath())), "同名已有文件保持原样");
            File completed = new File(destination, wavName);
            require(Arrays.equals(Files.readAllBytes(wav.toPath()), Files.readAllBytes(completed.toPath())), "WAV 完整写出");
            String dsfName = export.save(dsf, localDirectory(destination, null), "歌曲", 64);
            File completedDsf = new File(destination, dsfName);
            require(dsfName.endsWith("-DSD64.dsf") &&
                    Arrays.equals(Files.readAllBytes(dsf.toPath()), Files.readAllBytes(completedDsf.toPath())), "DSF 完整写出");

            BatchAudioExport cancellation = new BatchAudioExport();
            require(cancellation.begin(), "开始模拟批量写入");
            try {
                cancellation.save(wav, localDirectory(destination, cancellation::cancel), "取消", 0);
                throw new AssertionError("写入期间取消应退出");
            } catch (IOException expected) {
                require(cancellation.cancelled(), "在写入中触发取消");
                require(!new File(destination, "取消-RLPlayer.wav").exists(), "清理未完成一首");
                require(completed.isFile() && completedDsf.isFile(), "取消时保留之前写完的 WAV 和 DSF");
            } finally {
                cancellation.end();
            }
            var sourceTrack=new MusicLibrary.Track("qa",Uri.fromFile(source),"测试","","",100,44100,16,"audio/wav",null);
            for(int bits:new int[]{6,8}){
                var spec=new MultilevelExport(bits,7,64);
                var ml=spec.render(context,sourceTrack);
                try{
                    var name=export.saveExperiment(ml,localDirectory(destination,null),"实验",spec);
                    byte[] bytes=Files.readAllBytes(new File(destination,name).toPath());
                    var h=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                    int samples=128+h.getInt(44);
                    require(name.endsWith(".rlmultilevel")&&h.getLong(72)==282240&&bytes.length==samples+282240+32,"frames");
                    long hash=0xcbf29ce484222325L;
                    Set<Integer> levels=new HashSet<>();
                    for(int i=0;i<bytes.length-32;i++){
                        int q=bytes[i]&255;
                        hash=(hash^q)*0x100000001b3L;
                        if(i>=samples){require(q<(1<<bits),"index");levels.add(q);}
                    }
                    require(levels.size()>8&&hash==h.getLong(bytes.length-8),"levels or checksum");
                }finally{ml.delete();}
            }
            return "PASS WAV / DSF / 6 and 8-bit multilevel, original preserved, cancellation cleanup";
        } finally {
            try (var paths = Files.walk(work.toPath())) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder())
                        .collect(java.util.stream.Collectors.toList())) Files.delete(path);
            }
        }
    }

    private static BatchAudioExport.Directory localDirectory(File folder, Runnable afterWrite) {
        return (stem, extension, mime) -> {
            Set<String> names = new HashSet<>();
            String[] entries = folder.list();
            if (entries == null) throw new IOException("无法枚举测试目录");
            for (String entry : entries) names.add(BatchAudioExport.nameKey(entry));
            String name = BatchAudioExport.availableName(names, stem, extension);
            File target = new File(folder, name);
            OutputStream output = Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return new BatchAudioExport.Target() {
                @Override public String name() { return name; }
                @Override public OutputStream open() {
                    if (afterWrite == null) return output;
                    return new FilterOutputStream(output) {
                        @Override public void write(byte[] bytes, int start, int length) throws IOException {
                            out.write(bytes, start, length);
                            afterWrite.run();
                        }
                    };
                }
                @Override public boolean delete() throws IOException {
                    output.close();
                    return Files.deleteIfExists(target.toPath());
                }
            };
        };
    }

    private static byte[] wave() {
        int frames = 4410;
        ByteBuffer data = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x46464952).putInt(data.capacity() - 8).putInt(0x45564157);
        data.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1);
        data.putInt(44100).putInt(88200).putShort((short) 2).putShort((short) 16);
        data.putInt(0x61746164).putInt(frames * 2);
        for (int frame = 0; frame < frames; frame++)
            data.putShort((short) (8192 * Math.sin(frame * 2 * Math.PI * 440 / 44100)));
        return data.array();
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
