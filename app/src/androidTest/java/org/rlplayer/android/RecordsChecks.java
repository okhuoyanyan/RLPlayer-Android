package org.rlplayer.android;

import android.content.Context;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

final class RecordsChecks {
    static void check(boolean ok,String error){if(!ok)throw new AssertionError(error);}
    static String run(Context c,String type)throws Exception{
        check(c.getPackageName().endsWith(".qa"),"QA only");
        if("live".equals(type)){
            var transport=MetadataProvider.configured(c).transport;
            var works=WorkRecordings.works(transport,"BWV 846");
            var prelude=works.stream().filter(w->w.id().equals("735d5be0-5fd4-391e-9141-891af8483e74")).findFirst().orElseThrow();
            var rec=WorkRecordings.recordings(transport,prelude.id());
            check(rec.size()>1 && !rec.get(0).title().isEmpty() && WorkRecordings.id(rec.get(0).link().getLastPathSegment()),"recordings");
            return "PASS live BWV 846, "+works.size()+" works, "+rec.size()+" performances. "+rec.get(0).link();
        }
        var prefs=c.getSharedPreferences("metadata-sources",0);
        check(prefs.getAll().isEmpty(),"QA source config already exists");
        var policy=new MetadataSources(c);
        var raw=c.getSharedPreferences("metadata-vault",0);
        String name="qa-curate-"+System.nanoTime()+".db";
        var library=new MusicLibrary(c,name);
        var f=MusicLibrary.class.getDeclaredField("store");f.setAccessible(true);
        var store=(SQLiteOpenHelper)f.get(library);
        try {
            List<String> requests=new ArrayList<>();
            var provider=new MetadataProvider((url,limit)->{requests.add(url);return null;},policy);
            policy.first(MetadataSources.NET);
            prefs.edit().putBoolean(MetadataSources.QQ,false).commit();
            try{provider.lyrics("Title","Artist","Album",165000);}catch(Exception unavailable){}
            check(!requests.isEmpty()&&requests.get(0).contains("music.163.com")&&requests.stream().noneMatch(s->s.contains("qq.com")),"source order or disable");
            prefs.edit().putBoolean("offline",true).commit();requests.clear();
            check(provider.lyrics("Title","Artist","Album",165000)==null&&
                    provider.lyricCandidates("Title","Artist","Album",165000).candidates().isEmpty()&&requests.isEmpty(),"offline");
            String sentinel="QA-vault-sentinel";
            MetadataVault.put(c,"fixture",sentinel);
            check(MetadataVault.read(c,"fixture").equals(sentinel)&&!raw.getString("fixture","").contains(sentinel),"vault");
            raw.edit().putString("other-fixture",raw.getString("fixture","")).commit();
            try{MetadataVault.read(c,"other-fixture");throw new AssertionError("cross-service reuse");}
            catch(java.security.GeneralSecurityException expected){}
            var facts=MetadataProvider.discogsFacts(new JSONObject("{\"results\":[{\"id\":1,\"title\":\"Alpha - Beta\",\"year\":\"2005\",\"type\":\"release\"}]}"),"Beta","Alpha");
            check(facts!=null&&facts.year().equals("2005"),"discogs");
            var db=store.getWritableDatabase();
            db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified) VALUES('qa','file:///private.wav','01 春','乐队','专辑',100,44100,16,'audio/wav','',123,42)");
            db.execSQL("INSERT INTO sources VALUES('root',1)");
            db.execSQL("INSERT INTO source_tracks VALUES('root','qa','v','file:///private.wav')");
            var before=library.original("qa");
            var config=new TagOrganizer.Service("https://example.org/chat/completions","sample-model",sentinel);
            int[] calls={0};
            TagOrganizer.Exchange reply=(url,auth,body)->{
                calls[0]++;
                check(auth.equals("Bearer "+sentinel)&&!body.toString().contains(sentinel)&&!body.toString().contains("private.wav"),"input");
                var fields=new JSONObject(body.getJSONArray("messages").getJSONObject(1).getString("content"));
                check(fields.length()==4&&body.getString("model").equals("sample-model"),"fields");
                fields.put("title","春").put("album","测试专辑");
                return new JSONObject().put("choices",new JSONArray().put(new JSONObject().put("message",new JSONObject().put("content",fields.toString()))));
            };
            try{TagOrganizer.organize(config,before,false,reply);throw new AssertionError("no consent");}catch(IOException expected){}
            check(calls[0]==0,"sent without consent");
            var proposal=TagOrganizer.organize(config,before,true,reply);
            check(calls[0]==1&&proposal.title().equals("春")&&library.trackById("qa").title.equals("01 春"),"preview");
            library.editTags("qa",before,proposal);
            store.close();
            check(library.trackById("qa").title.equals("春")&&library.original("qa").equals(before)
                    &&library.albumTracks(library.trackById("qa")).size()==1 && library.editedTracks().size()==1,"edited persisted");
            try{library.editTags("qa",before,null);throw new AssertionError("stale apply");}catch(IllegalStateException expected){}
            library.editTags("qa",proposal,null);
            check(library.trackById("qa").title.equals(before.title())&&library.editedTracks().isEmpty(),"restore");
            return "PASS source ordering/offline, encrypted slot isolation, Discogs fixture, model selection and 4-field payload, no consent=no call, preview/apply/reopen/conflict/restore.";
        }finally{
            store.close();c.deleteDatabase(name);
            prefs.edit().clear().commit();raw.edit().remove("fixture").remove("other-fixture").commit();
        }
    }
}
