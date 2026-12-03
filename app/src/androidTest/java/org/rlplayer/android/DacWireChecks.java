package org.rlplayer.android;

import android.content.Context;
import android.hardware.usb.UsbDevice;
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
        checkDopConnection();
        checkDopPacking();
        if("pack".equals(mode))return "PASS DoP carrier and connection checks, 20,000 stereo frames with exact 24/32-bit payload";
        UsbManager m=c.getSystemService(UsbManager.class);
        var devices=UsbExclusive.devices(m);
        check(devices.size()==1,"expected one external DAC");
        var d=devices.get(0);
        check(m.hasPermission(d),"USB access needed");
        var target=new UsbPlaybackTarget(m,d);
        check(!target.dop,"a USB device must default to no DoP authorization");
        TreeSet<Integer> rates=new TreeSet<>(),channels=new TreeSet<>();
        for(var f:UsbExclusive.formats(m,d)){rates.add(f.rate);channels.add(f.channels);}
        String info="USB "+UsbExclusive.describe(d)+" PCM "+rates+" channels "+channels+" native "
                +UsbExclusive.nativeDsdFeedback(d);
        if("describe".equals(mode))return info;
        if("policy".equals(mode)){
            StringBuilder report=new StringBuilder("PASS safe selection ");
            for(int hz:new int[]{1536000,1411200}){
                int[] selected=target.choose(hz,2,32,hz/32,0);
                check(selected[0]==hz/2&&selected.length==4&&selected[2]==hz,"policy "+Arrays.toString(selected));
                report.append(Arrays.toString(selected));
            }
            return report+" DoP not armed";
        }
        return measure(m,d,mode,duration);
    }

    private static void checkDopConnection() {
        for(int base:new int[]{44100,48000})for(int multiple:new int[]{64,128,256,512,1024}){
            int raw=base*multiple, carrier=raw/16;
            check(DopWire.rate(raw)&&!DopWire.rate(raw-1)&&!DopWire.rate(raw+1),"exact DoP rate "+raw);
            check(DopWire.supportsCarrier(carrier,2,24,true,false)
                    && DopWire.supportsCarrier(carrier,2,32,true,false),"verified stereo carrier "+carrier);
        }
        for(int raw:new int[]{0,-2822400,44100*32,48000*96,44100*2048,Integer.MAX_VALUE})
            check(!DopWire.rate(raw),"invalid DoP multiplier "+raw);
        check(!DopWire.supportsCarrier(176401,2,24,true,false)
                && !DopWire.supportsCarrier(176400,4,24,true,false)
                && !DopWire.supportsCarrier(176400,2,16,true,false)
                && !DopWire.supportsCarrier(176400,2,24,false,false)
                && !DopWire.supportsCarrier(176400,2,24,true,true),"invalid or blocked DoP carrier");

        Set<Integer> reported=new LinkedHashSet<>(Arrays.asList(3072000,176400,384000,192000,48000,176401));
        check(DopWire.levels(reported).equals(Arrays.asList(64,128,1024)),"sorted unique DoP levels");
        var armed=new DopWire.Connection("/dev/bus/usb/001/005",5,0x1234,0x5678,reported,128);
        check(armed.matches("/dev/bus/usb/001/005",5,0x1234,0x5678)
                && !armed.matches((UsbDevice)null)
                && !armed.matches(null,5,0x1234,0x5678)
                && !armed.matches("/dev/bus/usb/001/006",5,0x1234,0x5678)
                && !armed.matches("/dev/bus/usb/001/005",6,0x1234,0x5678)
                && !armed.matches("/dev/bus/usb/001/005",5,0x4321,0x5678)
                && !armed.matches("/dev/bus/usb/001/005",5,0x1234,0x8765),
                "DoP authorization must match only the selected USB connection");
        check(armed.allows(2822400)&&armed.allows(3072000)&&armed.allows(6144000)
                && !armed.allows(5644800)&&!armed.allows(49152000)&&!armed.allows(2822401),
                "DoP authorization must honor exact family, rate and selected limit");
        reported.clear();
        reported.add(352800);
        check(armed.allows(2822400)&&armed.allows(6144000)&&!armed.allows(5644800),
                "changes to original carrier set changed an active authorization");

        for(int invalid:new int[]{0,32,96,2048}){
            try{
                new DopWire.Connection("test",5,0x1234,0x5678,Collections.singleton(176400),invalid);
                throw new AssertionError("accepted invalid DoP upper limit "+invalid);
            }catch(IllegalArgumentException expected){}
        }
        for(Set<Integer> invalid:Arrays.asList(Collections.<Integer>emptySet(),Collections.singleton(176401))){
            try{
                new DopWire.Connection("test",5,0x1234,0x5678,invalid,64);
                throw new AssertionError("accepted connection without a legal carrier");
            }catch(IllegalArgumentException expected){}
        }
    }

    private static void checkDopPacking() throws IOException {
        byte[] word={1,2,3,4,5,6,7,8};
        byte[] packed24=new byte[12],packed32=new byte[16];
        check(DopWire.pack(word,8,packed24,24)==12 && Arrays.equals(packed24,
                new byte[]{2,1,5,6,5,5,4,3,(byte)0xfa,8,7,(byte)0xfa}),"exact 24-bit DoP bytes");
        check(DopWire.pack(word,8,packed32,32)==16 && Arrays.equals(packed32,
                new byte[]{0,2,1,5,0,6,5,5,0,4,3,(byte)0xfa,0,8,7,(byte)0xfa}),"exact 32-bit DoP bytes");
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
        try{DopWire.pack(word,8,new byte[15],32);throw new AssertionError();}
        catch(IOException expected){}
    }

    private static String measure(UsbManager m,UsbDevice d,String mode,String duration)throws Exception{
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
