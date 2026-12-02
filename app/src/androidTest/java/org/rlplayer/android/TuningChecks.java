package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import org.json.JSONObject;

/** Pure render tests. No speaker, microphone or device volume changes. */
final class TuningChecks {
    private static final int RATE = 48000;
    interface Signal { double sample(int frame, int channel); }
    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
    static void wave(File f, int n, Signal signal) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(44+n*8).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x46464952).putInt(36+n*8).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short)1).putShort((short)2).putInt(RATE).putInt(RATE*8)
                .putShort((short)8).putShort((short)32).putInt(0x61746164).putInt(n*8);
        for (int i=0;i<n;i++) for (int c=0;c<2;c++) b.putInt((int)Math.rint(signal.sample(i,c)*2147483648.));
        Files.write(f.toPath(), b.array());
    }

    private static final class Clip {
        final ByteBuffer data;
        final JSONObject facts;
        Clip(LocalAudio audio, File f, JSONObject options) throws Exception {
            LocalAudio.Rendered r = audio.render(Uri.fromFile(f), 0, "", options);
            facts = r.facts;
            try { data = ByteBuffer.wrap(Files.readAllBytes(r.wav.toPath())).order(ByteOrder.LITTLE_ENDIAN); }
            finally { Files.deleteIfExists(r.wav.toPath()); }
            check(data.getShort(34)==32 && data.getInt(36)==0x61746164, "unexpected output " + facts);
        }
        double at(int i, int c) { return data.getInt(44+i*8+c*4)/2147483648.; }
        double rms(int first, int end) {
            double s=0;
            for(int i=first;i<end;i++) {double v=at(i,0);s+=v*v;}
            return Math.sqrt(s/(end-first));
        }
    }
    private static double db(double ratio) {return 20*Math.log10(ratio);}
    private static JSONObject on(String name) throws Exception {return new JSONObject().put(name,true);}
    private static JSONObject cross(double hz,double attenuation) throws Exception {
        return new JSONObject().put("crossfeed","custom").put("crossHz",hz).put("crossDb",attenuation);
    }
    static String run(Context c) throws Exception {
        check(c.getPackageName().endsWith(".qa"),"QA only");
        File f=File.createTempFile("signal-", ".wav",c.getCacheDir());
        LocalAudio audio=new LocalAudio(c, c.getCacheDir());
        StringBuilder log = new StringBuilder();
        String irId=null;
        android.content.SharedPreferences p=c.getSharedPreferences("tuning-test",0);
        try {
            wave(f,9011,(i,ch)->ch==0 && i==100?.5:0);
            JSONObject off=cross(915,7).put("crossfeed","off").put("isp",false).put("loudness",false).put("cleanup",0);
            check(!StudioBank.requiresDsp(off),"disabled parameters enabled DSP");
            check(Arrays.equals(Files.readAllBytes(f.toPath()),new Clip(audio,f,off).data.array()),"off changed original");
            Clip mild=new Clip(audio,f,cross(300,15)),strong=new Clip(audio,f,cross(1200,3));
            check(strong.at(100,1)>mild.at(100,1) && mild.at(100,1)>0,"crossfeed response");
            for(JSONObject invalid: new JSONObject[]{cross(299,6),cross(1201,6),cross(700,2.9),cross(700,15.1)}) {
                try {new Clip(audio,f,invalid);throw new AssertionError("accepted "+invalid);}
                catch(IOException expected){check(expected.getMessage().contains("交叉馈送"),"wrong rejection");}
            }
            log.append("off byte-exact. Crossfeed impulse right ").append(mild.at(100,1)).append(" / ").append(strong.at(100,1)).append(", 4 invalid rejected.\n");

            wave(f,50013,(i,ch)->i<16382 ? 0 : i%4<2?.86:-.86);
            Clip raw=new Clip(audio,f,new JSONObject()), trimmed=new Clip(audio,f,on("isp"));
            double attenuation=db(trimmed.at(20000,0)/raw.at(20000,0));
            double peak=trimmed.facts.getDouble("ispPeak");
            check(peak>1 && trimmed.facts.getInt("ispFrames")==50013 && trimmed.facts.getInt("ispOvers")>0
                    && attenuation>=-3.00001 && Math.abs(attenuation-trimmed.facts.getDouble("ispTrim"))<.001
                    && peak*Math.pow(10,attenuation/20)<1,"ISP "+trimmed.facts);
            log.append(String.format(Locale.ROOT,"ISP %.5f, actual %.3f dB.\n",peak,attenuation));

            wave(f,11*RATE,(i,ch)->i<10*RATE?.2 : i%4<2?.86:-.86);
            File monitor=File.createTempFile("preview-", ".wav", c.getCacheDir());
            try (var in=android.os.ParcelFileDescriptor.open(f,android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                 var out=android.os.ParcelFileDescriptor.open(monitor,android.os.ParcelFileDescriptor.MODE_READ_WRITE)) {
                JSONObject limited=new JSONObject(NativeDsp.renderWithTypedEq(in.getFd(),out.getFd(),0,RATE,0,"",
                        0,0,"off",null,-1,0,0,"none",0,"cpu",32,ignored->{},null,null,0,0,0,
                        "","",0,false,0,0,null,0,0,"",false,new double[]{700,12,0,0,1,0,-100,.5,6},-1));
                check("partial".equals(limited.getString("ispScan")) && limited.getInt("ispFrames")==10*RATE
                        && limited.getDouble("ispTrim")==0,"partial coverage");
            } finally {Files.deleteIfExists(monitor.toPath());}
            check(new Clip(audio,f,on("isp")).facts.getDouble("ispTrim")<0,"full scan missed late peak");
            log.append("Late overs: monitor partial (480000 frames), export detected.\n");
            wave(f,3*RATE,(i,ch)->.9*Math.sin(2*Math.PI*i*30/RATE));
            Clip flat=new Clip(audio,f,on("loudness"));
            check(Arrays.equals(flat.data.array(),Files.readAllBytes(f.toPath())),"loudness at 0");
            double last=0;
            for(int v:new int[]{-15,-30}){
                Clip quiet=new Clip(audio,f,on("loudness").put("volumeDb",v));
                double gain=db(quiet.rms(RATE,2*RATE)/flat.rms(RATE,2*RATE))-v;
                check(gain>last+2 && gain<=-v*.2+.01 && quiet.facts.getInt("clippedSamples")==0,"bass "+gain);
                last=gain;log.append(String.format(Locale.ROOT,"30 Hz at %d dB, extra +%.3f dB.\n",v,gain));
            }
            Clip safe=new Clip(audio,f,on("loudness").put("volumeDb",-10).put("eqPreampDb",18));
            check(safe.facts.getDouble("loudTrim")<-8 && safe.facts.getInt("clippedSamples")==0,"gain headroom");
            Clip tonal=new Clip(audio,f,new JSONObject().put("cleanup",1));
            check(tonal.facts.isNull("cleanupFloor") && tonal.facts.getLong("cleanupRejected")>0 &&
                Math.abs(db(tonal.rms(RATE,2*RATE)/flat.rms(RATE,2*RATE)))<.01,"music misclassified "+tonal.facts);
            java.util.Random random=new java.util.Random(741);
            wave(f,5*RATE,(i,ch)-> i<RATE?.1*Math.sin(2*Math.PI*i*980/RATE):random.nextGaussian()*.0001);
            double rms=new Clip(audio,f,off).rms(4*RATE,5*RATE-1000);
            for(int mode:new int[]{1,2}){
                Clip denoise=new Clip(audio,f,new JSONObject().put("cleanup",mode).put("noiseFloor",-78).put("noiseStrength",1));
                double delta=db(denoise.rms(4*RATE,5*RATE-1000)/rms);
                check(delta<-.05 && (mode==2 || denoise.facts.getDouble("cleanupMaxDb")<=1.001 &&
                        Math.abs(denoise.facts.optDouble("cleanupFloor")+80)<3),"noise "+delta+" "+denoise.facts);
                log.append(String.format(Locale.ROOT,"cleanup %d, actual %.3f dB, floor %s.\n",mode,delta,denoise.facts.opt("cleanupFloor")));
            }
            wave(f,33,(i,ch)->ch==0 ? (i==0?.5:i==32?.25:0) : (i==2?-.5:0));
            JSONObject ir=HeadphoneIr.read(c,Uri.fromFile(f));
            irId=ir.getString("id");
            StudioBank.load(p,0).withPcm(1,"",new JSONObject().put("headphoneIr",ir)).save(p,0);
            StudioBank.load(p,1).withPcm(1,"",off).save(p,1);
            wave(f,4800,(i,ch)->i==4799?.5:0);
            for(int group:new int[]{0,1,0}){
                Clip result=new Clip(audio,f,StudioBank.load(p,group).effects);
                if(group==1) check(Arrays.equals(result.data.array(),Files.readAllBytes(f.toPath())),"IR disable");
                else check(Math.abs(result.at(4799,0)-.25)<1e-6 && Math.abs(result.at(4831,0)-.125)<1e-6 &&
                        Math.abs(result.at(4801,1)+.25)<1e-6 && Math.abs(result.at(4799,1))<1e-6,"IR "+result.facts);
            }
            log.append("A/B/A stereo IR, signed taps, end tail, bypass pass.");
            return "PASS "+log;
        } finally {
            Files.deleteIfExists(f.toPath());p.edit().clear().commit();
            if(irId!=null)Files.deleteIfExists(new File(c.getDir("headphone",0),irId+".wav").toPath());
        }
    }
}
