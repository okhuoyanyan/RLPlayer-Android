package org.rlplayer.android;

import android.content.Context;
import android.media.*;
import android.os.Build;
import android.os.SystemClock;
import java.io.*;
import java.nio.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class InputCapture {
    record Result(long frames,int rate,int channels,String input,String status){}
    static boolean headphones(AudioDeviceInfo d){
        if(d==null||!d.isSink())return false;
        int type=d.getType();
        return type==AudioDeviceInfo.TYPE_WIRED_HEADPHONES||type==AudioDeviceInfo.TYPE_WIRED_HEADSET
                ||type==AudioDeviceInfo.TYPE_USB_HEADSET;
    }
    private static byte[] header(int rate,int channels,int size){
        var b=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x46464952).putInt(size+36).putInt(0x45564157).putInt(0x20746d66).putInt(16);
        b.putShort((short)1).putShort((short)channels).putInt(rate).putInt(rate*channels*2);
        b.putShort((short)(channels*2)).putShort((short)16).putInt(0x61746164).putInt(size);
        return b.array();
    }
    static void finalizeFile(File file)throws IOException{
        try(RandomAccessFile wav=new RandomAccessFile(file,"rw")){
            byte[] b=new byte[44];wav.readFully(b);
            var h=ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
            int rate=h.getInt(24),ch=h.getShort(22);
            if(h.getInt(0)!=0x46464952||(ch!=1&&ch!=2)||(rate!=48000&&rate!=44100)||wav.length()>Integer.MAX_VALUE)
                throw new IOException("无法识别录音");
            int bytes=(int)(wav.length()-44)/(2*ch)*2*ch;
            wav.setLength(bytes+44);wav.seek(0);wav.write(header(rate,ch,bytes));wav.getFD().sync();
        }
    }
    static void quiet(byte[] b,int n){
        // Attenuate samples before routing. A sudden change in system volume
        // cannot raise the digital monitor signal above -42 dBFS.
        for(int i=0;i<n;i+=2){
            int x=((b[i]&255)|(b[i+1]<<8))/128;
            b[i]=(byte)x;b[i+1]=(byte)(x>>8);
        }
    }
    static Result record(Context c,File file,AudioDeviceInfo input,AudioDeviceInfo ear,int rate,int channels,
                         int seconds,AtomicBoolean stop,java.util.function.LongConsumer progress)throws Exception{
        if((rate!=44100&&rate!=48000)||(channels!=1&&channels!=2)||seconds<1||seconds>7200||file.length()!=0)
            throw new IOException("录音参数无效");
        if(ear!=null&&!headphones(ear))throw new IOException("监听只允许已连接的有线耳机");
        int stride=channels*2;
        int mask=channels==1?AudioFormat.CHANNEL_IN_MONO:AudioFormat.CHANNEL_IN_STEREO;
        int enc=AudioFormat.ENCODING_PCM_16BIT;
        int min=AudioRecord.getMinBufferSize(rate,mask,enc);
        if(min<=0)throw new IOException("输入不支持所选格式");
        boolean test=BuildConfig.DEBUG&&c.getPackageName().endsWith(".qa");
        AudioRecord mic=new AudioRecord(MediaRecorder.AudioSource.MIC,rate,mask,enc,Math.max(min*2,rate*stride/5));
        AudioTrack speaker=null;
        String actual="",status="录音已结束";
        long frames=0,target=(long)rate*seconds;
        try{
            if(mic.getState()!=AudioRecord.STATE_INITIALIZED||input!=null&&!mic.setPreferredDevice(input))
                throw new IOException("无法启用所选输入");
            if(ear!=null){
                int output=channels==1?AudioFormat.CHANNEL_OUT_MONO:AudioFormat.CHANNEL_OUT_STEREO;
                speaker=new AudioTrack.Builder().setAudioAttributes(PlaybackService.ATTRIBUTES)
                        .setAudioFormat(new AudioFormat.Builder().setEncoding(enc).setSampleRate(rate).setChannelMask(output).build())
                        .setBufferSizeInBytes(Math.max(rate*stride/20,AudioTrack.getMinBufferSize(rate,output,enc))).build();
                if(!speaker.setPreferredDevice(ear))throw new IOException("无法指定耳机");
                speaker.setVolume(0);speaker.play();
            }
            try(var out=new FileOutputStream(file)){
                out.write(header(rate,channels,0));
                mic.startRecording();
                byte[] block=new byte[1024*stride];
                long last=SystemClock.elapsedRealtime(),next=0;
                int inputId=input==null?-1:input.getId();
                while(!stop.get()&&frames<target){
                    long now=SystemClock.elapsedRealtime();
                    if(now-last>3000)throw new IOException("输入超过三秒没有数据");
                    int n=mic.read(block,0,(int)Math.min(block.length,(target-frames)*stride),AudioRecord.READ_NON_BLOCKING);
                    if(test)java.util.Arrays.fill(block,(byte)0);
                    if(n<0||n%stride!=0)throw new IOException("音频输入已中断");
                    if(n==0){SystemClock.sleep(5);continue;}
                    last=now;
                    var route=mic.getRoutedDevice();
                    if(route==null||inputId>=0&&route.getId()!=inputId)throw new IOException("输入设备改变，已停止");
                    inputId=route.getId();actual=route.getProductName().toString();
                    if(now>=next){
                        if(file.getParentFile().getUsableSpace()<16L*1024*1024)throw new IOException("空间不足，已停止");
                        if(Build.VERSION.SDK_INT>=29){
                            var cfg=mic.getActiveRecordingConfiguration();
                            if(cfg!=null&&cfg.isClientSilenced())throw new IOException("系统暂停了麦克风");
                        }
                        next=now+250;progress.accept(frames);
                    }
                    out.write(block,0,n);frames+=n/stride;
                    if(speaker!=null){
                        quiet(block,n);
                        long deadline=SystemClock.elapsedRealtime()+150;
                        for(int offset=0;offset<n&&!stop.get();){
                            var output=speaker.getRoutedDevice();
                            if(!headphones(output)||output.getId()!=ear.getId())throw new IOException("监听耳机已离开");
                            if(frames==n/stride && offset==0 && !test)speaker.setVolume(1);
                            int wrote=speaker.write(block,offset,n-offset,AudioTrack.WRITE_NON_BLOCKING);
                            if(wrote<0||SystemClock.elapsedRealtime()>deadline)throw new IOException("耳机监听中断");
                            if(wrote==0)SystemClock.sleep(2);
                            offset+=wrote;
                        }
                    }
                }
                out.getFD().sync();
            }
        }catch(Exception error){
            if(frames==0)throw error;
            status=error.getMessage()==null?"输入中断":error.getMessage();
        }finally{
            if(speaker!=null){speaker.setVolume(0);speaker.release();}
            mic.release();
            if(file.length()>=44)finalizeFile(file);
        }
        return new Result(frames,rate,channels,actual,status);
    }
}
