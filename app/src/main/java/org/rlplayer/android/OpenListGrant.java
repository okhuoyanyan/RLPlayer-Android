package org.rlplayer.android;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;

/** Parses only a user-supplied result. A callback is data and is never opened. */
final class OpenListGrant {
    private static final Pattern LABEL = Pattern.compile(
            "^(访问令牌值?|访问\\s*token|access[ _-]*token|刷新令牌值?|刷新\\s*token|refresh[ _-]*token)"
            + "(?:\\s*(?:[（(](access|refresh)[ _-]*token[)）]|/\\s*(access|refresh)[ _-]*token))?"
            + "(?=$|\\s|[：:=])\\s*(?:[：:=]\\s*)?(.*)$", Pattern.CASE_INSENSITIVE);

    private final String vendor;
    private String refresh = "", access = "";

    private OpenListGrant(String vendor) { this.vendor = vendor; }
    String refresh() { return refresh; }
    String access() { return access; }

    static OpenListGrant parse(String vendor, String input, String extraAccess) throws IOException {
        if (!("baidu".equals(vendor) || "115".equals(vendor) || "123".equals(vendor)
                || "google".equals(vendor) || "onedrive".equals(vendor)))
            throw new IOException("该网盘不支持 OpenList 在线授权");
        if (input == null || input.length() > 12000 || extraAccess == null || extraAccess.length() > 10000)
            throw invalid();
        OpenListGrant grant = new OpenListGrant(vendor);
        String text = input.trim();
        if (text.matches("(?i)https://api\\.oplist\\.org/#[A-Za-z0-9+/_=%-]+")) {
            String decoded;
            try {
                String part = new URI(text).getFragment().replace('-', '+').replace('_', '/');
                byte[] bytes = Base64.getDecoder().decode(part);
                decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (Exception unable) { throw invalid(); }
            grant.json(decoded.trim());
        } else if (text.startsWith("{")) grant.json(text);
        else grant.lines(text);
        if (!extraAccess.trim().isEmpty()) grant.set(true, extraAccess);
        if (grant.refresh.isEmpty()) throw new IOException("缺少刷新令牌，请重新复制授权结果");
        if ("115".equals(vendor) && grant.access.isEmpty())
            throw new IOException("115 网盘还需要访问令牌，请粘贴完整结果或单独填写");
        return grant;
    }

    private static IOException invalid() {
        // URL and JSON parser exceptions may contain the entire input.
        return new IOException("授权结果格式有误，请重新复制 OpenList 官方授权结果");
    }
    private static boolean empty(String s) {
        return s.isEmpty() || s.matches("(?i)undefined|null|none|nil|n/a|nan|-");
    }
    private void match(String name) throws IOException {
        if (!vendor.equals(name)) throw new IOException("授权结果与所选网盘不符，请核对网盘名称");
    }
    private void set(boolean isAccess, String value) throws IOException {
        String s = value.trim();
        if (empty(s)) return;
        if (!s.matches("[A-Za-z0-9._~+/=-]{6,10000}")) throw invalid();
        if (s.startsWith("121.") || s.startsWith("122.")) {
            match("baidu");
            if (isAccess != s.startsWith("121."))
                throw new IOException("访问令牌与刷新令牌填反了，请核对");
        }
        if (!(isAccess ? access : refresh).isEmpty()) throw new IOException("重复填写了令牌，请只保留一份");
        if (isAccess) access = s;
        else refresh = s;
    }
    private static String name(String s) {
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "百度网盘", "百度云盘", "baidu netdisk", "baidu", "baiduyun_go", "baiduyun" -> "baidu";
            case "115 网盘", "115网盘", "115云盘", "115 cloud", "115", "115cloud_go", "115cloud" -> "115";
            case "123 云盘", "123云盘", "123网盘", "123 cloud", "123", "123cloud_oa", "123cloud" -> "123";
            case "microsoft onedrive", "onedrive", "onedrive_pr", "onedrive_go" -> "onedrive";
            case "谷歌云盘", "谷歌网盘", "google drive", "google", "googleui_go", "googleui" -> "google";
            default -> "";
        };
    }

    // The official result is a flat object. Check duplicate keys even on Android,
    // whose JSONObject would silently accept the last value.
    private void json(String text) throws IOException {
        try {
            JSONTokener t = new JSONTokener(text);
            if (text.indexOf('\0') >= 0 || t.nextClean() != '{') throw invalid();
            JSONObject data = new JSONObject();
            for (;;) {
                if (t.nextClean() != '"') throw invalid();
                String k = t.nextString('"');
                if (data.has(k) || t.nextClean() != ':') throw invalid();
                char first = t.nextClean();
                if (first == '[' || first == '{' || first == 0) throw invalid();
                t.back();
                data.put(k, t.nextValue());
                char end = t.nextClean();
                if (end == '}') break;
                if (end != ',') throw invalid();
            }
            if (t.nextClean() != 0 || !empty(field(data, "message_err"))) throw invalid();
            Object server = data.opt("server_use");
            if (server != null && !Boolean.TRUE.equals(server) && !"true".equals(server))
                throw new IOException("请在授权页选择使用 OpenList 提供的参数");
            for (String key : new String[]{"driver_txt","driver","issuer","provider"}) {
                String id = field(data, key);
                if (!empty(id)) match(name(id));
            }
            String region = field(data, "region");
            if (!empty(region) && !("onedrive".equals(vendor) && "global".equals(region)))
                throw new IOException("此区域不能使用 OpenList 在线授权");
            set(true, field(data, "access_token"));
            set(false, field(data, "refresh_token"));
        } catch (JSONException | IllegalArgumentException malformed) { throw invalid(); }
    }
    private static String field(JSONObject data, String key) throws IOException {
        if (data.isNull(key)) return "";
        if (!(data.opt(key) instanceof String s)) throw invalid();
        return s.trim();
    }

    private void lines(String text) throws IOException {
        ArrayList<String> lines = new ArrayList<>();
        for (String line : text.split("[\\r\\n]+")) if (!line.trim().isEmpty()) lines.add(line.trim());
        ArrayList<String> bare = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String provider = name(line);
            if (!provider.isEmpty()) { match(provider); continue; }
            var m = LABEL.matcher(line);
            if (m.matches()) {
                String key = m.group(1).toLowerCase(Locale.ROOT);
                boolean isAccess = key.startsWith("访问") || key.startsWith("access");
                String alias = m.group(2) == null ? m.group(3) : m.group(2);
                if (alias != null && isAccess != "access".equalsIgnoreCase(alias)) throw invalid();
                String value = m.group(4);
                if (value.isEmpty()) {
                    if (++i == lines.size()) throw invalid();
                    value = lines.get(i);
                }
                set(isAccess, value);
            } else if (!empty(line)) bare.add(line);
        }
        if (bare.size() > 2) throw invalid();
        if (bare.size() == 2) {
            boolean reversed = bare.get(0).startsWith("122.") && bare.get(1).startsWith("121.");
            set(!reversed, bare.get(0));
            set(reversed, bare.get(1));
        } else if (bare.size() == 1) {
            String value = bare.get(0);
            set(value.startsWith("121.") || !refresh.isEmpty(), value);
        }
    }
}
