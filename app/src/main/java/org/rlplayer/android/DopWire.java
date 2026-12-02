package org.rlplayer.android;

import android.hardware.usb.UsbDevice;
import java.util.Locale;
import java.io.IOException;

/** A PCM endpoint alone says nothing about DoP support. Require a documented
 * receiver plus explicit arming for this attachment. See RME ADI-2 DAC §14. */
final class DopWire {
    static boolean known(String manufacturer,String product){
        if(manufacturer==null||product==null)return false;
        String make=manufacturer.trim().toUpperCase(Locale.ROOT);
        String model=product.trim().toUpperCase(Locale.ROOT);
        return (make.equals("RME")||make.equals("RME AUDIO")||make.equals("AUDIO AG"))
                &&model.matches("(RME )?ADI-2 DAC( FS)?");
    }
    static boolean known(UsbDevice d){
        return d!=null&&known(d.getManufacturerName(),d.getProductName());
    }
    static boolean rate(int rate){
        return rate==2822400||rate==3072000||rate==5644800||rate==6144000||rate==11289600||rate==12288000;
    }
    // One 32-bit stereo word becomes two 16-bit stereo DoP payloads.
    // LSB of a 32-bit little-endian container is padding, earliest bit is MSB.
    static int pack(byte[] src,int bytes,byte[] dst,int bits)throws IOException{
        if((bits!=24&&bits!=32)||bytes<0||bytes%8!=0||bytes>src.length
                ||(long)bytes*(bits/8)/2>dst.length)throw new IOException("DoP 格式或帧长度错误");
        int q=0;
        for(int i=0;i<bytes;i+=8)
            for(int half=0;half<2;half++)for(int ch=0;ch<2;ch++){
                int p=i+ch*4+half*2;
                if(bits==32)dst[q++]=0;
                dst[q++]=src[p+1];dst[q++]=src[p];dst[q++]=(byte)(half==0?0x05:0xfa);
            }
        return q;
    }
}
