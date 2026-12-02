package org.rlplayer.android;

import android.app.Instrumentation;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.widget.TextView;
import java.text.Normalizer;

final class ReadingChecks {
    static void check(boolean ok,String reason){if(!ok)throw new AssertionError(reason);}
    static String run(Instrumentation t) throws Exception {
        var c=t.getTargetContext();
        check(c.getPackageName().endsWith(".qa"),"QA only");
        String han="天空",jp="私は音楽が好きです";
        var lrc=LocalLyrics.parse("[00:01.00]"+jp+"\n[00:02.23]"+han);
        String kana=LyricReading.convert(lrc,2).get(jp);
        check(kana.contains("おんがく") && kana.contains("すき"),kana);
        String latin=LyricReading.convert(lrc,3).get(jp);
        check(latin.contains(" wa ")&&latin.contains("ongaku")&&latin.contains("suki"),latin);
        String phonetic=LyricReading.converter(1).apply(han);
        check(Normalizer.normalize(phonetic,Normalizer.Form.NFD).replaceAll("[^a-z]","").equals("tiankong"),phonetic);
        check("音乐".equals(LyricReading.converter(4).apply("音樂")) && "音樂".equals(LyricReading.converter(5).apply("音乐")),"scripts");
        check(lrc.lines.get(0).text.equals(jp)&&lrc.lines.get(1).timeMs==2230,"original or timeline");
        LyricReading.set(c,"test-reading",2);
        check(LyricReading.mode(c,"test-reading")==2,"preference");
        LyricReading.set(c,"test-reading",0);
        check(LyricReading.mode(c,"test-reading")==0,"reset");
        t.runOnMainSync(()->{
            var view=new TextView(c);
            var word=new LocalLyrics.Word(1000,1250,2,4);
            LyricsFollow.text(view,lrc.lines.get(0),word,0xff505050);
            LyricReading.append(view,jp,kana);
            Spanned sp=(Spanned)view.getText();
            var marked=sp.getSpans(0,sp.length(),ForegroundColorSpan.class);
            check(marked.length==1 && sp.getSpanStart(marked[0])==2 && sp.getSpanEnd(marked[0])==4,"highlight");
            LyricsFollow.text(view,lrc.lines.get(0),null,0);
            check(jp.contentEquals(view.getText()),"restore");
        });
        return "PASS "+phonetic+" | "+kana+" | "+latin+" | simplified/traditional, original and timing, karaoke span, restore";
    }
}
