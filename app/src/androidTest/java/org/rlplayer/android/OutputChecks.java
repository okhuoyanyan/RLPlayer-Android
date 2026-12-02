package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Intent;
import android.media.AudioManager;
import android.media.AudioDeviceInfo;
import android.net.Uri;
import android.os.SystemClock;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.List;
import org.json.*;
import static org.rlplayer.android.CodecChecks.check;

final class OutputChecks {
    static void surround(LocalAudio audio,File f,int channels,int layout)throws Exception {
        int frames=512,rate=48000,block=channels*2,size=frames*block;
        java.nio.ByteBuffer wav = java.nio.ByteBuffer.allocate(68 + size).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(60 + size).putInt(0x45564157).putInt(0x20746d66).putInt(40)
                .putShort((short) 0xfffe).putShort((short) channels).putInt(rate).putInt(rate * block)
                .putShort((short) block).putShort((short) 16).putShort((short) 22).putShort((short) 16).putInt(layout)
                .put(new byte[]{1, 0, 0, 0, 0, 0, 16, 0, (byte) 128, 0, 0, (byte) 170, 0, 56, (byte) 155, 113})
                .putInt(0x61746164).putInt(size);
        for (int frame = 0; frame < frames; frame++) {
            for (int channel = 0; channel < channels; channel++)
                wav.putShort((short) (frame == channels ? 32767 : frame == channel ? 16384 : 0));
        }

        Files.write(f.toPath(),wav.array());
        var multi=audio.renderStreaming(Uri.fromFile(f),0,"",new JSONObject(),0,s->{},0,
                (hz,ch,bits,sourceRate,level)->new int[]{hz,bits});
        try{
            byte[] data=Files.readAllBytes(multi.wav.toPath());
            check(multi.facts.optInt("channels")==channels&&data.length>=size,"negotiated layout");
            for(int i=0;i<size;i++)check(wav.array()[68+i]==data[data.length-size+i],"channel order");
        }finally{multi.wav.delete();}
        LocalAudio.SinkFormat stereo=(hz,ch,bits,sourceRate,level)->{
            if(ch!=2)throw new java.io.IOException("two channels only");
            return new int[]{hz,bits};
        };
        try{
            audio.renderStreaming(Uri.fromFile(f),0,"",new JSONObject().put("playbackMode","bit_perfect"),0,s->{},0,stereo);
            throw new AssertionError("implicit conversion during bit-perfect USB playback");
        }catch(java.io.IOException expected){check(expected.getMessage().contains("直通"),"wrong refusal");}
        var mixed=audio.renderStreaming(Uri.fromFile(f),0,"",new JSONObject(),0,s->{},0,stereo);
        try {
            check(mixed.facts.optInt("channels")==2&&mixed.facts.optInt("originalPcmChannels")==channels,"surround fallback");
            var b=ByteBuffer.wrap(Files.readAllBytes(mixed.wav.toPath())).order(ByteOrder.LITTLE_ENDIAN);
            int width=b.getShort(34)/8;
            for(int frame=0;frame<=channels;frame++)for(int side=0;side<2;side++){
                int value=0;
                for(int k=0;k<width;k++)value|=(b.get(44+(frame*2+side)*width+k)&255)<<((k+4-width)*8);
                double gain=1/(1+.70710678*(channels==4?1:channels==6?2:3));
                double want=frame==channels?32767./32768:frame==side?.5*gain:
                        (channels==4?frame==side+2:frame==2||frame==side+4||frame==side+6)?.5*gain*.70710678:0;
                check(Math.abs(value/2147483648.-want)<.00005,"downmix position "+frame);
            }
        }finally{mixed.wav.delete();}
    }
    static String run(Instrumentation t)throws Exception{
        var c=t.getTargetContext();
        check(c.getPackageName().endsWith(".qa"),"isolated QA required");
        System.setProperty("rlplayer.test.silent","true");
        var manager=c.getSystemService(AudioManager.class);
        var speaker=java.util.Arrays.stream(manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                .filter(d->d.getType()==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).findFirst().get();
        String key=OutputPolicy.key(speaker);
        var host=(MainActivity)t.startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        File f=File.createTempFile("outputs-",".wav",c.getCacheDir());
        try{
            var e=new JSONObject().put("boundRoute",key).put("bufferMs",250).put("clockRate",-1);
            check(OutputPolicy.target(e,96000)==88200&&OutputPolicy.target(e,44100)==48000,"cross family");
            check(OutputPolicy.stereo(c,e,6,false),"speaker downmix");
            var prefs=c.getSharedPreferences("qa-outputs",0);
            for(int i=0;i<4;i++){
                new StudioBank(1,"",new JSONObject().put("boundRoute","audio:"+i)).save(prefs,i);
                var bank=StudioBank.load(prefs,i);
                check(bank.withBypass().playbackEffects().getString("boundRoute").equals("audio:"+i)
                        &&bank.withDsd(true,64).playbackEffects().getString("boundRoute").equals("audio:"+i),"ABCD");
            }
            var db=new JSONArray();
            for(int i=0;i<8;i++)db.put(-2*i);
            var policy=new OutputPolicy(new JSONObject().put("channelDb",db).put("fadeMs",20));
            var buf=ByteBuffer.allocate(4800*16).order(ByteOrder.LITTLE_ENDIAN);
            while(buf.hasRemaining())buf.putShort((short)12000);
            policy.apply(buf.array(),4800,new PcmTrackOutput.Wave(8,48000,16,16,44,4800),0);
            for(int i=0;i<8;i++){
                check(buf.getShort(2*i)==0&&buf.getShort(4799*16+2*i)==0
                        &&buf.getShort(2400*16+2*i)==Math.round(12000*Math.pow(10,-.1*i)),"channel "+i);
            }
            var audio=new LocalAudio(c,c.getCacheDir());
            check(UsbExclusive.supportedOrder(6,0x3f)&&UsbExclusive.supportedOrder(8,0x63f)
                    &&!UsbExclusive.supportedOrder(6,0)&&!UsbExclusive.supportedOrder(8,0xff),"UAC2 speaker masks");
            surround(audio,f,4,0x33);surround(audio,f,6,0x3f);surround(audio,f,8,0x63f);
            TuningChecks.wave(f,4800,(i,ch)->.18*Math.sin(Math.PI*i/24));
            for(int rate:new int[]{44100,96000,88200}){
                var r=audio.render(Uri.fromFile(f),0,"",new JSONObject().put("clockRate",rate));
                try{
                    check(r.facts.optInt("outputFrames")==rate/10&&r.facts.optInt("outputRate")==rate,"clock "+r.facts);
                    var b=ByteBuffer.wrap(Files.readAllBytes(r.wav.toPath())).order(ByteOrder.LITTLE_ENDIAN);
                    double sum=0;
                    for(int i=rate/50;i<rate*4/50;i++)sum+=Math.pow(b.getInt(44+i*8)/2147483648.,2);
                    double rms=Math.sqrt(sum/(.06*rate));
                    check(Math.abs(rms-.18/Math.sqrt(2))<.002,"RMS "+rms);
                }finally{r.wav.delete();}
            }
            TuningChecks.wave(f,192000,(i,ch)->0);
            var track=new MusicLibrary.Track("bound",Uri.fromFile(f),"Silent test","","Test",4000,48000,32,"audio/wav",null);
            var p=host.outputService();
            t.runOnMainSync(()->p.setQueue(List.of(track),0,"",1,e));
            LiveCloudChecks.started(t,p,0);
            var s=LiveCloudChecks.state(t,p);
            check(s.processingFacts.androidRouteType==speaker.getType()&&s.processingFacts.audioTrackRate==44100
                    &&s.processingFacts.audioBufferFrames>=11025,"route "+s.message);
            for(String missing:new String[]{"audio:missing","usb:missing"}){
                var block=new JSONObject().put("boundRoute",missing);
                t.runOnMainSync(()->p.setQueue(List.of(track),0,"",1,block));
                var state=LiveCloudChecks.state(t,p);
                check(!state.playing&&!state.preparing&&!state.error.isEmpty(),"missing device fallback");
            }
            return "PASS 4 bank bindings incl bypass/DSD, missing system and USB blocked, 4.0/5.1/7.1 full layout and downmix signals exact, 8 trims + fades, 44.1 / 88.2 / 96 kHz tone & duration, bound speaker AudioTrack 44100 Hz buffer "+s.processingFacts.audioBufferFrames;
        }finally{
            t.runOnMainSync(()->{if(host.outputService()!=null)host.outputService().clearQueue();host.finish();});
            System.clearProperty("rlplayer.test.silent");
            f.delete();
        }
    }
}
