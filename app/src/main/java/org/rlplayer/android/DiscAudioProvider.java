package org.rlplayer.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import org.json.JSONArray;

/** Read-only virtual files. Extract only the selected track, never the whole disc. */
public final class DiscAudioProvider extends ContentProvider {
    private static final int READ = ParcelFileDescriptor.MODE_READ_ONLY;
    private static final int RW = ParcelFileDescriptor.MODE_READ_WRITE;
    private static final Object LOCK = new Object();

    static JSONArray contents(Context c, Uri uri) throws IOException {
        try (ParcelFileDescriptor f = c.getContentResolver().openFileDescriptor(uri, "r")) {
            return new JSONArray(new String(NativeDsp.discAudio(f.getFd(), null, -1, -1), StandardCharsets.UTF_8));
        } catch (org.json.JSONException malformed) { throw new IOException(malformed); }
    }
    static Uri uri(Context c, Uri disc, String key, String version) {
        return new Uri.Builder().scheme("content").authority(c.getPackageName()+".disc")
                .appendPath(disc.toString()).appendPath(key).appendPath(version+(key.startsWith("#sacd=")?".dff":".wav")).build();
    }
    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) {
        return uri.getLastPathSegment().endsWith(".dff")?"audio/x-dff":"audio/wav";
    }
    @Override public Cursor query(Uri uri, String[] projection, String where, String[] args, String order) {
        if (projection==null) projection=new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE};
        MatrixCursor cursor=new MatrixCursor(projection);
        cursor.newRow().add(OpenableColumns.DISPLAY_NAME,uri.getLastPathSegment());
        return cursor;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("光盘曲目只读");
        synchronized (LOCK) {
            try { return extract(uri); }
            catch(Exception e) {
                FileNotFoundException failure=new FileNotFoundException("读取镜像失败 · "+e.getMessage());
                failure.initCause(e);
                throw failure;
            }
        }
    }
    private ParcelFileDescriptor extract(Uri uri) throws IOException {
        var parts=uri.getPathSegments();
        Context c=getContext();
        Uri disc=Uri.parse(parts.get(0));
        boolean testFile=BuildConfig.DEBUG && c.getPackageName().endsWith(".qa") && "file".equals(disc.getScheme());
        if(parts.size()!=3||(!"content".equals(disc.getScheme())&&!testFile)
                ||uri.getAuthority().equals(disc.getAuthority())) throw new IOException("镜像地址无效");
        File dir=new File(c.getCacheDir(),"disc-tracks");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("无法创建缓存");
        File track=new File(dir,MusicLibrary.trackId(c,uri)+".track");
        // Recheck read permission before opening even an already extracted track.
        try(ParcelFileDescriptor input=c.getContentResolver().openFileDescriptor(disc,"r")){
            if(input==null)throw new IOException("光盘无法访问");
            if(!track.exists()){
                File[] files=dir.listFiles();
                int kept=0;
                if(files!=null){
                    Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed());
                    for(File f:files)
                        if(!f.getName().endsWith(".track")||kept++>=1)f.delete();
                }
                File temp=File.createTempFile("disc-", ".part",dir);
                File scratch=null;
                try {
                    scratch=File.createTempFile("dvd-", ".part",dir);
                    try(ParcelFileDescriptor output=ParcelFileDescriptor.open(temp,RW);
                        ParcelFileDescriptor aob=ParcelFileDescriptor.open(scratch,RW)){
                        NativeDsp.discAudio(input.getFd(),parts.get(1),output.getFd(),aob.getFd());
                    }
                    if(temp.length()==0||!temp.renameTo(track))throw new IOException("音轨缓存不完整");
                } finally {
                    temp.delete();
                    if(scratch!=null)scratch.delete();
                }
            }
            track.setLastModified(System.currentTimeMillis());
            return ParcelFileDescriptor.open(track,READ);
        }
    }
    @Override public Uri insert(Uri uri,ContentValues values){throw new UnsupportedOperationException();}
    @Override public int update(Uri uri,ContentValues values,String where,String[] args){throw new UnsupportedOperationException();}
    @Override public int delete(Uri uri,String where,String[] args){throw new UnsupportedOperationException();}
}
