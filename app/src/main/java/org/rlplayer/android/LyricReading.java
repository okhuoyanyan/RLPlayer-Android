package org.rlplayer.android;

import android.content.Context;
import android.os.Build;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.widget.TextView;
import com.atilika.kuromoji.ipadic.Tokenizer;
import java.lang.ref.SoftReference;
import java.util.HashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

final class LyricReading {
    static final String[] LABELS={"仅原文","读音（拉丁字母）","日语假名","日语罗马音","简体字","繁体字"};
    private static SoftReference<Tokenizer> cached = new SoftReference<>(null);

    static int mode(Context c,String id) {
        int value=c.getSharedPreferences("lyric-reading",0).getInt(id,0);
        return value<0||value>=LABELS.length?0:value;
    }
    static void set(Context c,String id,int mode) {
        var e=c.getSharedPreferences("lyric-reading",0).edit();
        if(mode==0)e.remove(id);else e.putInt(id,mode);
        e.apply();
    }
    private static synchronized Tokenizer tokenizer() {
        Tokenizer t=cached.get();
        if(t==null){t=new Tokenizer();cached=new SoftReference<>(t);}
        return t;
    }
    private static String kana(Tokenizer dictionary,String line, boolean pronunciation) {
        StringBuilder result=new StringBuilder();
        for(var token:dictionary.tokenize(line)){
            String surface=token.getSurface();
            String reading=pronunciation?token.getPronunciation():token.getReading();
            if(pronunciation && result.length()>0 && !surface.trim().isEmpty()
                    && Character.isLetterOrDigit(surface.codePointAt(0))
                    && Character.isLetterOrDigit(result.codePointBefore(result.length())))result.append(' ');
            String text=reading==null||reading.isEmpty()||reading.equals("*")?surface:reading;
            for(int j=0;j<text.length();j++){
                char ch=text.charAt(j);
                result.append(ch>=0x30a1&&ch<=0x30f6?(char)(ch-0x60):ch);
            }
        }
        return result.toString();
    }
    static UnaryOperator<String> converter(int mode) {
        if(mode==0)return s->s;
        if(mode==2){
            Tokenizer dictionary=tokenizer();
            return s->kana(dictionary,s,false);
        }
        if(Build.VERSION.SDK_INT<29)throw new IllegalStateException("此转换需要 Android 10 或更新版本");
        var transform=android.icu.text.Transliterator.getInstance(switch(mode){
            case 1 -> "Any-Latin";
            case 3 -> "Hiragana-Latin";
            case 4 -> "Traditional-Simplified";
            case 5 -> "Simplified-Traditional";
            default -> throw new IllegalArgumentException("未知文字模式");
        });
        if(mode==3){
            Tokenizer dictionary=tokenizer();
            return s->transform.transliterate(kana(dictionary,s,true));
        }
        return transform::transliterate;
    }
    static Map<String,String> convert(LocalLyrics lyrics,int mode) throws InterruptedException {
        var transform=converter(mode);
        Map<String,String> result=new HashMap<>();
        for(var line:lyrics.lines){
            if(Thread.currentThread().isInterrupted())throw new InterruptedException();
            String text=line.text;
            if(text.length()>2048)throw new IllegalArgumentException("歌词单行过长");
            if(!result.containsKey(text))result.put(text,transform.apply(text));
        }
        return result;
    }
    static void append(TextView view,String base,String reading){
        if(reading==null||reading.isEmpty()||reading.equals(base))return;
        // Preserve karaoke spans and the original word offsets.
        var both=new SpannableStringBuilder(view.getText());
        both.append("\n").append(reading);
        both.setSpan(new RelativeSizeSpan(.76f),base.length()+1,both.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        view.setText(both);
    }
}
