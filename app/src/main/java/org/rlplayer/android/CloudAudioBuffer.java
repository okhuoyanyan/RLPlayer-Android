package org.rlplayer.android;

import android.os.SystemClock;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.rlplayer.android.NetworkMusicTransport.Reader;

/** Share validated range reads across the format probe, decoder and seek descriptors for one song.
 * Closed descriptors leave at most two warm songs. Explicit offline downloads never use this cache. */
final class CloudAudioBuffer {
    private static final int BLOCK = 256 * 1024;
    private static final long TTL = 120_000L;
    private static final LinkedHashMap<Key,CloudAudioBuffer> warm = new LinkedHashMap<>(4,.75f,true);
    private static final ThreadPoolExecutor ahead = new ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), new ThreadPoolExecutor.DiscardOldestPolicy());
    private record Key(String source, List<String> path, long size, long modified) {}
    private final Key key;
    private final BaiduMusicTransport transport;
    private final LinkedHashMap<Long,byte[]> blocks = new LinkedHashMap<>(16,.75f,true);
    private final Object io = new Object();
    private Reader reader;
    private volatile long lastUse;
    private volatile int users;
    private volatile long requested=-1;
    private volatile boolean removed;

    private CloudAudioBuffer(Key k,BaiduMusicTransport t) { key=k;transport=t; }
    static Reader open(String source,List<String> path,BaiduMusicTransport transport) throws IOException {
        var info=transport.stat(path);
        if(info.size()<=0 || info.directory())return transport.open(path);
        Key key=new Key(source,new java.util.ArrayList<>(path),info.size(),info.modified());
        synchronized(warm){
            long now=SystemClock.elapsedRealtime();
            warm.values().removeIf(e->e.users==0 && now-e.lastUse>TTL);
            var buffer=warm.computeIfAbsent(key,k->new CloudAudioBuffer(k,transport));
            buffer.users++;
            trim();
            return buffer.handle();
        }
    }
    static void forget(String source){
        synchronized(warm){
            warm.values().removeIf(e->{
                if(!e.key.source().equals(source))return false;
                e.removed=true;
                return true;
            });
        }
    }
    private static void trim(){
        var i=warm.values().iterator();
        while(warm.size()>2 && i.hasNext())if(i.next().users==0)i.remove();
    }
    private byte[] cached(long block){
        synchronized(blocks){return blocks.get(block);}
    }
    private byte[] load(long block) throws IOException {
        if(removed)throw new IOException();
        byte[] data=cached(block);
        if(data!=null)return data;
        synchronized(io){
            if(removed)throw new IOException();
            data=cached(block);
            if(data!=null)return data;
            long pos=block*BLOCK;
            data=new byte[(int)Math.min(BLOCK,key.size()-pos)];
            try{
                if(reader==null)reader=transport.open(key.path());
                if(reader.size()!=key.size() || reader.read(pos,data,data.length)!=data.length)throw new IOException();
            }catch(IOException failure){
                if(reader!=null)reader.close();
                reader=null;
                throw failure;
            }
            synchronized(blocks){
                blocks.put(block,data);
                if(blocks.size()>16) {
                    var i=blocks.keySet().iterator();
                    if(i.next()==0L)i.next(); // Keep the header for decoder reopen and seek.
                    i.remove();
                }
            }
            return data;
        }
    }
    private void prefetch(long block){
        if(requested==block)return;
        requested=block;
        ahead.execute(()->{
            for(long n=block+1;n<=block+6 && n*BLOCK<key.size();n++){
                if(removed || users==0 || requested!=block)return;
                try{load(n);}catch(IOException unavailable){return;}
            }
        });
    }
    private Reader handle() {
        return new Reader(){
            boolean closed;
            public long size(){return key.size();}
            public int read(long position,byte[] dest,int count)throws IOException{
                if(closed || removed || position<0 || count<0)throw new IOException();
                int copied=0;
                while(copied<Math.min(count,dest.length) && position<size()){
                    MediaHttp.check();
                    long block=position/BLOCK;
                    int within=(int)(position%BLOCK);
                    byte[] bytes=load(block);
                    int n=Math.min(Math.min(count,dest.length)-copied,bytes.length-within);
                    System.arraycopy(bytes,within,dest,copied,n);
                    copied+=n;position+=n;
                    if(block>0 || within>0 && position>=BLOCK/2)prefetch(block);
                }
                return copied;
            }
            public void close(){
                synchronized(warm){
                    if(closed)return;
                    closed=true;
                    users--;
                    lastUse=SystemClock.elapsedRealtime();
                    trim();
                }
            }
        };
    }
}
