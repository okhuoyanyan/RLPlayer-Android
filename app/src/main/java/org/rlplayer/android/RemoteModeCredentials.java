package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.KeyStore;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class RemoteModeCredentials {
    private static final String ALIAS = "rlplayer-pc-remote-v1";
    private static final Object VAULT_LOCK = new Object();
    private static final class MissingKey extends GeneralSecurityException { }
    private final SharedPreferences prefs;

    RemoteModeCredentials(Context context) {
        this(context, "pc-remote-secret");
    }

    RemoteModeCredentials(Context context, String store) { prefs = context.getSharedPreferences(store, Context.MODE_PRIVATE); }

    boolean present() { return prefs.contains("iv") && prefs.contains("encrypted"); }

    JSONObject read() throws Exception {
        synchronized (VAULT_LOCK) {
            JSONArray sessions = readAll();
            return sessions.optJSONObject(0);
        }
    }

    JSONObject find(RemoteModeController.Endpoint endpoint) throws Exception {
        synchronized (VAULT_LOCK) {
            JSONArray sessions = readAll();
            for (int i = 0; i < sessions.length(); i++) {
                JSONObject session = sessions.getJSONObject(i);
                String identity = session.optString("computerId");
                if (identity.isEmpty() ? endpoint.address.equals(session.optString("address"))
                        : endpoint.computerId.equals(identity)) return session;
            }
            return null;
        }
    }

    JSONObject findComputer(String computerId) throws Exception {
        synchronized (VAULT_LOCK) {
            JSONArray sessions = readAll();
            for (int i = 0; i < sessions.length(); i++) {
                JSONObject session = sessions.getJSONObject(i);
                if (computerId.equals(session.optString("computerId"))) return session;
            }
            return null;
        }
    }

    private JSONArray readAll() throws Exception {
        String iv = prefs.getString("iv", ""), encrypted = prefs.getString("encrypted", "");
        if (iv.isEmpty() || encrypted.isEmpty()) return new JSONArray();
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
            JSONObject stored = new JSONObject(new String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)), StandardCharsets.UTF_8));
            JSONArray sessions = stored.optJSONArray("devices");
            return sessions == null ? new JSONArray().put(stored) : sessions;
        } catch (MissingKey | BadPaddingException | IllegalBlockSizeException | InvalidAlgorithmParameterException |
                 IllegalArgumentException | JSONException unreadable) {
            // A restored archive may outlive its Android KeyStore key. Keep it until a new grant is saved.
            return new JSONArray();
        }
    }

    void save(JSONObject session) throws Exception {
        synchronized (VAULT_LOCK) {
            JSONArray before = readAll(), after = new JSONArray().put(session);
            for (int i = 0; i < before.length(); i++) {
                JSONObject other = before.getJSONObject(i);
                String identity = other.optString("computerId");
                boolean replaced = identity.isEmpty() ? session.optString("address").equals(other.optString("address"))
                        : session.optString("computerId").equals(identity);
                if (!replaced) after.put(other);
            }
            write(after);
        }
    }

    private void write(JSONArray devices) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        byte[] encrypted = cipher.doFinal(new JSONObject().put("devices", devices).toString().getBytes(StandardCharsets.UTF_8));
        if (!prefs.edit().putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString("encrypted", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
            throw new java.io.IOException("无法安全保存电脑配对");
    }

    void clear() { synchronized (VAULT_LOCK) { prefs.edit().clear().apply(); } }

    private static SecretKey key(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(ALIAS, null);
        if (existing != null) return existing;
        if (!create) throw new MissingKey();
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
