package org.rlplayer.android;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.IOException;
import java.util.function.Consumer;

record MultilevelExport(int bits,int order,int multiple) {
    String name(){return "AHM"+bits+"-"+order+"-x"+multiple;}
    static void choose(MainActivity a,Consumer<MultilevelExport> next){
        a.dialog().setTitle("离线多电平实验")
                .setMessage("只接受 44.1 或 48 kHz 整数倍的原始 WAV，最高 384 kHz，最多双声道。"
                        +"使用固定的安卓滤波器，保留原曲时长，不应用音乐台处理。输出 .rlmultilevel 文件供电脑分析，不能送到 DAC 播放。")
                .setItems(new String[]{"6 位 · 5 阶","6 位 · 7 阶","8 位 · 5 阶","8 位 · 7 阶"},(d,i)->
                    a.dialog().setTitle("选择输出倍率")
                    .setMessage("以 44.1 或 48 kHz 为基准。双声道每分钟约 340 MB 起，随倍率成倍增加。单曲上限 2 GiB。")
                    .setItems(new String[]{"×64","×128","×256","×512","×1024"},
                        (choice,j)->next.accept(new MultilevelExport(i<2?6:8,i%2==0?5:7,64<<j))).show()).show();
    }
    File render(Context c,MusicLibrary.Track track)throws IOException{
        if(track.isCueTrack()||!("file".equals(track.uri.getScheme())||"content".equals(track.uri.getScheme())))
            throw new IOException("请先将单曲导出为本地 WAV");
        var source=new LocalAudio(c,c.getCacheDir()).sourcePcm(track.uri);
        if(source==null||source.channels<1||source.channels>2||source.rate<44100||source.rate>384000
                ||source.rate%44100!=0&&source.rate%48000!=0||source.frames<=0||source.frames>0xffffffffL)
            throw new IOException("不支持这个 WAV 的规格");
        long rate=(source.rate%44100==0?44100L:48000L)*multiple;
        long bytes=4096+(source.frames*rate+source.rate/2)/source.rate*source.channels;
        if(bytes>(1L<<31)||c.getCacheDir().getUsableSpace()<2*bytes+32L*1024*1024)
            throw new IOException("超过单曲 2 GiB 上限或空间不足，请选短曲或降低倍率");
        File temp=File.createTempFile("multilevel-",".rlmultilevel",c.getCacheDir());
        boolean ready=false;
        try{
            try(var in=c.getContentResolver().openFileDescriptor(track.uri,"r");
                var out=ParcelFileDescriptor.open(temp,ParcelFileDescriptor.MODE_READ_WRITE)){
                if(in==null)throw new IOException("无法读取原件");
                NativeDsp.multilevel(in.getFd(),out.getFd(),bits,multiple,order);
            }
            ready=true;return temp;
        }finally{if(!ready)temp.delete();}
    }
}
