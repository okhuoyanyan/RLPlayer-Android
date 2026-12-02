package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Intent;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import java.io.File;
import java.util.List;
import org.json.JSONObject;
import static org.rlplayer.android.CodecChecks.check;

final class DacBankChecks {
    static String run(Instrumentation t)throws Exception{
        var c=t.getTargetContext();
        check(c.getPackageName().endsWith(".qa"),"QA only");
        var manager=c.getSystemService(UsbManager.class);
        var devices=UsbExclusive.devices(manager);
        check(devices.size()==1&&manager.hasPermission(devices.get(0)),"DAC missing");
        var dac=devices.get(0);
        check(UsbExclusive.formats(manager,dac).stream().anyMatch(f->f.knownZiSanFirmware),
                "Test requires the supported two-channel laboratory DAC");
        var host=(MainActivity)t.startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        File f=File.createTempFile("silence-dac-",".wav",c.getCacheDir());
        try{
            TuningChecks.wave(f,48000*6,(i,ch)->0);
            var p=host.outputService();
            var track=new MusicLibrary.Track("boundusb",Uri.fromFile(f),"Silent","","Test",6000,48000,32,"audio/wav",null);
            t.runOnMainSync(()->{p.clearQueue();p.setProcessing("",1,new JSONObject());p.setUsbExclusive(dac);});
            var options=new JSONObject().put("boundRoute",p.selectedUsbKey()).put("channelDb",new org.json.JSONArray().put(-3).put(-5));
            check(!options.optString("boundRoute").isEmpty(),"binding lost");
            t.runOnMainSync(()->p.setQueue(List.of(track),0,"",1,options));
            LiveCloudChecks.started(t,p,0);
            var s=LiveCloudChecks.state(t,p).processingFacts;
            check(s.usbExclusive&&s.usbRate==48000&&s.usbModifiedPcmFrames>0&&s.pcmEffectsChanged,"USB trim");
            t.runOnMainSync(()->p.setQueue(List.of(track),0,"poly-sinc-short-lp",32,options));
            LiveCloudChecks.started(t,p,0);
            s=LiveCloudChecks.state(t,p).processingFacts;
            check(s.usbExclusive&&s.requestedUsbPcmRate==1536000&&s.usbRate==768000,"USB target "+s.requestedUsbPcmRate+" output "+s.usbRate);
            t.runOnMainSync(()->p.seekTo(2500));
            LiveCloudChecks.started(t,p,2500);
            t.runOnMainSync(()->p.setUsbExclusive(null));
            var stopped=LiveCloudChecks.state(t,p);
            check(!stopped.playing&&!stopped.preparing&&!stopped.error.isEmpty(),"losing USB selection did not block");
            return "PASS real USB bank, stereo trim, 48000 Hz, requested 1536000 -> actual 768000, 2500 ms seek, lost USB selection blocked";
        }finally{
            t.runOnMainSync(()->{if(host.outputService()!=null){host.outputService().clearQueue();host.outputService().setUsbExclusive(null);}host.finish();});
            f.delete();
        }
    }
}
