package org.rlplayer.android;

import android.content.Context;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import java.io.IOException;
import java.util.*;
import org.json.JSONObject;
import static org.rlplayer.android.CodecChecks.check;

final class DacWireChecks {
    static String run(Context c,String mode,String duration)throws Exception{
        check(c.getPackageName().endsWith(".qa"),"QA only");
        check("ZiSan UAC2".equals(UsbExclusive.cleanDisplayName(" ZiSan UAC2\0Ē", "USB")), "USB name NUL");
        check("解码器 DAC".equals(UsbExclusive.cleanDisplayName("\u3000解码器 \u001bDAC\u00a0", "USB")),
                "USB name controls and whitespace");
        check("USB".equals(UsbExclusive.cleanDisplayName(null, "USB"))
                && "USB".equals(UsbExclusive.cleanDisplayName(" \u0007\0乱码", "USB")), "USB name fallback");
        check(DopWire.known("RME","ADI-2 DAC FS")&&!DopWire.known("Generic","ADI-2 DAC FS")
                &&!DopWire.known(null,null)&&!DopWire.rate(49152000),"unknown receiver or rate");
        byte[] src=new byte[80000];
        new Random(12).nextBytes(src);
        for(int width:new int[]{3,4}){
            byte[] out=new byte[width*40000];
            check(DopWire.pack(src,src.length,out,width*8)==out.length,"capacity");
            for(int i=0;i<20000;i++)for(int ch=0;ch<2;ch++){
                int end=(i*2+ch+1)*width,first=i/2*8+ch*4+(i%2)*2;
                check((out[end-1]&255)==(i%2==0?5:250)&&out[end-2]==src[first]
                        &&out[end-3]==src[first+1]&&(width==3||out[end-4]==0),"DoP payload");
            }
        }
        try{DopWire.pack(src,7,new byte[16],32);throw new AssertionError();}
        catch(IOException expected){}
        if("pack".equals(mode))return "PASS 20,000 stereo DoP frames, 24/32 bit markers and payload, invalid receiver and length rejected";
        UsbManager m=c.getSystemService(UsbManager.class);
        var devices=UsbExclusive.devices(m);
        check(devices.size()==1,"expected one external DAC");
        var d=devices.get(0);
        check(m.hasPermission(d),"USB access needed");
        TreeSet<Integer> rates=new TreeSet<>(),channels=new TreeSet<>();
        for(var f:UsbExclusive.formats(m,d)){rates.add(f.rate);channels.add(f.channels);}
        String info="USB "+UsbExclusive.describe(d)+" PCM "+rates+" channels "+channels+" native "
                +UsbExclusive.nativeDsdFeedback(d)+" DoP eligible "+DopWire.known(d);
        if("describe".equals(mode))return info;
        if("policy".equals(mode)){
            var target=new UsbPlaybackTarget(m,d);
            StringBuilder report=new StringBuilder("PASS safe selection ");
            for(int hz:new int[]{1536000,1411200}){
                int[] selected=target.choose(hz,2,32,hz/32,0);
                check(selected[0]==hz/2&&selected.length==4&&selected[2]==hz,"policy "+Arrays.toString(selected));
                report.append(Arrays.toString(selected));
            }
            check(!new UsbPlaybackTarget(m,d,true).dsdRate(2822400),"DoP unexpectedly allowed");
            return report+" unknown DoP rejected";
        }
        boolean dsd=mode.startsWith("dsd");
        int clock=Integer.parseInt(mode.substring(3));
        int transport=dsd?clock/32:clock;
        int seconds=duration==null?(mode.startsWith("lab")?10:5):Integer.parseInt(duration);
        check(seconds>=1&&seconds<=120,"USB test duration must be 1 to 120 seconds");
        byte[] chunk=new byte[8*32768];
        if(dsd)Arrays.fill(chunk,(byte)0x69);
        int total=Math.multiplyExact(seconds,transport);
        long start=SystemClock.elapsedRealtime();
        JSONObject facts;
        if(mode.startsWith("lab")){
            // Instrumentation only, exact test hardware, ZERO PCM only. This
            // verifies transport clocks, never the analog sound or app policy.
            check(ZiSanPcmPolicy.highestRate(clock),"lab clock");
            var f=UsbExclusive.formats(m,d).stream().filter(x->x.rate==clock&&x.bits==32
                    &&x.channels==2&&x.knownZiSanFirmware&&x.blockedPcm()).findFirst().orElseThrow();
            var connection=m.openDevice(d);
            try{
                long h=UsbExclusiveNative.open(connection.getFileDescriptor(),f.endpointDescription(true),clock);
                try{
                    byte[] zero=new byte[8*transport/20];
                    for(int n=0;n<seconds*20;n++)UsbExclusiveNative.write(h,zero,0,zero.length);
                    UsbExclusiveNative.finish(h);
                    facts=new JSONObject(UsbExclusiveNative.stats(h));
                }finally{UsbExclusiveNative.close(h);}
            }finally{connection.close();}
        }else try(var session=dsd?UsbExclusive.openNativeDsd(m,d,clock):UsbExclusive.open(m,d,clock,2,32)){
            for(int sent=0;sent<total;sent+=chunk.length/8)
                session.write(chunk,0,Math.min(chunk.length,(total-sent)*8));
            session.finish();
            facts=new JSONObject(session.stats());
        }
        check(facts.getBoolean("clockVerified")&&facts.getInt("clockRate")==transport
                &&facts.getLong("completedFrames")==total&&facts.getLong("submittedFrames")==total
                &&facts.getLong("errors")==0&&facts.getInt("dsdRate")==(dsd?clock:0)
                &&facts.getInt("feedbackPackets")>0,"transport discrepancy "+facts);
        return "PASS "+mode+" idle data, elapsed "+(SystemClock.elapsedRealtime()-start)+" ms\n"+facts;
    }
}
