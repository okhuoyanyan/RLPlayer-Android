package org.rlplayer.android;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class OutputPolicy {
    static final int[] rates={44100,48000,88200,96000,176400,192000,352800,384000};
    static String digest(String s){
        try{return new java.math.BigInteger(1,java.security.MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(StandardCharsets.UTF_8))).toString(16);}
        catch(Exception impossible){throw new IllegalStateException(impossible);}
    }
    static String key(AudioDeviceInfo d){
        String addr=Build.VERSION.SDK_INT>=28?d.getAddress():"";
        if(addr.isEmpty()&&d.getType()!=AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)addr="id/"+d.getId();
        return "audio:"+digest(d.getType()+"/"+addr+"/"+d.getProductName());
    }
    static AudioDeviceInfo find(AudioManager manager,String key){
        AudioDeviceInfo selected=null;
        for(var d:manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)){
            if(!key(d).equals(key))continue;
            if(selected!=null)return null;
            selected=d;
        }
        return selected;
    }
    static int target(JSONObject e,int source){
        if(e==null||source<=0)return 0;
        int rate=e.optInt("clockRate");
        if(rate==-1){
            if(source%44100==0)rate=source/44100*48000;
            else if(source%48000==0)rate=source/48000*44100;
        }
        return rate==0||Arrays.binarySearch(rates,rate)>=0?rate:-1;
    }
    static boolean needsPcm(JSONObject e){
        return e.has("boundRoute")||e.has("channelDb")||e.has("bufferMs")||e.has("fadeMs")||e.has("stereoOnly");
    }
    static boolean stereo(Context context,JSONObject e,int channels,boolean exclusive){
        if(channels<=2)return false;
        if(exclusive||e.optBoolean("stereoOnly")||StudioBank.requiresDsp(e)||context==null)return true;
        AudioManager manager=context.getSystemService(AudioManager.class);
        if(manager==null)return true;
        String k=e.optString("boundRoute");
        AudioDeviceInfo route=find(manager,k);
        if(k.isEmpty()&&Build.VERSION.SDK_INT>=33){
            var routes=manager.getAudioDevicesForAttributes(PlaybackService.ATTRIBUTES);
            if(routes.size()==1)route=routes.get(0);
        }
        if(route==null||route.getType()==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)return true;
        return Arrays.stream(route.getChannelCounts()).noneMatch(n->n==channels);
    }
    final int buffer,fade;
    final double[] gains=new double[8];
    final boolean trim;
    OutputPolicy(JSONObject e){
        buffer=Math.max(0,Math.min(500,e.optInt("bufferMs")));
        fade=Math.max(0,Math.min(500,e.optInt("fadeMs")));
        JSONArray db=e.optJSONArray("channelDb");
        boolean changed=false;
        for(int i=0;i<8;i++){
            double v=db==null?0:db.optDouble(i,0);
            if(!Double.isFinite(v)||v>0||v<-30)throw new IllegalArgumentException("声道衰减限 −30 至 0 dB");
            gains[i]=Math.pow(10,v/20);
            changed|=v!=0;
        }
        trim=changed;
    }
    void apply(byte[] data,int frames,PcmTrackOutput.Wave w,long start){
        if(!trim&&fade==0)return;
        int width=w.bits/8;
        double ramp=w.rate*(fade/1000.0);
        for(int i=0,offset=0;i<frames;i++){
            double level=ramp==0?1:Math.max(0,Math.min(1,Math.min(start+i,w.frames-1-start-i)/ramp));
            for(int ch=0;ch<w.channels;ch++,offset+=width){
                int slot=w.channels==4&&ch>=2?ch+2:ch;
                double gain=level*gains[slot];
                if(gain==1)continue;
                int x=data[offset+width-1];
                for(int k=width-2;k>=0;k--)x=(x<<8)|(data[offset+k]&255);
                x=w.floating?Float.floatToIntBits((float)(Float.intBitsToFloat(x)*gain)):(int)Math.round(x*gain);
                for(int k=0;k<width;k++)data[offset+k]=(byte)(x>>(8*k));
            }
        }
    }
}
