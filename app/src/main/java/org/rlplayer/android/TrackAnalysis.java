package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.widget.EditText;
import android.widget.LinearLayout;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/** Offline analyses never submit track details and never modify the source. */
final class TrackAnalysis {
    private final MainActivity host;
    private final List<MusicLibrary.Track> selected = new ArrayList<>();

    TrackAnalysis(MainActivity host, MusicLibrary.Track reference) {
        this.host=host;
        selected.add(reference);
    }

    void select() {
        PlayerSheet sheet=new PlayerSheet(host,"音质分析与版本比较");
        int i=0;
        for (MusicLibrary.Track t : selected) {
            boolean reference=i==0;
            sheet.option("V"+(++i)+" · "+t.title,t.displayAlbum()+" · "+(reference?"参考曲":"点此移除"), reference, ()->{
                if(!reference) selected.remove(t);
                select();
            });
        }
        if (selected.size()<4) sheet.option("添加其他版本","在曲库里按歌名查找",false,this::search);
        sheet.option(selected.size()>1?"对齐并比较":"分析这首歌",
                "全程在本机计算 · 网盘歌曲请先离线缓存",false,this::start);
        sheet.present();
    }

    private void search() {
        EditText query=host.ui().input("歌名关键词");
        query.setText(selected.get(0).title);query.selectAll();
        host.dialog().setTitle("查找版本").setView(query).setNegativeButton("返回",(d,i)->select())
                .setPositiveButton("查找",(d,i)->{
                    String fragment=query.getText().toString().trim();
                    host.analysisWorker().execute(()->{
                        List<MusicLibrary.Track> hits=MusicLibrary.get(host).findVersions(fragment);
                        hits.removeIf(t->selected.stream().anyMatch(old->old.id.equals(t.id)));
                        host.runOnUiThread(()->{
                            if(host.closed())return;
                            String[] names=new String[hits.size()];
                            for(int k=0;k<hits.size();k++){
                                MusicLibrary.Track t=hits.get(k);
                                names[k]=t.title+" · "+t.displayAlbum()+" · "+MainActivity.format(t);
                            }
                            var picker=host.dialog().setTitle(hits.isEmpty()?"未找到其他版本":"选择版本（最多显示 100 首）")
                                    .setNegativeButton("返回",(a,b)->select()).setNeutralButton("重新查找",(a,b)->search());
                            if(!hits.isEmpty())picker.setItems(names,(a,b)->{selected.add(hits.get(b));select();});
                            picker.show();
                        });
                    });
                }).show();
    }

    private void start() {
        PlayerDialog busy=host.dialog().setTitle("正在分析")
                .setMessage("逐段读取整首录音，比较时只对重叠区段评分。")
                .setNegativeButton("取消",null).create();
        AtomicBoolean cancelled=new AtomicBoolean();
        busy.show();
        Future<?> work=host.analysisWorker().submit(()->{
            try {
                JSONObject report=inspect(host,selected);
                host.runOnUiThread(()->{
                    if(host.closed()||cancelled.get()||!busy.isShowing())return;
                    busy.dismiss();show(report);
                });
            } catch(Exception failure) {
                host.runOnUiThread(()->{
                    if(host.closed()||cancelled.get()||!busy.isShowing())return;
                    busy.dismiss();
                    host.dialog().setTitle("本次无法完成分析").setMessage(failure.getMessage())
                            .setPositiveButton("返回",(d,i)->select()).show();
                });
            }
        });
        busy.setOnDismissListener(d->{cancelled.set(true);work.cancel(true);});
    }

    static JSONObject inspect(Context context,List<MusicLibrary.Track> songs) throws Exception {
        List<File> tmp=new ArrayList<>();
        List<ParcelFileDescriptor> opened=new ArrayList<>();
        int[] descriptors=new int[songs.size()];
        boolean[] decoded=new boolean[songs.size()];
        LocalAudio audio=new LocalAudio(context,context.getCacheDir());
        try {
            for(int i=0;i<songs.size();i++){
                if(Thread.currentThread().isInterrupted())throw new InterruptedException();
                MusicLibrary.Track track=songs.get(i);
                Uri uri=track.uri;
                if(NetworkMusicSource.owns(context,uri)){
                    File offline=OfflineMusic.saved(context,uri);
                    if(offline==null || track.isCueTrack())throw new IOException("请将整首音源离线缓存或导入本机再分析");
                    uri=Uri.fromFile(offline);
                }
                if(track.isCueTrack()){
                    File sub=CueTrackSource.render(context,audio,track).wav;
                    tmp.add(sub);uri=Uri.fromFile(sub);
                }
                int magic;
                try(DataInputStream in=new DataInputStream(context.getContentResolver().openInputStream(uri))){
                    magic=in.readInt();
                }
                if(magic!=0x52494646 && magic!=0x664c6143){
                    File pcm;
                    if(magic==0x44534420||magic==0x46524d38){
                        pcm=audio.render(uri,0,"").wav;tmp.add(pcm);
                    } else {
                        pcm=File.createTempFile("quality-",".wav",context.getCacheDir());tmp.add(pcm);
                        if(ContainerAudio.supports(track))ContainerAudio.decode(context,uri,pcm,0);
                        else PlatformPcmDecoder.decode(context,uri,pcm);
                    }
                    decoded[i]=true;
                    uri=Uri.fromFile(pcm);
                }
                var file=context.getContentResolver().openFileDescriptor(uri,"r");
                if(file==null)throw new IOException("音源已不可用");
                opened.add(file);descriptors[i]=file.getFd();
            }
            JSONObject report=new JSONObject(NativeDsp.analyzeFiles(descriptors));
            for(int i=0;i<songs.size();i++)
                report.getJSONArray("versions").getJSONObject(i).put("decoded",decoded[i]);
            return report;
        } finally {
            for(var f:opened)try{f.close();}catch(IOException ignored){}
            for(File f:tmp)Files.deleteIfExists(f.toPath());
        }
    }

    private static String value(JSONObject o,String key) {
        return o.isNull(key)?"—":String.format(Locale.ROOT,"%.2f",o.optDouble(key));
    }

    private void show(JSONObject result) {
        boolean multi=selected.size()>1;
        PlayerSheet sheet=new PlayerSheet(host,multi?"对齐后的录音比较":"整曲音质分析");
        PlayerUi ui=host.ui();
        JSONArray versions=result.optJSONArray("versions");
        LinearLayout panel=sheet.body;
        String caveat="疑似有损只说明频谱存在特征，老录音、滤波或降采样也可能产生相似结果。使用位数按整曲最低非零位估算，抖动会抬高结果，不能证明原始精度。";
        panel.addView(ui.label(caveat,13,ui.muted,false));
        if(multi)panel.addView(ui.label("共同区段 "+value(result,"window")+" 秒 · 分数仅供参考",15,ui.ink,true));
        for(int i=0;i<versions.length();i++){
            JSONObject v=versions.optJSONObject(i);
            ui.gap(panel,12);
            panel.addView(ui.label("V"+(i+1)+" · "+selected.get(i).title,17,ui.ink,true));
            panel.addView(ui.label(selected.get(i).displayAlbum(),13,ui.muted,false));
            String bits=v.optBoolean("decoded")?"按解码后的 PCM 分析，不能反推源位深"
                    :v.optInt("used")>0?"使用 "+v.optInt("used")+" / "+v.optInt("bits")+" 位":"浮点或静音 · 位数不适用";
            String status= switch(v.optInt("verdict")){
                case 1 -> "疑似有损"; case 2 -> "带宽受限"; case 3 -> "证据不足";
                default -> "未检出明显有损特征";
            };
            if (v.optBoolean("decoded")) status="仅评价解码后信号";
            panel.addView(ui.label(v.optInt("rate")+" Hz · "+bits+"\n"+status+" · "+v.optString("reason"),13,ui.ink,false));
            if(multi)panel.addView(ui.label("对齐偏移 "+Math.round(1000*v.optDouble("lag"))+" 毫秒 · 相关度 "+
                    value(v,"corr")+" · 参考分 "+value(v,"score"),13,ui.ink,false));
        }
        String[][] rows={{"动态 DR (dB)","dr"},{"综合响度 (LUFS)","lufs"},{"响度范围 (LU)","lra"},
                {"采样峰值 (dBFS)","peak"},{"真峰值 (dBTP)","truePeak"},{"均方根 (dBFS)","rms"},
                {"峰均比 (dB)","crest"},{"接近满幅 (%)","clipped"},{"低电平本底 (dBFS)","floor"},{"估算信噪比 (dB)","snr"},
                {"频谱截止 (Hz)","cutoff"},{"截止置信度","confidence"},{"频谱重心 (Hz)","centroid"},{"95% 能量 (Hz)","rolloff"},
                {"10 kHz 以上 (dB)","hf"},{"左右相关度","channelCorr"},{"混单声道损失 (dB)","monoLoss"},
                {"单音失真及噪声 (dB)","thdn"},{"双音互调 (dB)","imd"}};
        ui.gap(panel,12);
        for(String[] row:rows){
            panel.addView(ui.label(row[0],14,ui.muted,false));
            StringBuilder line=new StringBuilder();
            for(int i=0;i<versions.length();i++){
                if(i>0)line.append("    ");
                if(multi)line.append("V").append(i+1).append(" ");
                line.append(value(versions.optJSONObject(i),row[1]));
            }
            panel.addView(ui.label(line.toString(),15,ui.ink,true));ui.gap(panel,6);
        }
        if(multi)panel.addView(ui.label(result.optString("note"),13,ui.muted,false));
        sheet.present();
    }
}
