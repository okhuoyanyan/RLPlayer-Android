package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class MetadataSources {
    static final String QQ=MetadataQqLyrics.SOURCE, NET=MetadataChina.SOURCE, LRC=MetadataProvider.LRCLIB,
            APPLE=MetadataProvider.APPLE, MB=MetadataProvider.CAA, WIKI="维基资料", OTHER="发行方与其他图片", DISC="Discogs";
    private static final List<String> ALL=List.of(QQ,NET,LRC,APPLE,MB,WIKI,OTHER,DISC);
    private final Context app;
    private final SharedPreferences prefs;
    MetadataSources(Context context) {
        app=context.getApplicationContext();prefs=app.getSharedPreferences("metadata-sources",0);
    }
    static String category(String host) {
        String h=host.toLowerCase(Locale.ROOT);
        if(h.endsWith(".qq.com")||h.endsWith(".gtimg.cn"))return QQ;
        if(h.equals("music.163.com")||h.endsWith(".music.163.com")||MetadataChina.imageHost(h))return NET;
        if(h.equals("lrclib.net"))return LRC;
        if(h.endsWith(".apple.com")||h.endsWith(".mzstatic.com"))return APPLE;
        if(h.equals("musicbrainz.org")||h.equals("coverartarchive.org")||h.equals("archive.org")||h.endsWith(".archive.org"))return MB;
        if(h.endsWith(".wikimedia.org")||h.endsWith(".wikidata.org")||h.endsWith(".wikipedia.org"))return WIKI;
        if(h.equals("api.discogs.com"))return DISC;
        return OTHER;
    }
    void check(String link) throws IOException {
        if(!enabled(category(new URL(link).getHost())))throw new IOException("此资料源已关闭");
    }
    boolean enabled(String id){return !prefs.getBoolean("offline",false)&&prefs.getBoolean(id,!id.equals(DISC));}
    int rank(String id){return prefs.getInt("rank."+id,ALL.size());}
    List<String> ordered(String... defaults) {
        List<String> used=new ArrayList<>();
        for(String id:defaults)if(enabled(id))used.add(id);
        used.sort(Comparator.comparingInt(this::rank));
        return used;
    }
    void first(String id){
        var list=new ArrayList<>(ALL);list.sort(Comparator.comparingInt(this::rank));list.remove(id);list.add(0,id);
        var e=prefs.edit().putBoolean(id,true);
        for(int i=0;i<list.size();i++)e.putInt("rank."+list.get(i),i);
        e.apply();
    }
    String discogs() throws Exception {return enabled(DISC)?MetadataVault.read(app,"discogs"):"";}
    MetadataProvider.Transport guard(MetadataProvider.Transport delegate){
        return new MetadataProvider.Transport(){
            public byte[] read(String link,int max)throws Exception{check(link);return delegate.read(link,max);}
            public byte[] post(String link,byte[] body,int max)throws Exception{check(link);return delegate.post(link,body,max);}
        };
    }

    void show(MainActivity host) {
        var pane=new PlayerSheet(host,"在线资料来源");
        boolean offline=prefs.getBoolean("offline",false);
        pane.option("仅用本机资料",offline?"已开启 · 在线查询已暂停":"关闭 · 已缓存的资料始终保留",offline,()->{
            prefs.edit().putBoolean("offline",!offline).apply();show(host);
        });
        pane.body.addView(host.ui().label("顺序用于新查找的歌词、封面与发行资料。优先使用同步歌词和可靠的匹配。关闭来源会停止新查询。",13,host.ui().muted,false));
        var order=new ArrayList<>(ALL);order.sort(Comparator.comparingInt(this::rank));
        for(String id:order){
            boolean on=prefs.getBoolean(id,!id.equals(DISC));
            pane.option(id,(on?"启用":"停用")+(rank(id)==ALL.size()?" · 自动顺序":" · 第 "+(rank(id)+1)+" 位"),enabled(id),
                ()->host.dialog().setTitle(id).setItems(new String[]{on?"停用":"启用","启用并排到第一"},(d,index)->{
                    if(index==0)prefs.edit().putBoolean(id,!on).apply();else first(id);
                    show(host);
                }).setNegativeButton("返回",(d,i)->show(host)).show());
        }
        pane.option("恢复自动顺序","保留各来源的开关",false,()->{
            var e=prefs.edit();for(String id:ALL)e.remove("rank."+id);e.apply();show(host);
        });
        pane.option("Discogs 个人令牌","可选 · 仅用于查询发行资料",false,()->{
            EditText value=secretField(host,"输入新令牌");
            var dialog=host.dialog().setTitle("Discogs").setView(value).setNegativeButton("取消",null)
                    .setNeutralButton("清除",(d,i)->saveDisc(host,""))
                    .setPositiveButton("保存",(d,i)->{
                        String secret=value.getText().toString().trim();value.setText("");
                        if(!secret.matches("[A-Za-z0-9._-]{8,512}"))host.toast("令牌格式不正确");
                        else saveDisc(host,secret);
                    }).create();
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);dialog.show();
        });
        pane.present();
    }
    static EditText secretField(MainActivity host,String hint){
        EditText input=host.ui().input(hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSaveEnabled(false);
        return input;
    }
    private void saveDisc(MainActivity host,String value){
        try{MetadataVault.put(app,"discogs",value);prefs.edit().putBoolean(DISC,!value.isEmpty()).apply();show(host);}
        catch(Exception failed){host.toast("保存失败，请检查设备安全存储");}
    }
}
