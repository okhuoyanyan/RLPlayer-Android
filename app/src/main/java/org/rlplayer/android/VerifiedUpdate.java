package org.rlplayer.android;

import android.content.*;
import android.content.pm.*;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import com.android.apksig.ApkVerifier;
import java.io.*;
import java.net.URI;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONObject;

/** Only a verified, immutable APK gets a temporary read grant. */
public final class VerifiedUpdate extends ContentProvider {
    static final String MIME="application/vnd.android.package-archive";
    static final long MAX=256L*1024*1024;
    record Release(String pkg,int code,String name,String url,long size,String hash){}
    static URI https(String value)throws IOException{
        try{
            var url=new URI(value);
            if("https".equals(url.getScheme())&&url.getHost()!=null&&url.getRawUserInfo()==null
                    &&url.getRawQuery()==null&&url.getRawFragment()==null&&!url.getPath().isEmpty())return url;
        }catch(java.net.URISyntaxException ignored){}
        throw new IOException("请使用不带凭证或参数的 HTTPS 更新地址");
    }
    static Release parse(String url,JSONObject j,String installed)throws Exception{
        String pkg=j.getString("packageName"),file=j.getString("apk"),hash=j.getString("sha256");
        String name=j.getString("versionName");
        long size=j.getLong("size"),code=j.getLong("versionCode");
        if(!installed.equals(pkg)||!file.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,96}\\.apk")
                ||!hash.matches("[0-9a-f]{64}")||size<1||size>MAX||code<1||code>Integer.MAX_VALUE
                ||!name.matches("[A-Za-z0-9._+-]{1,60}"))throw new IOException("版本清单无效或属于另一应用");
        return new Release(pkg,(int)code,name,https(url).resolve(file).toString(),size,hash);
    }
    static String hex(byte[] bytes){
        return String.format(Locale.ROOT,"%064x",new java.math.BigInteger(1,bytes));
    }
    static String hash(File file)throws Exception{
        var h=MessageDigest.getInstance("SHA-256");
        byte[] buf=new byte[65536];
        try(var in=new FileInputStream(file)){int n;while((n=in.read(buf))>=0)h.update(buf,0,n);}
        return hex(h.digest());
    }
    static byte[] installedCert(Context c)throws Exception{
        PackageManager pm=c.getPackageManager();
        Signature[] signatures;
        if(Build.VERSION.SDK_INT>=28)
            signatures=pm.getPackageInfo(c.getPackageName(),PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo.getApkContentsSigners();
        else signatures=pm.getPackageInfo(c.getPackageName(),PackageManager.GET_SIGNATURES).signatures;
        if(signatures==null||signatures.length!=1)throw new IOException("当前安装签名不唯一");
        return signatures[0].toByteArray();
    }
    static void verify(Context c,Release release,File file,long current,byte[] signer)throws Exception{
        if(!c.getPackageName().equals(release.pkg)||release.code<=current)throw new IOException("拒绝旧版或其他应用");
        if(file.length()!=release.size||!hash(file).equals(release.hash))throw new IOException("安装包大小或摘要不符");
        var result=new ApkVerifier.Builder(file).setMinCheckedPlatformVersion(26)
                .setMaxCheckedPlatformVersion(Math.max(35,Build.VERSION.SDK_INT)).build().verify();
        if(!result.isVerified()||result.getSignerCertificates().size()!=1||
                !Arrays.equals(signer,result.getSignerCertificates().get(0).getEncoded()))
            throw new IOException("安装包损坏或开发者签名不一致");
        PackageInfo info=c.getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(),0);
        if(info==null||!release.pkg.equals(info.packageName)||!release.name.equals(info.versionName)
                ||(Build.VERSION.SDK_INT>=28?info.getLongVersionCode():info.versionCode)!=release.code
                ||info.applicationInfo==null||info.applicationInfo.minSdkVersion>Build.VERSION.SDK_INT)
            throw new IOException("安装包版本、包名或系统要求不符");
    }
    static File dir(Context c){return new File(c.getCacheDir(),"signed-updates");}
    static Intent installer(Context c,String digest){
        Uri uri=new Uri.Builder().scheme("content").authority(c.getPackageName()+".update").appendPath(digest+".apk").build();
        Intent request=new Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri,MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        var pm=c.getPackageManager();
        var targets=pm.queryIntentActivities(request,PackageManager.MATCH_SYSTEM_ONLY|PackageManager.MATCH_DEFAULT_ONLY);
        if(targets.isEmpty())throw new ActivityNotFoundException();
        var chosen=targets.get(0).activityInfo;
        return request.setClassName(chosen.packageName,chosen.name);
    }
    @Override public boolean onCreate(){return true;}
    @Override public String getType(Uri uri){return MIME;}
    private File file(Uri uri){
        String path=uri.getPath();
        if(path==null||!path.matches("/[a-f0-9]{64}\\.apk"))throw new IllegalArgumentException("未知安装包");
        return new File(dir(getContext()),path.substring(1));
    }
    @Override public Cursor query(Uri uri,String[] columns,String where,String[] args,String sort){
        File f=file(uri);
        if(columns==null)columns=new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE};
        var cursor=new MatrixCursor(columns);
        cursor.newRow().add(OpenableColumns.DISPLAY_NAME,"RLPlayer.apk").add(OpenableColumns.SIZE,f.length());
        return cursor;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        if(!"r".equals(mode))throw new FileNotFoundException("安装包只读");
        return ParcelFileDescriptor.open(file(uri),ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Uri insert(Uri uri,ContentValues v){throw new UnsupportedOperationException();}
    @Override public int update(Uri uri,ContentValues v,String where,String[] args){throw new UnsupportedOperationException();}
    @Override public int delete(Uri uri,String where,String[] args){throw new UnsupportedOperationException();}
}
