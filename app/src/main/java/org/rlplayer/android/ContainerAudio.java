package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

final class ContainerAudio {
    static boolean supports(String name,String mime) {
        String lower=name.toLowerCase(Locale.ROOT);
        return lower.matches(".*\\.(ape|wv|tta|alac|aiff|aif|wma|mka|caf|mlp|thd)$")
                || mime.matches("audio/(x-)?(ape|wavpack|wv|tta|alac|aiff|ms-wma|wma|caf|mlp|truehd)");
    }
    static boolean supports(MusicLibrary.Track track){return supports(track.sourceName,track.mimeType);}
    static boolean cue(MusicLibrary.Track track) {
        return supports(track)||track.sourceName.toLowerCase(Locale.ROOT).endsWith(".m4a");
    }

    static JSONObject inspect(Context c,Uri uri,File out,int limit)throws IOException{
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("解码已取消");
        if(out!=null){
            String base=c.getCacheDir().getCanonicalPath()+File.separator;
            if(!out.getCanonicalPath().startsWith(base)||out.length()!=0)throw new IOException("解码需要专用空白缓存");
        }
        try(var in=c.getContentResolver().openFileDescriptor(uri,"r");
            var sink=out==null?null:ParcelFileDescriptor.open(out,ParcelFileDescriptor.MODE_CREATE|ParcelFileDescriptor.MODE_READ_WRITE)){
            if(in==null)throw new IOException("无法读取音源");
            return new JSONObject(new String(NativeDsp.containerAudio(in.getFd(),sink==null?-1:sink.getFd(),limit),
                    StandardCharsets.UTF_8));
        }catch(JSONException e){throw new IOException("无法识别封装资料",e);}
    }

    static PlatformPcmDecoder.Decoded decode(Context c,Uri uri,File out,int limit)throws IOException{
        var facts=inspect(c,uri,out,limit);
        int bits=facts.optInt("bits");
        return new PlatformPcmDecoder.Decoded(facts.optInt("rate"),facts.optInt("channels"),bits,
                facts.optBoolean("float")?"float32":"PCM"+bits,"ape".equals(facts.optString("codec"))?"Monkey’s Audio":"FFmpeg "+facts.optString("codec"));
    }

    static LocalAudio.PcmSource format(Context c,Uri uri){
        try{
            var f=inspect(c,uri,null,0);
            return new LocalAudio.PcmSource(f.optInt("rate"),f.optInt("channels"),f.optInt("bits"),f.optLong("frames"));
        }catch(IOException e){return null;}
    }
}
