package org.rlplayer.android;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class ZiSanPcmPolicyContract {
    public static void main(String[] args) throws Exception {
        byte[] exact = Files.readAllBytes(Path.of(args[0]));
        boolean supportsHighest24 = Boolean.parseBoolean(args[1]);
        check(ZiSanPcmPolicy.matches(0x152a,0x8807,exact),"known hardware fingerprint");
        check(!ZiSanPcmPolicy.matches(0x152b,0x8807,exact),"unrelated vendor is unaffected");
        check(!ZiSanPcmPolicy.matches(0x152a,0x8806,exact),"unrelated product is unaffected");
        byte[] revision = exact.clone();
        revision[12] ^= 1;
        check(!ZiSanPcmPolicy.matches(0x152a,0x8807,revision),"other 019x firmware is unaffected");
        byte[] variant = exact.clone();
        variant[210] ^= 1;
        check(!ZiSanPcmPolicy.matches(0x152a,0x8807,variant),"changed descriptor layout is unaffected");
        check(!ZiSanPcmPolicy.matches(0x152a,0x8807,null),"unknown descriptor is unaffected");
        for (int highest : new int[]{1411200,1536000}) {
            int ordinary=highest/2;
            check(ZiSanPcmPolicy.blocksNativePcm(true,highest,false,1),"known top PCM32 is blocked at open");
            check(ZiSanPcmPolicy.blocksNativePcm(true,highest,false,2)!=supportsHighest24,
                    "the selected top PCM24 policy applies to all opens");
            check(ZiSanPcmPolicy.blocksNativePcm(true,highest,false,3),
                    "unverified top PCM16 alt3 cannot open: original PCM16 may only pad into admitted alt2");
            check(!ZiSanPcmPolicy.blocksNativePcm(true,ordinary,false,3),
                    "ordinary original PCM16 bypass remains available");
            check(!ZiSanPcmPolicy.blocksNativePcm(false,highest,false,1),"the same PCM32 request on other DACs is unchanged");
            check(!ZiSanPcmPolicy.blocksNativePcm(true,highest,true,4),"DSD with coincident word rate proceeds");
            check(!ZiSanPcmPolicy.blocksNativePcm(true,ordinary,false,1),"lower PCM32 remains available");
            check(ZiSanPcmPolicy.allowedForStudio(true,highest,highest,24,2)==supportsHighest24,
                    "Studio matches the explicitly verified top-24 mode");
            check(!ZiSanPcmPolicy.allowedForStudio(true,highest,highest,16,3),
                    "Studio does not silently select the top 16-bit alternate");
            check(!ZiSanPcmPolicy.allowedForStudio(true,highest,highest*3/4,32,1)
                    && ZiSanPcmPolicy.allowedForStudio(true,highest,ordinary,32,1),
                    "Studio can use the same-family half-rate rather than a different top alternate");
            check(Arrays.equals(ZiSanPcmPolicy.studioOutput(ordinary,32,highest,32,true),
                    new int[]{ordinary,32,highest,32}),"preserve independently requested and applied rate");
            check(Arrays.equals(ZiSanPcmPolicy.studioOutput(highest,24,highest,32,true),
                    new int[]{highest,24,highest,32}),"preserve independently requested and applied bit depths");
            int[] widened=ZiSanPcmPolicy.originalPcmOutput(highest,24,16,true);
            check(ZiSanPcmPolicy.hasPcmRequest(widened) && !ZiSanPcmPolicy.hasAdjustedStudioOutput(widened)
                    && ZiSanPcmPolicy.requestedBits(widened)==16 && ZiSanPcmPolicy.requestedRate(widened)==highest,
                    "Bit-perfect pad/display is separate from Studio requantization");
            check(Arrays.equals(ZiSanPcmPolicy.originalPcmOutput(ordinary,16,16,true),new int[]{ordinary,16}),
                    "ordinary Bit-perfect negotiation returns its original source width");
            check(ZiSanPcmPolicy.requestedBits(new int[]{highest,24,highest,32})==32,
                    "renderer and signal chain use the right requested-bit field");
        }
    }
    private static void check(boolean condition,String title) {
        if (!condition) throw new AssertionError(title);
        System.out.println("PASS "+title);
    }
}
