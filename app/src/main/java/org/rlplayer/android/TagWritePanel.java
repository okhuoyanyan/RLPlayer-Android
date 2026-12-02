package org.rlplayer.android;

import android.content.Intent;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import org.rlplayer.android.MusicLibrary.Tags;

final class TagWritePanel {
    static final int PICK=7821,RESTORE=7822,EXPORT=7823;
    private static final AtomicBoolean active=new AtomicBoolean();
    private final MainActivity a;
    private File selected;
    TagWritePanel(MainActivity a){this.a=a;}
    private MusicLibrary library(){return MusicLibrary.get(a);}
    void show(){
        PlayerSheet panel=new PlayerSheet(a,"本地标签与备份");
        a.hint(panel.body,"只处理手动或 AI 整理过的本地原件。先在系统选择文件，再核对修改。备份保存在应用内，卸载会一并删除。");
        panel.option("选择要写回的文件","可多选 · 每批最多 50 首",false,()->pick(PICK));
        var records=TagBackup.records(a);
        panel.option("备份与中断恢复",records.size()+" 份 · 支持另存原件",false,()->history(records,0));
        panel.present();
    }
    private void pick(int code){
        a.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,code==PICK).putExtra(Intent.EXTRA_LOCAL_ONLY,true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION),code);
    }
    void result(int code,Intent data){
        if(code==PICK){preview(data);return;}
        File dir=selected;selected=null;
        if(dir==null||data.getData()==null){a.toast("请重新选择备份");return;}
        Uri uri=data.getData();
        work(()->{
            var j=TagBackup.journal(dir);
            if(code==EXPORT){
                if(MusicLibrary.trackId(a,uri).equals(j.getString("id")))throw new IOException("请另选空白文件");
                File original=new File(dir,"original");
                if(!TagBackup.hash(original).equals(j.getString("old")))throw new IOException("备份已损坏");
                try(var target=a.getContentResolver().openFileDescriptor(uri,"rw");
                    var in=new java.io.FileInputStream(original)){
                    if(target.getStatSize()!=0)throw new IOException("导出目标不为空");
                    TagBackup.copy(in.getFD(),target.getFileDescriptor(),0);
                }
                return "已导出原件";
            }
            TagBackup.restore(a,dir,uri);
            library().committedTags(j.getString("id"),TagBackup.tags(j,"after"),TagBackup.tags(j,"before"));
            return "原件已恢复并通过回读。";
        });
    }
    private void preview(Intent data){
        LinkedHashSet<Uri> picks=new LinkedHashSet<>();
        if(data.getData()!=null)picks.add(data.getData());
        if(data.getClipData()!=null)for(int i=0;i<data.getClipData().getItemCount();i++)
            picks.add(data.getClipData().getItemAt(i).getUri());
        if(picks.size()>50){a.toast("请每次选择最多 50 首");return;}
        ArrayList<TagBackup.Edit> edits=new ArrayList<>();
        StringBuilder note=new StringBuilder("每首先备份，再核对音频与封面。只改下列有变化的标签。系统不保证瞬间替换，异常退出后可在备份页恢复。\n");
        String[] labels={"曲名","艺人","专辑","专辑艺人"};
        for(Uri uri:picks){
            if(uri==null||!TagBackup.local(a,uri))continue;
            String id=MusicLibrary.trackId(a,uri);
            var track=library().trackById(id);
            if(track==null||track.isCueTrack()||TagBackup.type(track.sourceName)<0)continue;
            Tags old=library().original(id),next=Tags.of(track);
            if(old.equals(next))continue;
            note.append("\n").append(track.sourceName).append('\n');
            var left=TagBackup.fields(old);var right=TagBackup.fields(next);
            for(int i=0;i<4;i++)if(!left.optString(i).equals(right.optString(i)))
                note.append(labels[i]).append(" · ").append(left.optString(i)).append(" → ").append(right.optString(i)).append('\n');
            edits.add(new TagBackup.Edit(id,uri,track.sourceName,old,next));
        }
        if(edits.isEmpty()){
            a.dialog().setTitle("没有可写回的曲目").setMessage("请先整理曲目资料，再从手机存储中选取相同文件。光盘镜像、网盘、分轨、DSD 和 APE 不改写。")
                    .setPositiveButton("知道了",null).show();return;
        }
        note.append("\n跳过 ").append(picks.size()-edits.size()).append(" 项未改动或不支持的文件。");
        a.dialog().setTitle("核对 "+edits.size()+" 首原件").setMessage(note.toString()).setNegativeButton("取消",null)
                .setPositiveButton("备份并写回",(dialog,index)->work(()->{
                    int n=0;
                    for(var edit:edits)try{
                        var current=library().trackById(edit.id());
                        if(current==null||!Tags.of(current).equals(edit.after())||!library().original(edit.id()).equals(edit.before()))
                            throw new IOException("资料已变化，请重新预览");
                        TagBackup.apply(a,edit,0);
                        n++;
                        library().committedTags(edit.id(),edit.after(),edit.after());
                    }catch(Exception ex){return "已完成 "+n+" 首，已停止批处理。\n"+edit.name()+" · "+ex.getMessage()+"\n若有中断，请打开备份与恢复。";}
                    return n+" 首已写回并通过回读，原件备份已保留。";
                })).show();
    }
    private void history(List<File> records,int start){
        PlayerSheet panel=new PlayerSheet(a,"备份与中断恢复");
        if(records.isEmpty())a.hint(panel.body,"还没有备份。");
        int end=Math.min(records.size(),start+50);
        for(File dir:records.subList(start,end))try{
            JSONObject j=TagBackup.journal(dir);
            String state=switch(j.optString("state")){
                case "applied"->"已写回";
                case "restored"->"已恢复";
                default->"中断待恢复";
            };
            String date=java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(j.optLong("time")));
            panel.option(j.optString("name"),state+" · "+date,false,()->actions(dir,j));
        }catch(Exception x){a.hint(panel.body,"一份备份记录无法读取，请保留应用数据。");}
        if(end<records.size())panel.option("下一页","",false,()->history(records,end));
        panel.present();
    }
    private void actions(File dir,JSONObject record){
        PlayerSheet panel=new PlayerSheet(a,record.optString("name"));
        panel.option("恢复原件","重新选中同一个文件。校验通过后还原。",false,()->{selected=dir;pick(RESTORE);});
        panel.option("另存原件","导出到一个空白文件",false,()->{
            selected=dir;
            a.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE,"原件-"+record.optString("name")),EXPORT);
        });
        panel.option("删除这份备份","不影响曲库原件",false,()->a.dialog().setTitle("删除后将无法用这份备份恢复")
                .setNegativeButton("取消",null).setPositiveButton("删除备份",(d,i)->work(()->{
                    TagBackup.discard(dir);return "已删除备份";
                })).show());
        panel.present();
    }
    private void work(java.util.concurrent.Callable<String> task){
        if(!active.compareAndSet(false,true)){a.toast("正在处理另一批文件");return;}
        a.toast("正在核对文件，请保持应用打开");
        new Thread(()->{
            String result;
            try{result=task.call();}catch(Exception e){result="未完成 · "+e.getMessage();}
            finally{active.set(false);}
            String message=result;
            a.runOnUiThread(()->{if(!a.isFinishing()&&!a.isDestroyed())a.dialog().setTitle("标签与备份")
                    .setMessage(message).setPositiveButton("知道了",null).show();});
        },"tag-write").start();
    }
}
