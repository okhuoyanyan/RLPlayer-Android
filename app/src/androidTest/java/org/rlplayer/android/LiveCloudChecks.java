package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileInputStream;
import java.util.Collections;
import java.util.List;

/** Opt-in, QA only. A private named pipe accepts the grant without persisting plaintext. */
final class LiveCloudChecks {
    static long now() { return SystemClock.elapsedRealtime(); }
    static void log(Instrumentation test,String s) {
        Bundle b=new Bundle(); b.putString("stream","\n"+s+"\n");test.sendStatus(1,b);
    }
    static PlaybackService.State state(Instrumentation t,PlaybackService p) {
        PlaybackService.State[] snapshot=new PlaybackService.State[1];
        t.runOnMainSync(()->snapshot[0]=p.state());
        return snapshot[0];
    }
    static long started(Instrumentation t,PlaybackService p,long target) throws Exception {
        long start=now();
        while(now()-start<65000) {
            var s=state(t,p);
            if(!s.error.isEmpty()){
                StringBuilder kind=new StringBuilder("playback:");
                for(String label:new String[]{"焦点","网络","读取","解码","输入","关闭","无效","无法","采样率","声道","FLAC","流","损坏","文件","格式","位深","前台"})
                    if(s.error.contains(label))kind.append(' ').append(label);
                log(t,kind.toString());
                throw new IllegalStateException("playback failed");
            }
            if(s.playing && s.positionMs>=target+250 && s.positionMs<target+3000)return s.durationMs;
            SystemClock.sleep(80);
        }
        throw new java.io.IOException("playback timeout");
    }

    private static String play(Instrumentation t,MainActivity host,NetworkMusicSource.Saved saved,boolean longer)throws Exception {
        long end=now()+10000;
        while(host.outputService()==null && now()<end)SystemClock.sleep(50);
        PlaybackService p=host.outputService();
        if(p==null || p.usbExclusiveRequested() || host.castActive())return "FAIL output";
        MusicLibrary.Track song;
        long bytes;
        try(var db=android.database.sqlite.SQLiteDatabase.openDatabase(host.getDatabasePath("music-library.db").getPath(),
                null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
            var rows=db.rawQuery("SELECT t.id,t.size FROM tracks t JOIN source_tracks s ON s.track=t.id WHERE s.source=?"
                    +" AND t.source_name LIKE '%.flac' AND t.size BETWEEN "
                    +(longer?"26000000 AND 36000000":"6000000 AND 14000000")+" ORDER BY t.size LIMIT 1",
                    new String[]{NetworkMusicSource.tree(host,saved.id()).toString()})){
            if(!rows.moveToFirst())return "FAIL no FLAC sample";
            song=host.library().trackById(rows.getString(0));bytes=rows.getLong(1);
        }
        if(OfflineMusic.saved(host,song.uri)!=null)return "FAIL cache already exists";
        System.setProperty("rlplayer.test.silent","true");
        try{
            if(!PlaybackService.silentTest())return "FAIL QA mute";
            log(t,"online FLAC bytes="+bytes);
            t.runOnMainSync(()->{p.setRepeat(PlaybackService.REPEAT_OFF);p.setShuffle(false);});
            long start=now();
            t.runOnMainSync(()->host.play(Collections.singletonList(song),0));
            long duration;
            try{duration=started(t,p,0);}
            catch(Exception e){
                try(var a=saved.connection().connect(host);
                    var reader=a.open(NetworkMusicProvider.path(saved,NetworkMusicSource.location(song.uri)))){
                    byte[] head=new byte[64];
                    int read=reader.read(0,head,64);
                    log(t,"direct read="+read+" FLAC="+(java.nio.ByteBuffer.wrap(head).getInt()==0x664c6143));
                }
                throw e;
            }
            log(t,"started ms="+(now()-start)+" duration="+duration);
            if(duration<5000 || duration>700000)return "FAIL duration";
            long maximum=0,bufferMs=0;
            boolean finished=false;
            while(now()-start<duration+80000){
                var s=state(t,p);
                if(!s.error.isEmpty()) return "FAIL interrupted";
                maximum=Math.max(maximum,s.positionMs);
                if(s.buffering)bufferMs+=200;
                if(!s.playing && !s.preparing && !s.buffering && maximum>duration-600){finished=true;break;}
                SystemClock.sleep(200);
            }
            log(t,"end ms="+(now()-start)+" played="+maximum+" sampled_buffering_ms="+bufferMs);
            if(!finished)return "FAIL natural completion";
            t.runOnMainSync(()->host.play(Collections.singletonList(song),0));
            started(t,p,0);
            start=now();
            t.runOnMainSync(()->p.seekTo(duration/2));
            started(t,p,duration/2);
            log(t,"online seek ms="+(now()-start));
            t.runOnMainSync(p::clearQueue);
            try{
                OfflineMusic.fetch(host,song.uri,(a,b)->Thread.currentThread().interrupt());
                return "FAIL cancel";
            }catch(java.io.IOException cancelled){Thread.interrupted();}
            if(OfflineMusic.saved(host,song.uri)!=null)return "FAIL partial cache";
            start=now();
            if(OfflineMusic.fetch(host,song.uri,(a,b)->{})!=bytes)return "FAIL short download";
            log(t,"offline fetch ms="+(now()-start));
            try(var verify=saved.connection().connect(host);
                var reader=verify.open(NetworkMusicProvider.path(saved,NetworkMusicSource.location(song.uri)));
                var input=new java.io.FileInputStream(OfflineMusic.saved(host,song.uri))){
                byte[] a=new byte[65536],b=new byte[a.length];
                long pos=0;
                for(int n;(n=input.read(a))>=0;){
                    if(reader.read(pos,b,n)!=n)return "FAIL short proof";
                    for(int i=0;i<n;i++)if(a[i]!=b[i])return "FAIL bytes";
                    pos+=n;
                }
                if(pos!=bytes)return "FAIL size";
            }
            OfflineMusic.setCacheOnly(host,saved.id(),true);
            try(var fd=host.getContentResolver().openFileDescriptor(song.uri,"r")){
                if(Os.fstat(fd.getFileDescriptor()).st_ino!=Os.stat(OfflineMusic.saved(host,song.uri).getPath()).st_ino)
                    return "FAIL cache file descriptor";
            }
            start=now();
            t.runOnMainSync(()->host.play(Collections.singletonList(song),0));
            started(t,p,0);
            log(t,"offline-only cached start ms="+(now()-start));
            t.runOnMainSync(()->p.seekTo(duration/2));
            started(t,p,duration/2);
            return "PASS silent complete online FLAC, seek, atomic cancel, full byte comparison, cached start/seek";
        }finally{
            t.runOnMainSync(p::clearQueue);
            OfflineMusic.setCacheOnly(host,saved.id(),false);
            OfflineMusic.remove(host,song.uri);
            System.clearProperty("rlplayer.test.silent");
        }
    }

    private static String cold(Instrumentation test,Context c, NetworkMusicSource.Saved root)throws Exception{
        String name="qa-cloud-cold-"+java.util.UUID.randomUUID()+".db";
        MusicLibrary probe=new MusicLibrary(c,name);
        long start=now();
        try{
            probe.scanNetworkDirectory(root.id());
            long next=20000;
            while(probe.scanState().running && now()-start<1200000){
                SystemClock.sleep(300);
                if(now()-start>=next){
                    log(test,"cold ms="+(now()-start)+" imported="+probe.scanState().imported);
                    next+=30000;
                }
            }
            var scan=probe.scanState();
            log(test,"ms="+(now()-start)+" visited="+scan.visited+" tracks="+scan.imported);
            if(scan.running || !scan.message.equals(UiStrings.f("扫描完成，发现 %1$s 首音频。",scan.imported)))
                return "FAIL incomplete cold scan";
            java.util.Set<String> ids=new java.util.HashSet<>();
            for(String dbName:new String[]{"music-library.db",name}){
                try(var db=android.database.sqlite.SQLiteDatabase.openDatabase(c.getDatabasePath(dbName).getPath(),null,
                        android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
                    var rows=db.rawQuery("SELECT track FROM source_tracks WHERE source=?",
                            new String[]{NetworkMusicSource.tree(c,root.id()).toString()})){
                    while(rows.moveToNext()){
                        boolean ok=dbName.equals(name)?ids.remove(rows.getString(0)):ids.add(rows.getString(0));
                        if(!ok)return "FAIL cold scan ID mismatch";
                    }
                }
            }
            return ids.isEmpty() && scan.imported>10000?"PASS cold scan unique IDs match previous scan":"FAIL different count";
        }finally{
            probe.cancelScan();
            var worker=MusicLibrary.class.getDeclaredField("worker");worker.setAccessible(true);
            var pool=(java.util.concurrent.ExecutorService)worker.get(probe);
            pool.shutdownNow();
            if(pool.awaitTermination(65,java.util.concurrent.TimeUnit.SECONDS)){
                var store=MusicLibrary.class.getDeclaredField("store");store.setAccessible(true);
                ((android.database.sqlite.SQLiteOpenHelper)store.get(probe)).close();
                c.deleteDatabase(name);
                new File(c.getFilesDir(),name+"-art").delete();
            }
        }
    }

    static String run(Instrumentation test,String task) {
        Context c=test.getTargetContext();
        if(!c.getPackageName().endsWith(".qa"))return "FAIL QA only";
        try {
            long start=now();
            if(task.equals("login")) {
                File pipe=new File(c.getCacheDir(),"rl-live-input");
                if(!OsConstants.S_ISFIFO(Os.lstat(pipe.getPath()).st_mode))return "FAIL pipe";
                String grant;
                try(var in=new FileInputStream(pipe)){
                    grant=new String(MediaHttp.bounded(in,8192),java.nio.charset.StandardCharsets.UTF_8);
                }
                start=now();
                var conn=BaiduMusicTransport.authorize(c,MediaHttp.CLIENT,grant);
                NetworkMusicSource.remember(c,conn,Collections.emptyList());
                log(test,"authorized ms="+(now()-start));
            }
            var saved=NetworkMusicSource.list(c).stream().filter(x->NetworkMusicSource.BAIDU.equals(x.connection().protocol()))
                    .findFirst().orElseThrow(IllegalStateException::new);
            if (task.startsWith("scan") || task.equals("read") || task.startsWith("play") || task.equals("logout") || task.equals("cold")) {
                var host=(MainActivity)test.startActivitySync(new android.content.Intent(c,MainActivity.class)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
                try {
                    var lib=host.library();
                    if(task.equals("cold"))return cold(test,c,saved);
                    if(task.startsWith("play"))return play(test,host,saved,task.endsWith("long"));
                    if(task.equals("logout")){
                        java.util.concurrent.CountDownLatch done=new java.util.concurrent.CountDownLatch(1);
                        test.runOnMainSync(()->lib.removeNetworkDirectory(saved.id(),ok->{if(ok)done.countDown();}));
                        boolean cleared=done.await(30,java.util.concurrent.TimeUnit.SECONDS)
                                && !NetworkMusicSource.exists(host,saved.id()) && !lib.hasTracks();
                        return cleared?"PASS live logout":"FAIL logout";
                    }
                    if(task.startsWith("scan")){
                        long limit=Long.parseLong(task.substring(4))*1000;
                        test.runOnMainSync(()->lib.scanNetworkDirectory(saved.id()));
                        start=now();long next=10000;
                        while(lib.scanState().running){
                            if(now()-start>=next){
                                var state=lib.scanState();
                                log(test,"scan ms="+(now()-start)+" visited="+state.visited+" tracks="+state.imported
                                        +" javaMiB="+((Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory())>>20));
                                next+=20000;
                            }
                            if(now()-start>=limit) {
                                test.runOnMainSync(lib::cancelScan);
                                log(test,"cancelled");break;
                            }
                            SystemClock.sleep(250);
                        }
                        var state=lib.scanState();
                        boolean ok=state.message.equals(UiStrings.f("扫描完成，发现 %1$s 首音频。",state.imported));
                        log(test,"scan elapsed="+(now()-start)+" visited="+state.visited+" tracks="+state.imported+" clean="+ok);
                        if(!ok && now()-start<limit) {
                            var status=java.util.regex.Pattern.compile("HTTP [0-9]{3}").matcher(state.message);
                            return "FAIL incomplete scan "+(status.find()?status.group():"");
                        }
                    }
                    start=now();
                    var songs=lib.tracks();
                    log(test,"query ms="+(now()-start)+" count="+songs.size());
                    if(songs.isEmpty())return "FAIL empty scan";
                    try(var t=saved.connection().connect(c)){
                        for(int i:new int[]{0,songs.size()/2,songs.size()-1}){
                            var song=songs.get(i);
                            var path=NetworkMusicProvider.path(saved,NetworkMusicSource.location(song.uri));
                            start=now();
                            try(var r=t.open(path)){
                                byte[] b=new byte[65536];
                                int n=(int)Math.min(b.length,r.size());
                                if(n<=0 || r.read(0,b,n)!=n)return "FAIL short first read";
                                log(test,"sample="+i+" bytes="+r.size()+" first_ms="+(now()-start));
                                byte[] first=b.clone();start=now();
                                if(r.read((r.size()-n)/2,b,n)!=n || r.read(r.size()-n,b,n)!=n ||
                                        r.read(0,b,n)!=n || !java.util.Arrays.equals(first,b))return "FAIL seek";
                                log(test,"seek three ms="+(now()-start));
                            }
                        }
                    }
                    return "PASS three random access samples";
                } finally {test.runOnMainSync(host::finish);}
            }
            try(var t=saved.connection().connect(c)){
                start=now();
                if(task.startsWith("page")){
                    var page=((BaiduMusicTransport)t).recursive(saved.path(),Long.parseLong("0"+task.substring(4)));
                    log(test,"items="+page.files().size()+" ms="+(now()-start)+" next="+page.next());
                    return "page done";
                }
                List<NetworkMusicTransport.Entry> files=t.list(saved.path());
                log(test,"root count="+files.size()+" ms="+(now()-start));
                int dirs=0,audio=0,music=0;
                for(var e:files) {
                    if(e.directory()) {
                        dirs++;
                        if(e.name().matches("(?i).*(music|音乐|音频|歌曲|无损|专辑|古典|FLAC|DSD|音樂|CD).*"))music++;
                    } else if(e.name().matches("(?i).*\\.(wav|flac|mp3|dsf|m4a|ogg)"))audio++;
                }
                log(test,"dirs="+dirs+" musicDirs="+music+" audio="+audio);
            }
            return "PASS live list";
        } catch(Exception e) {
            String cause=e instanceof NetworkMusicTransport.TransportFailure?e.getMessage():e.getClass().getSimpleName();
            return "FAIL "+cause;
        }
    }
}
