package org.rlplayer.android;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Encrypt the entire endpoint/model/secret tuple. Never mix credentials between services. */
final class MetadataVault {
    private static final String STORE="metadata-vault";
    private static synchronized SecretKey key(boolean create) throws Exception {
        var store=KeyStore.getInstance("AndroidKeyStore");store.load(null);
        if(store.getKey(STORE,null) instanceof SecretKey key)return key;
        if(!create)throw new IOException("请重新配置资料服务");
        var gen=KeyGenerator.getInstance("AES","AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(STORE,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
        return gen.generateKey();
    }
    static void put(Context c,String slot,String clear) throws Exception {
        var e=c.getSharedPreferences(STORE,0).edit();
        if(clear.isEmpty())e.remove(slot);
        else {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key(true));
            cipher.updateAAD(slot.getBytes(UTF_8));
            e.putString(slot,Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP)+"."+
                    Base64.encodeToString(cipher.doFinal(clear.getBytes(UTF_8)),Base64.NO_WRAP));
        }
        if(!e.commit())throw new IOException("配置保存失败");
    }
    static String read(Context c,String slot) throws Exception {
        String saved=c.getSharedPreferences(STORE,0).getString(slot,"");
        if(saved.isEmpty())return "";
        String[] pair=saved.split("\\.",2);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,key(false),new GCMParameterSpec(128,Base64.decode(pair[0],Base64.DEFAULT)));
        cipher.updateAAD(slot.getBytes(UTF_8));
        return new String(cipher.doFinal(Base64.decode(pair[1],Base64.DEFAULT)),UTF_8);
    }
}
