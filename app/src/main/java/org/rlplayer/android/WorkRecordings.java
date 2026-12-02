package org.rlplayer.android;

import android.content.Intent;
import android.net.Uri;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class WorkRecordings {
    static final String SITE="https://musicbrainz.org/";
    private static final String API=SITE+"ws/2/work/";
    record Item(String id,String title,String detail) {
        Uri link(){return Uri.parse(SITE+"recording/"+id);}
    }
    private final MainActivity host;
    private final MetadataProvider.Transport transport;
    WorkRecordings(MainActivity host){this.host=host;transport=MetadataProvider.configured(host).transport;}

    static boolean id(String s){return s.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");}
    private static String credits(JSONArray ar){
        if(ar==null)return "";
        StringBuilder text=new StringBuilder();
        for(int i=0;i<Math.min(ar.length(),12);i++){
            JSONObject row=ar.optJSONObject(i);if(row==null)continue;
            JSONObject artist=row.optJSONObject("artist");
            if(artist==null)continue;
            if(text.length()>0)text.append(" / ");
            text.append(row.optString("name",artist.optString("name")));
        }
        return text.toString();
    }
    private static JSONObject get(MetadataProvider.Transport t,String address)throws Exception {
        return new JSONObject(new String(t.read(address,6*1024*1024),StandardCharsets.UTF_8));
    }
    static List<Item> works(MetadataProvider.Transport t,String input)throws Exception{
        String title=input.trim();
        if(title.isEmpty()||title.length()>240)throw new IOException("请输入作品名称或编号");
        String phrase=title.replace("\\","\\\\").replace("\"","\\\"");
        var result=get(t,API+"?query="+URLEncoder.encode("work:\""+phrase+"\"","UTF-8")+"&limit=25&fmt=json");
        List<Item> out=new ArrayList<>();
        JSONArray works=result.getJSONArray("works");
        for(int i=0;i<works.length();i++){
            JSONObject w=works.getJSONObject(i);
            String key=w.optString("id");
            if(!id(key))continue;
            String detail=credits(w.optJSONArray("relations"))+" "+w.optString("disambiguation","");
            out.add(new Item(key,w.optString("title"),detail.trim()));
        }
        return out;
    }
    static List<Item> recordings(MetadataProvider.Transport t,String key)throws Exception{
        if(!id(key))throw new IOException("无效作品编号");
        JSONObject reply=get(t,API+key+"?inc=recording-rels+artist-credits&fmt=json");
        if(!key.equals(reply.optString("id")))throw new IOException("作品编号不同");
        var out=new ArrayList<Item>();
        var seen=new HashSet<String>();
        JSONArray links=reply.getJSONArray("relations");
        for(int i=0;i<links.length();i++){
            JSONObject row=links.getJSONObject(i),r=row.optJSONObject("recording");
            if(!"performance".equals(row.optString("type"))||r==null)continue;
            String id=r.optString("id");
            if(!id(id)||!seen.add(id))continue;
            String credit=credits(r.optJSONArray("artist-credit"));
            String date=row.isNull("begin")?"":row.optString("begin");
            String detail=r.optString("title")+" · "+r.optString("disambiguation")+" "+date;
            if(r.optLong("length")>0)detail+=" · "+MainActivity.time(r.optLong("length"));
            out.add(new Item(id,credit.isEmpty()?"未注明演奏者":credit,detail.trim()+" · "+id.substring(0,8)));
        }
        return out;
    }

    void search(String title){
        if(!new MetadataSources(host).enabled(MetadataSources.MB)){host.toast("请先启用 MusicBrainz 资料源");return;}
        var input=host.ui().input("作品名或编号，如 BWV 846");
        input.setText(title);input.selectAll();
        host.dialog().setTitle("其他录音 · 查询 MusicBrainz").setView(input)
                .setNegativeButton("取消",null).setPositiveButton("查作品",(d,i)->{
                    String q=input.getText().toString();
                    fetch(()->works(transport,q),list->choose(q,list));
                }).show();
    }
    private void choose(String q,List<Item> works) {
        var pane=new PlayerSheet(host,"请选择作品或乐章");
        pane.option("重新查找",works.isEmpty()?"未找到作品，试试作品编号":q,false,()->search(q));
        for(Item w:works)pane.option(w.title(),w.detail(),false,()->fetch(()->recordings(transport,w.id()),
                tracks->list(q,works,w,tracks,0)));
        pane.present();
    }
    private void list(String q,List<Item> works,Item work,List<Item> recordings,int start){
        var pane=new PlayerSheet(host,"其他演绎 · "+recordings.size()+" 条录音");
        pane.body.addView(host.ui().label(work.title(),16,host.ui().ink,true));
        pane.option("返回作品",recordings.isEmpty()?"此条目没有关联录音，可以选其中的乐章":"点录音打开 MusicBrainz 资料页",false,()->choose(q,works));
        if(start>0)pane.option("上一页","",false,()->list(q,works,work,recordings,start-40));
        for(int i=start;i<Math.min(recordings.size(),start+40);i++){
            Item item=recordings.get(i);
            pane.keepOpenOption(item.title(),item.detail(),false,()->{
                try{host.startActivity(new Intent(Intent.ACTION_VIEW,item.link()));}
                catch(RuntimeException unavailable){host.toast("没有可用浏览器");}
            });
        }
        if(start+40<recordings.size())pane.option("下一页","",false,()->list(q,works,work,recordings,start+40));
        pane.present();
    }
    private void fetch(Callable<List<Item>> query,Consumer<List<Item>> then){
        var waiting=host.dialog().setTitle("正在查找").setNegativeButton("取消",null).create();
        waiting.show();
        Future<?> job=host.analysisWorker().submit(()->{
            try{
                var result=query.call();
                host.runOnUiThread(()->{
                    if(host.closed()||!waiting.isShowing())return;
                    waiting.dismiss();then.accept(result);
                });
            }catch(Exception e){
                host.runOnUiThread(()->{
                    if(host.closed()||!waiting.isShowing())return;
                    waiting.dismiss();host.toast("无法查询，请检查网络、资料源或换一个作品名");
                });
            }
        });
        waiting.setOnDismissListener(d->job.cancel(true));
    }
}
