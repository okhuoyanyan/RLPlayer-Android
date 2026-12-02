package org.rlplayer.android;

import android.content.Intent;
import android.os.Build;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Positive allow-list. Do not export exceptions, logs, paths, URIs or device identifiers. */
final class LocalFeedback {
    static final int SAVE=66;
    private static final String[] ISSUES={"播放中断","没有声音","外接设备","曲库或歌词","网络连接","界面显示","其他问题"};

    static String snapshot(int issue,PlaybackService.State s) {
        StringBuilder b=new StringBuilder("RLPlayer Android ").append(BuildConfig.VERSION_NAME)
                .append(" · ").append(BuildConfig.VERSION_CODE).append("\nAndroid API ").append(Build.VERSION.SDK_INT)
                .append("\n反馈分类 · ").append(ISSUES[issue]).append('\n');
        if(s==null)return b.append("本机服务未连接\n").toString();
        b.append("播放状态 · ").append(s.playing?"正在播放":s.preparing?"正在准备":s.paused?"暂停":"停止")
                .append("\n缓冲 · ").append(s.buffering?"是":"否")
                .append("\n错误提示 · ").append(s.error==null||s.error.isEmpty()?"无":"有")
                .append("\n目标 · ").append(s.targetRate).append(" Hz")
                .append("\n监听 · ").append(s.monitorRate).append(" Hz / ").append(s.monitorBits).append(" bit")
                .append("\nDSD 倍率 · ").append(s.dsdMultiple).append('\n');
        if(s.processingFacts!=null){
            var f=s.processingFacts;
            b.append("输入 · ").append(f.sourceRate).append(" Hz / ").append(f.sourceBits).append(" bit")
                    .append("\nUSB 独占 · ").append(f.usbSessionActive?"已连接":f.usbExclusive?"等待设备":"关")
                    .append("\nGPU 运算 · ").append(f.usedGpu?"是":"否").append('\n');
        }
        return b.toString();
    }

    static void zip(OutputStream out,String preview) throws IOException {
        if(out==null)throw new IOException();
        try(ZipOutputStream zip=new ZipOutputStream(out)){
            zip.putNextEntry(new ZipEntry("RLPlayer.txt"));
            zip.write(preview.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    static Intent share(String preview) {
        return Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT,preview),"选择反馈接收方");
    }

    static void show(MainActivity host) {
        host.dialog().setTitle("选择反馈分类").setItems(ISSUES,(d,i)->{
            PlaybackService p=host.outputService();
            String preview=snapshot(i,p==null?null:p.state());
            host.dialog().setTitle("诊断预览 · 不自动上传").setMessage(preview)
                    .setNegativeButton("取消",null)
                    .setNeutralButton("保存 ZIP",(a,b)->host.saveFeedback(preview))
                    .setPositiveButton("分享文字",(a,b)->host.startActivity(share(preview))).show();
        }).show();
    }
}
