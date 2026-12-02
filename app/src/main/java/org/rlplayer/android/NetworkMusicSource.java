package org.rlplayer.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class NetworkMusicSource {
    static final String SMB = "SMB";
    static final String WEBDAV = "WebDAV";
    static final String BAIDU = "百度网盘";
    static final String EMBY = "Emby";
    static final String SUBSONIC = "Navidrome / Subsonic";
    private static final String KEY = "rlplayer-network-directory-v1";
    private static final String PREFS = "network-music-directories";
    private static final Map<String, Saved> OPEN = new HashMap<>();

    record Connection(String protocol, URI endpoint, String domain, String user, String password) {
        NetworkMusicTransport connect() throws IOException {
            return connect(null);
        }
        NetworkMusicTransport connect(Context context) throws IOException {
            return switch (protocol) {
                case SMB -> new SmbMusicTransport(this);
                case WEBDAV -> new WebDavMusicTransport(this);
                case BAIDU -> new BaiduMusicTransport(context, this, MediaHttp.CLIENT);
                case OpenListTransport.CLOUD -> new OpenListTransport(context,this);
                case EMBY, SUBSONIC -> new ServerMusicTransport(this, MediaHttp.CLIENT);
                default -> throw invalidAddress();
            };
        }
        boolean musicServer() { return EMBY.equals(protocol) || SUBSONIC.equals(protocol); }
        boolean cloud() {return BAIDU.equals(protocol) || OpenListTransport.CLOUD.equals(protocol);}
        String display(String name) {
            return musicServer() ? ServerMusicTransport.display(name) : name;
        }

        @Override public String toString() { return protocol; }
    }

    record Saved(String id, Connection connection, List<String> path) {
        String label() {
            if (!path.isEmpty()) return connection.display(path.get(path.size() - 1));
            if (OpenListTransport.CLOUD.equals(connection.protocol())) return connection.domain();
            if (BAIDU.equals(connection.protocol()) || connection.musicServer()) return connection.protocol();
            String pathname = connection.endpoint().getPath();
            if (pathname != null && !pathname.equals("/") && !pathname.isEmpty()) {
                String single = pathname.replaceAll("/+$", "");
                return single.substring(single.lastIndexOf('/') + 1);
            }
            return connection.endpoint().getHost();
        }
        String server() {
            String name=OpenListTransport.CLOUD.equals(connection.protocol())?connection.domain():connection.protocol();
            return name + " · " + connection.endpoint().getHost();
        }
    }

    record Location(String id, List<String> path) {}

    static Connection connection(String protocol, String address, String domain, String user, String password)
            throws IOException {
        String input = address.trim().replace(" ", "%20");
        try {
            if (SMB.equals(protocol) && input.startsWith("\\\\")) input = input.substring(2).replace('\\', '/');
            if (SMB.equals(protocol) && !input.contains("://")) input = "smb://" + input;
            URI uri = new URI(input);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean validScheme = SMB.equals(protocol) ? scheme.equals("smb") : scheme.equals("http") || scheme.equals("https");
            if (!validScheme || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) throw invalidAddress();
            String path = uri.getRawPath();
            if (path != null) {
                for (String part : path.split("/")) {
                    if (!part.isEmpty() && !validName(Uri.decode(part))) throw invalidAddress();
                }
            }
            String ascii = uri.toASCIIString();
            URI endpoint = URI.create(scheme + ascii.substring(ascii.indexOf(':')) + (ascii.endsWith("/") ? "" : "/"));
            if (BAIDU.equals(protocol) && !BaiduMusicTransport.ORIGIN.equals(endpoint.toString())) throw invalidAddress();
            Connection result = new Connection(protocol, endpoint, (SMB.equals(protocol) || EMBY.equals(protocol) || OpenListTransport.CLOUD.equals(protocol))
                    ? domain.trim() : "", user.trim(), password);
            if (result.musicServer() && scheme.equals("http") && !MediaHttp.local(endpoint.getHost()))
                throw MediaHttp.fail("公网服务器请使用 HTTPS。局域网可直接填写内网 IP 地址。");
            return result;
        } catch (IllegalArgumentException | URISyntaxException invalid) {
            throw invalidAddress();
        }
    }

    private static IOException invalidAddress() {
        return new IOException(UiStrings.t("网络目录地址无效，请检查服务器地址"));
    }

    static boolean validName(String name) {
        return name != null && !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }

    static String authority(Context context) { return context.getPackageName() + ".network-music"; }

    static Saved cloud(Context context, Uri uri){
        if(!owns(context,uri))return null;
        try {
            var source=read(context,location(uri).id());
            return source.connection().cloud()?source:null;
        }catch(IOException | IllegalArgumentException missing){return null;}
    }

    static boolean fullScan(Context c,String id){
        return c.getSharedPreferences("cloud-options",0).getBoolean(id,false);
    }

    static boolean owns(Context context, Uri uri) {
        return uri != null && ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                && authority(context).equals(uri.getAuthority()) && DocumentsContract.isTreeUri(uri);
    }

    static Uri tree(Context context, String id) {
        return DocumentsContract.buildTreeDocumentUri(authority(context), id);
    }

    static String documentId(String id, List<String> path) {
        return path.isEmpty() ? id : id + "/" + String.join("/", path);
    }

    static Location location(Uri uri) {
        String root = DocumentsContract.getTreeDocumentId(uri);
        if (!validId(root)) throw new IllegalArgumentException();
        List<String> uriPath = uri.getPathSegments();
        if (uriPath.size() == 2) return new Location(root, Collections.emptyList());
        String document = DocumentsContract.getDocumentId(uri);
        if (document.equals(root)) return new Location(root, Collections.emptyList());
        if (!document.startsWith(root + "/")) throw new IllegalArgumentException();
        List<String> path = Arrays.asList(document.substring(root.length() + 1).split("/", -1));
        if (path.stream().anyMatch(name -> !validName(name))) throw new IllegalArgumentException();
        return new Location(root, path);
    }

    private static boolean validId(String id) {
        if (id == null || id.length() != 36) return false;
        try { return UUID.fromString(id).toString().equals(id); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    static synchronized Saved remember(Context context, Connection connection, List<String> path) throws IOException {
        connection = OpenListTransport.latest(BaiduMusicTransport.latest(connection));
        if (path.stream().anyMatch(name -> !validName(name))) throw invalidAddress();
        SharedPreferences preferences = preferences(context);
        for (String id : preferences.getAll().keySet()) {
            Saved candidate;
            try { candidate = read(context, id); }
            catch (IOException unreadable) { continue; }
            Connection current = candidate.connection();
            if (current.protocol().equals(connection.protocol()) && current.endpoint().equals(connection.endpoint())
                    && (current.domain().equals(connection.domain()) || connection.musicServer())
                    && current.user().equals(connection.user())
                    && candidate.path().equals(path)) {
                Saved updated = new Saved(id, connection, frozen(path));
                write(preferences, updated);
                return updated;
            }
        }
        Saved created = new Saved(UUID.randomUUID().toString(), connection, frozen(path));
        write(preferences, created);
        return created;
    }

    static synchronized List<Saved> list(Context context) throws IOException {
        List<Saved> sources = new ArrayList<>();
        for (String id : preferences(context).getAll().keySet()) sources.add(read(context, id));
        sources.sort(java.util.Comparator.comparing(Saved::label, String.CASE_INSENSITIVE_ORDER).thenComparing(Saved::id));
        return sources;
    }

    static synchronized boolean exists(Context context, String id) {
        return validId(id) && preferences(context).contains(id);
    }

    static synchronized Saved read(Context context, String id) throws IOException {
        if (!exists(context, id)) throw new IOException(UiStrings.t("网络目录已移除"));
        Saved cached = OPEN.get(id);
        if (cached != null) return cached;
        try {
            byte[] sealed = Base64.decode(preferences(context).getString(id, ""), Base64.NO_WRAP);
            ByteBuffer packet = ByteBuffer.wrap(sealed);
            byte[] iv = new byte[12];
            packet.get(iv);
            byte[] encrypted = new byte[packet.remaining()];
            packet.get(encrypted);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, secret(), new GCMParameterSpec(128, iv));
            cipher.updateAAD(id.getBytes(StandardCharsets.UTF_8));
            JSONObject record = new JSONObject(new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8));
            Connection connection = connection(record.getString("protocol"), record.getString("endpoint"),
                    record.getString("domain"), record.getString("user"), record.getString("password"));
            JSONArray directories = record.getJSONArray("path");
            List<String> path = new ArrayList<>();
            for (int index = 0; index < directories.length(); index++) {
                String part = directories.getString(index);
                if (!validName(part)) throw invalidAddress();
                path.add(part);
            }
            Saved saved = new Saved(id, connection, frozen(path));
            OPEN.put(id, saved);
            return saved;
        } catch (GeneralSecurityException | JSONException | RuntimeException failure) {
            throw new IOException(UiStrings.t("无法读取已保存的网络目录"));
        }
    }

    static synchronized boolean forget(Context context, String id) {
        if (!validId(id) || !preferences(context).edit().remove(id).commit()) return false;
        Saved removed = OPEN.remove(id);
        if (removed != null) {
            BaiduMusicTransport.forget(removed.connection());
            OpenListTransport.forget(removed.connection());
            ServerMusicTransport.forget(removed.connection());
        }
        CloudAudioBuffer.forget(id);
        OfflineMusic.forget(context,id);
        context.getSharedPreferences("cloud-options",0).edit().remove(id).remove("offline."+id).apply();
        return true;
    }

    static synchronized void rotate(Context context, Connection value) throws IOException {
        if (context == null) return;
        SharedPreferences preferences = preferences(context);
        for (String id : preferences.getAll().keySet()) {
            Saved source;
            try { source = read(context,id); } catch (IOException invalid) { continue; }
            var old = source.connection();
            if (value.protocol().equals(old.protocol()) && value.endpoint().equals(old.endpoint())
                    && value.user().equals(old.user()) && !old.equals(value))
                write(preferences,new Saved(id,value,source.path()));
        }
    }

    private static void write(SharedPreferences preferences, Saved source) throws IOException {
        try {
            Connection connection = source.connection();
            JSONObject record = new JSONObject().put("protocol", connection.protocol()).put("endpoint", connection.endpoint().toASCIIString())
                    .put("domain", connection.domain()).put("user", connection.user()).put("password", connection.password())
                    .put("path", new JSONArray(source.path()));
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secret());
            cipher.updateAAD(source.id().getBytes(StandardCharsets.UTF_8));
            byte[] body = cipher.doFinal(record.toString().getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            if (iv.length != 12) throw new GeneralSecurityException();
            String sealed = Base64.encodeToString(ByteBuffer.allocate(iv.length + body.length).put(iv).put(body).array(), Base64.NO_WRAP);
            if (!preferences.edit().putString(source.id(), sealed).commit()) throw new IOException();
            OPEN.put(source.id(), source);
        } catch (GeneralSecurityException | JSONException | IOException | RuntimeException failure) {
            throw new IOException(UiStrings.t("无法保存网络目录"));
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static List<String> frozen(List<String> path) {
        return Collections.unmodifiableList(new ArrayList<>(path));
    }

    private static SecretKey secret() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(KEY, null) instanceof SecretKey existing) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
