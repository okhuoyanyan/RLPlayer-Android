package org.rlplayer.android;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.*;
import android.net.Uri;
import android.view.WindowManager;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class RecorderPanel {
    static final int MIC=7830,SAVE=7831;
    private final MainActivity a;
    private final AtomicBoolean stop=new AtomicBoolean();
    private boolean running;
    private File saving;
    RecorderPanel(MainActivity a){this.a=a;}
    void stop(){stop.set(true);}
    private File root(){return new File(a.getNoBackupFilesDir(),"captures");}
    void show(){
        if(running){a.toast("录音尚未结束");return;}
        PlayerSheet panel=new PlayerSheet(a,"录音与监听");
        a.hint(panel.body,"只在本页录音。离开应用或输入中断时会保留已有内容。应用内的录音请及时另存，卸载会清除。");
        panel.option("选择输入并录音","手机麦克风或系统可见的外部输入",false,()->{
            if(a.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
                a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},MIC);
            else inputs();
        });
        File[] files=root().listFiles(f->f.isFile()&&f.getName().endsWith(".wav"));
        if(files!=null){
            Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed());
            for(File f:files)panel.option(f.getName(),String.format(Locale.ROOT,"%.2f MiB",f.length()/1048576.),false,()->manage(f));
        }
        panel.present();
    }
    void inputs(){
        var manager=a.getSystemService(AudioManager.class);
        PlayerSheet s=new PlayerSheet(a,"录音输入");
        s.option("系统默认输入","",false,()->options(null));
        for(var device:manager.getDevices(AudioManager.GET_DEVICES_INPUTS)){
            if(device.getType()==AudioDeviceInfo.TYPE_TELEPHONY||device.getType()==AudioDeviceInfo.TYPE_REMOTE_SUBMIX)continue;
            s.option(device.getProductName()+" · #"+device.getId(),"",false,()->options(device));
        }
        s.present();
    }
    private void options(AudioDeviceInfo input){
        var ui=a.ui();var body=ui.stack();
        body.addView(ui.label("时长（秒）· 1 至 7200，随时可停止",14,ui.ink,true));
        EditText time=ui.input("60");time.setInputType(2);time.setText("60");body.addView(time);
        CheckBox stereo=new CheckBox(a);stereo.setText("双声道 · 默认单声道");body.addView(stereo);
        CheckBox rate=new CheckBox(a);rate.setText("44.1 kHz · 默认 48 kHz");body.addView(rate);
        AudioDeviceInfo ear=Arrays.stream(a.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                .filter(InputCapture::headphones).findFirst().orElse(null);
        CheckBox monitor=new CheckBox(a);monitor.setEnabled(ear!=null);
        monitor.setText(ear==null?"监听需连接有线耳机":"低音量监听 · "+ear.getProductName());body.addView(monitor);
        body.addView(ui.label("16 位 WAV。录音前请先停播音乐，监听时先调低耳机音量。",13,ui.muted,false));
        a.dialog().setTitle("开始录音").setView(body).setNegativeButton("取消",null)
                .setPositiveButton("开始",(v,k)->{
                    try{
                        int seconds=Integer.parseInt(time.getText().toString());
                        if(seconds<1||seconds>7200)throw new NumberFormatException();
                        start(input,monitor.isChecked()?ear:null,rate.isChecked()?44100:48000,stereo.isChecked()?2:1,seconds);
                    }catch(NumberFormatException bad){a.toast("录音时间无效");}
                }).show();
    }
    private void start(AudioDeviceInfo input,AudioDeviceInfo ear,int rate,int ch,int seconds){
        if(running)return;
        var service=a.outputService();
        if(service!=null&&(service.state().playing||service.state().preparing)){a.toast("请先暂停音乐");return;}
        File dir=root();
        if(!dir.exists()&&!dir.mkdirs()){a.toast("不能创建录音目录");return;}
        File file=new File(dir,"RL-"+new java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS",Locale.ROOT).format(new Date())+".wav");
        running=true;stop.set(false);
        var dialog=a.dialog().setTitle("正在录音").setMessage("正在打开输入").setPositiveButton("结束并保存",(v,i)->stop()).create();
        dialog.setOnDismissListener(v->stop());
        dialog.show();dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(()->{
            String message;
            try{
                var result=InputCapture.record(a,file,input,ear,rate,ch,seconds,stop,
                        frames->a.runOnUiThread(()->dialog.setMessage((frames/rate)+" / "+seconds+" 秒")));
                message=result.status()+" · "+result.input()+" · "+String.format(Locale.ROOT,"%.1f 秒",result.frames()/(double)rate);
            }catch(Exception e){message="录音停止 · "+e.getMessage();}
            if(file.length()<=44)file.delete();
            String text=message;
            a.runOnUiThread(()->{
                running=false;
                if(a.isDestroyed()||a.isFinishing())return;
                dialog.dismiss();a.toast(text);
                if(file.isFile()&&a.hasWindowFocus())manage(file);
            });
        },"input-record").start();
    }
    private void manage(File file){
        PlayerSheet sheet=new PlayerSheet(a,file.getName());
        sheet.option("另存 WAV","选择手机目录，保存后可以加入曲库",false,()->{
            saving=file;
            a.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("audio/wav").putExtra(Intent.EXTRA_TITLE,file.getName()),SAVE);
        });
        sheet.option("删除应用内录音","不会影响已另存的文件",false,()->a.dialog().setTitle("删除这份录音？")
                .setNegativeButton("取消",null).setPositiveButton("删除",(d,k)->a.toast(file.delete()?"已删除":"删除失败")).show());
        sheet.present();
    }
    void export(Uri uri){
        File file=saving;saving=null;
        if(file==null||uri==null){a.toast("请重新选择录音");return;}
        new Thread(()->{
            try{
                InputCapture.finalizeFile(file);
                try(var fd=a.getContentResolver().openFileDescriptor(uri,"rw");var in=new FileInputStream(file)){
                    if(fd.getStatSize()!=0)throw new IOException("目标文件不为空");
                    String hash=TagBackup.copy(in.getFD(),fd.getFileDescriptor(),0);
                    if(!hash.equals(TagBackup.copy(fd.getFileDescriptor(),null,0)))throw new IOException("读回不完整");
                }
                a.runOnUiThread(()->a.toast("已另存 WAV"));
            }catch(Exception e){a.runOnUiThread(()->a.toast("另存失败 · "+e.getMessage()));}
        },"input-save").start();
    }
}
