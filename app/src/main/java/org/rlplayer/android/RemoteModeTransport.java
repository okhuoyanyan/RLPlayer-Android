package org.rlplayer.android;

import android.net.Network;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;

final class RemoteModeTransport {
    static final String API = "/api/mobile/v1";
    private static final int MAX_JSON_BYTES = 2 * 1024 * 1024;
    private static final int MAX_COVER_BYTES = 8 * 1024 * 1024;

    static String address(String input) {
        String value = input == null ? "" : input.trim();
        if (!value.contains("://")) {
            String literal = value.matches("[0-9.]+(?::[0-9]+)?/?") ? value.split("[:/]", 2)[0] : "";
            value = (localLiteral(literal) ? "http://" : "https://") + value;
        }
        URI parsed;
        try { parsed = URI.create(value); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException(UiStrings.t("电脑地址格式有误")); }
        String scheme = parsed.getScheme().toLowerCase(Locale.ROOT);
        String host = parsed.getHost();
        if (host == null || parsed.getUserInfo() != null || parsed.getRawQuery() != null
                || parsed.getFragment() != null || !(parsed.getPath().isEmpty() || parsed.getPath().equals("/"))
                || parsed.getPort() == 0 || parsed.getPort() > 65535
                || !("http".equals(scheme) || "https".equals(scheme)))
            throw new IllegalArgumentException(UiStrings.t("请输入电脑 IP 与端口或 HTTPS 地址"));
        if ("http".equals(scheme) && !localLiteral(host))
            throw new IllegalArgumentException(UiStrings.t("明文 HTTP 仅允许局域网数字 IP，域名请使用 HTTPS"));
        return scheme + "://" + host.toLowerCase(Locale.ROOT) + (parsed.getPort() < 0 ? "" : ":" + parsed.getPort());
    }

    private static boolean localLiteral(String host) {
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        String[] parts = host.split("\\.");
        for (String part : parts) {
            if (Integer.parseInt(part) > 255 || (part.length() > 1 && part.charAt(0) == '0')) return false;
        }
        int first = Integer.parseInt(parts[0]), second = Integer.parseInt(parts[1]);
        return first == 10 || first == 127 || (first == 192 && second == 168)
                || (first == 172 && second >= 16 && second <= 31) || (first == 169 && second == 254);
    }

    static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (java.io.UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    static JSONObject json(String origin, String method, String path, String token, JSONObject form) throws Exception {
        return json(null, origin, method, path, token, form);
    }

    static JSONObject json(Network network, String origin, String method, String path, String token, JSONObject form) throws Exception {
        return new JSONObject(new String(exchange(network, origin, method, path, token, form, MAX_JSON_BYTES),
                StandardCharsets.UTF_8));
    }

    static byte[] cover(Network network, String origin, String token, String id) throws Exception {
        return exchange(network, origin, "GET", "/cover?id=" + encode(id), token, null, MAX_COVER_BYTES);
    }

    static byte[] portrait(Network network, String origin, String token, String id) throws Exception {
        return exchange(network, origin, "GET", "/artist/image?id=" + encode(id), token, null, MAX_COVER_BYTES);
    }

    static byte[] mediaPreview(Network network, String origin, String token, String id, String choice) throws Exception {
        return exchange(network, origin, "GET", "/media/preview?id=" + encode(id) + "&choice=" + encode(choice),
                token, null, MAX_COVER_BYTES);
    }

    static HttpURLConnection source(Network network, String origin, String token, String id, boolean head)
            throws IOException {
        if (token == null || token.isEmpty() || !RemoteLibraryAudio.validTrackId(id))
            throw new IllegalArgumentException("Invalid paired library audio request");
        HttpURLConnection connection = open(network, origin, head ? "HEAD" : "GET", "/source?id=" + encode(id), token);
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setReadTimeout(25_000);
        return connection;
    }

    private static HttpURLConnection open(Network network, String origin, String method, String path, String token)
            throws IOException {
        var url = URI.create(address(origin) + API + path).toURL();
        HttpURLConnection connection = (HttpURLConnection) (network == null
                ? url.openConnection(java.net.Proxy.NO_PROXY) : network.openConnection(url, java.net.Proxy.NO_PROXY));
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(2500);
        connection.setReadTimeout(4000);
        connection.setUseCaches(false);
        connection.setRequestMethod(method);
        if (token != null && !token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
        return connection;
    }

    static JSONObject rtaNet(Network network, String origin, String operation, String token, byte[] payload) throws Exception {
        return audio(network, origin, operation, token, payload, false);
    }

    static JSONObject rlNet(Network network, String origin, String operation, String token, byte[] payload) throws Exception {
        return audio(network, origin, operation, token, payload, true);
    }

    private static JSONObject audio(Network network, String origin, String operation, String token, byte[] payload,
                                    boolean modern) throws Exception {
        String allowed = modern ? "start|frames|status|stop|pause|resume|capabilities(?:\\?rate=[0-9]{4,7})?"
                : "start|frames|status|stop";
        if (!operation.matches(allowed) || token == null || token.isEmpty()
                || (payload != null && payload.length > ("frames".equals(operation) ? RlNetFrames.BATCH_MAX : RlNetFrames.HEADER)))
            throw new IllegalArgumentException("Invalid paired RLNet request");
        return new JSONObject(new String(exchange(network, origin, payload == null ? "GET" : "POST",
                (modern ? "/rlnet/" : "/rtanet/") + operation, token, null, payload,
                operation.startsWith("capabilities") ? MAX_JSON_BYTES : 4096), StandardCharsets.UTF_8));
    }

    private static byte[] exchange(Network network, String origin, String method, String path, String token,
                                   JSONObject form, int limit) throws Exception {
        return exchange(network, origin, method, path, token, form, null, limit);
    }

    private static byte[] exchange(Network network, String origin, String method, String path, String token,
                                   JSONObject form, byte[] binary, int limit) throws Exception {
        if (!("GET".equals(method) || "POST".equals(method)) || path == null
                || path.length() > 2048 || !path.matches("/(?:[a-z]+|artist/image|source/prepare|media/(?:options|preview|select|album|inherit)|rtanet/(?:start|frames|status|stop)|rlnet/(?:capabilities|start|frames|status|stop|pause|resume))(\\?[^#\\r\\n]*)?") || path.startsWith("/pair?"))
            throw new IllegalArgumentException(UiStrings.t("遥控请求地址无效"));
        HttpURLConnection connection = open(network, origin, method, path, token);
        try {
            if (limit == MAX_COVER_BYTES) connection.setReadTimeout(20_000);
            if ("POST".equals(method)) {
                StringBuilder fields = new StringBuilder();
                if (form != null) for (Iterator<String> keys = form.keys(); keys.hasNext();) {
                    String key = keys.next();
                    if (fields.length() > 0) fields.append('&');
                    fields.append(encode(key)).append('=').append(encode(form.getString(key)));
                }
                byte[] payload = binary != null ? binary : fields.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", binary != null ? "application/octet-stream"
                        : "application/x-www-form-urlencoded; charset=utf-8");
                connection.setFixedLengthStreamingMode(payload.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(payload); }
            }
            int status = connection.getResponseCode();
            if (status == 401 || status == 403) throw new Failure(status, "/pair".equals(path)
                    ? UiStrings.t("配对码无效或已到期，请在电脑重新生成") : UiStrings.t("配对无效或已到期"));
            if (status >= 300 && status < 400) throw new Failure(status, UiStrings.t("电脑返回了跳转，请直接输入目标地址"));
            if (status == 409 && "/studio".equals(path) && form != null && form.has("ifPeq"))
                throw new Failure(status, RemotePeq.CONFLICT);
            if (status == 409 && "/playlists".equals(path) && form != null && form.has("ifRevision"))
                throw new Failure(status, UiStrings.t("电脑歌单已变动，请按刷新后的内容重试"));
            if (status < 200 || status >= 300) {
                String explanation = "";
                try (InputStream error = connection.getErrorStream()) {
                    if (error != null) {
                        byte[] bytes = new byte[1024];
                        int count = error.read(bytes);
                        if (count > 0) explanation = new JSONObject(new String(bytes, 0, count, StandardCharsets.UTF_8))
                                .optString("error").replaceAll("[\\p{Cntrl}]", "").trim();
                    }
                } catch (org.json.JSONException ignored) { }
                throw new Failure(status, explanation.isEmpty() ? UiStrings.f("电脑拒绝请求（%1$s）", status) : explanation);
            }
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
                for (int n; (n = in.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    if (System.nanoTime() > deadline) throw new java.net.SocketTimeoutException();
                    if (n > limit - out.size()) throw new IOException(UiStrings.t("电脑回复超出大小限制"));
                    out.write(buffer, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    static final class Failure extends IOException {
        final int status;
        Failure(int status, String message) { super(message); this.status = status; }
    }
}
