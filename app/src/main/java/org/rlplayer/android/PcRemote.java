package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

final class PcRemote {
    static final long MAX_UPLOAD = 2L * 1024 * 1024 * 1024;
    private static final int MAX_REPLY = 16 * 1024 * 1024;
    // RLPlayer 3.4.0 Web UI params()/processingSettingsParam(), plus saved SDM controls
    // accepted by rtaweb parseForm(). Volume is intentionally resolved by the PC on play.
    private static final String[] PLAY_SETTINGS = {
            "rate", "rateFamilyPolicy", "filter", "filterNx", "shaper", "gpuvendor", "loudness",
            "upnpUpsample", "upnpForceRate", "upnpRateCeiling", "cleanup", "cleanup_auto",
            "cleanup_strength", "cleanup_noise_db", "crossfeed", "crossfeed_freq", "crossfeed_level",
            "dacbits", "rgmode", "rgclip", "isp", "twostage", "buffer", "modorder", "modfamily",
            "device", "bits", "taps", "atten", "transition", "phase", "modcut", "moddith", "eq", "ir",
            "irgpu", "roomcorrauto", "ramp", "backend", "channels", "upnpdev", "trim", "sdmfilt",
            "sdmfiltnx", "directsdm", "dsdkind", "dsdconv", "dsd2stage", "oobgain", "ahmbits"
    };
    private static final java.util.Set<String> BOOLEAN_SETTINGS = new java.util.HashSet<>(java.util.Arrays.asList(
            "loudness", "upnpUpsample", "upnpForceRate", "cleanup", "cleanup_auto", "crossfeed",
            "rgclip", "isp", "irgpu", "roomcorrauto", "directsdm", "dsd2stage"
    ));
    private final String base;

    PcRemote(String address) throws Exception {
        String value = address.trim();
        if (!value.contains("://")) value = "http://" + value;
        URI uri = new URI(value);
        String scheme = uri.getScheme();
        String path = uri.getPath();
        if ((!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || (!path.isEmpty() && !path.equals("/"))
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IOException(UiStrings.t("请填写电脑的局域网地址和端口"));
        }
        int port = uri.getPort() == -1 ? 8899 : uri.getPort();
        base = new URI(scheme, null, uri.getHost(), port, null, null, null).toASCIIString();
    }

    String address() { return base; }

    JSONObject status() throws Exception {
        return status(8000);
    }

    private JSONObject status(int timeout) throws Exception {
        JSONObject response = request("/api/status", null, null, timeout);
        if (!response.has("playing") || !response.has("paused")) {
            throw new IOException(UiStrings.t("电脑返回了不兼容的播放状态"));
        }
        return response;
    }

    JSONObject awaitStatus(Predicate<JSONObject> expected, long timeoutMillis) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        JSONObject last = null;
        for (;;) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0 && last != null) return last;
            try {
                last = status((int) Math.max(1, remaining));
            } catch (java.net.SocketTimeoutException ex) {
                if (last == null) throw ex;
                return last;
            }
            if (expected.test(last)) return last;
            remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) return last;
            Thread.sleep(Math.min(125, remaining));
        }
    }

    static Predicate<JSONObject> matchingTrack(JSONObject queue, int index) {
        String file = queue.optJSONArray("items").optString(index);
        JSONArray cues = queue.optJSONArray("cues");
        JSONArray cue = cues == null ? null : cues.optJSONArray(index);
        double start = cue == null ? -1 : cue.optDouble(0, -1);
        return status -> {
            String current = status.optString("current");
            double actualStart = status.optDouble("cueStart", -1);
            return status.optBoolean("playing") && !status.optBoolean("paused")
                    && current.replace('/', '\\').equalsIgnoreCase(file.replace('/', '\\'))
                    && Math.abs(actualStart - start) < 0.0001;
        };
    }

    JSONObject queue() throws Exception {
        JSONObject response = request("/api/queue", null, null);
        response.getJSONArray("items");
        return response;
    }

    JSONObject handoffQueue() throws Exception {
        return request("/api/queue", null, null, 2500);
    }

    JSONObject handoffStatus() throws Exception { return status(1500); }

    void seekForHandoff(double fraction) throws Exception {
        JSONObject response = request("/api/seek?pos=" + fraction, "", null, 1500);
        if (response.optBoolean("upnp") || response.optBoolean("skipped")) {
            throw new IOException(UiStrings.t("电脑当前使用其他接收端"));
        }
    }

    void resumeForHandoff() throws Exception {
        JSONObject response = request("/api/pause?on=0", "", null, 1500);
        if (response.optBoolean("upnp")) throw new IOException(UiStrings.t("电脑当前使用其他接收端"));
    }

    void play(JSONObject queue, int index) throws Exception {
        String file = queue.getJSONArray("items").getString(index);
        String form = "file=" + encode(file) + "&queueIndex=" + index;
        JSONArray cues = queue.optJSONArray("cues");
        JSONArray cue = cues == null ? null : cues.optJSONArray(index);
        if (cues != null && cue == null) throw new IOException(UiStrings.t("电脑队列缺少该曲的分轨信息"));
        if (cue != null) {
            double start = cue.getDouble(0);
            double end = cue.getDouble(1);
            if (Double.isFinite(start) && start >= 0
                    && (end == -1 || (Double.isFinite(end) && end > start))) {
                form += "&cue_start=" + start + "&cue_end=" + end;
            } else if (start != -1 || end != -1) {
                throw new IOException(UiStrings.t("电脑返回了无效的分轨区间"));
            }
        }
        request("/api/play", form + playbackSettings(), null);
    }

    private String playbackSettings() throws Exception {
        try {
            JSONObject settings = request("/api/settings", null, null).getJSONObject("kv");
            return playbackSettingsForm(settings);
        } catch (Exception ex) {
            throw new IOException(UiStrings.t("本次播放已取消。无法读取或核对电脑播放设置，请重试。"), ex);
        }
    }

    static String playbackSettingsForm(JSONObject settings) throws Exception {
        if (settings.has("volume")) {
            String volume = settings.getString("volume");
            if (!volume.matches("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")) {
                throw new IOException(UiStrings.t("电脑保存的音量格式无效"));
            }
            double db = Double.parseDouble(volume);
            if (!Double.isFinite(db) || db < -120 || db > 20) throw new IOException(UiStrings.t("电脑保存的音量超出范围"));
        }
        StringBuilder form = new StringBuilder();
        for (String key : PLAY_SETTINGS) {
            if (!settings.has(key)) {
                if (key.equals("rate")) append(form, key, "src");
                continue;
            }
            String value = settings.getString(key);
            if (BOOLEAN_SETTINGS.contains(key)) value = checkbox(value, key);
            if (key.equals("shaper") && value.equals("Shaped")) value = "shaped";
            if (key.equals("backend") && value.isEmpty()) continue;
            if (key.equals("rate") && value.isEmpty()) value = "src";
            append(form, key, value);
        }
        if (settings.has("dsd")) {
            String mode = settings.getString("dsd");
            if (mode.matches("(nat|dop)[0-9]{1,4}")) {
                append(form, "dsd", mode.substring(3));
                append(form, "dsdnative", mode.startsWith("nat") ? "1" : "0");
            } else if (mode.matches("[0-9]{1,4}")) {
                append(form, "dsd", mode);
                if (settings.has("dsdnative")) append(form, "dsdnative",
                        checkbox(settings.getString("dsdnative"), "dsdnative"));
            } else {
                throw new IOException(UiStrings.t("无法识别电脑保存的 DSD 输出模式"));
            }
        } else if (settings.has("dsdnative")) {
            append(form, "dsdnative", checkbox(settings.getString("dsdnative"), "dsdnative"));
        }
        return form.toString();
    }

    private static String checkbox(String value, String key) throws IOException {
        if (value.equals("1") || value.equals("true")) return "1";
        if (value.equals("0") || value.equals("false")) return "0";
        throw new IOException(UiStrings.f("无法识别电脑保存的开关 · %1$s", key));
    }

    private static void append(StringBuilder form, String key, String value) throws Exception {
        form.append('&').append(key).append('=').append(encode(value));
    }

    void pause(boolean paused) throws Exception {
        request("/api/pause?on=" + (paused ? 1 : 0), "", null);
    }

    void stop() throws Exception { request("/api/stop", "", null); }

    String upload(File file, String name) throws Exception {
        long size = file.length();
        if (size <= 0 || size > MAX_UPLOAD) throw new IOException(UiStrings.t("文件大小超出传歌范围"));
        JSONObject response = request("/api/upload?name=" + encode(name), null, file);
        String path = response.getString("path");
        if (path.isEmpty() || response.getLong("size") != size) {
            throw new IOException(UiStrings.t("电脑返回的文件路径或大小无法核验"));
        }
        return path;
    }

    void add(String path) throws Exception { request("/api/add", "file=" + encode(path), null); }

    private JSONObject request(String endpoint, String form, File upload) throws Exception {
        return request(endpoint, form, upload, upload == null ? 8000 : 30000);
    }

    private JSONObject request(String endpoint, String form, File upload, int timeout) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(base + endpoint).openConnection(Proxy.NO_PROXY);
        try {
            connection.setConnectTimeout(Math.min(4000, timeout));
            connection.setReadTimeout(timeout);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Connection", "close");
            if (form != null || upload != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                byte[] body = form == null ? null : form.getBytes(StandardCharsets.UTF_8);
                if (upload == null) {
                    connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                    connection.setFixedLengthStreamingMode(body.length);
                } else {
                    connection.setRequestProperty("Content-Type", "application/octet-stream");
                    connection.setFixedLengthStreamingMode(upload.length());
                }
                try (OutputStream output = connection.getOutputStream()) {
                    if (upload == null) output.write(body);
                    else try (InputStream input = new FileInputStream(upload)) {
                        copy(input, output, MAX_UPLOAD);
                    }
                }
            }
            int code = connection.getResponseCode();
            try (InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                if (input == null) throw new IOException(UiStrings.f("电脑请求失败（HTTP %1$s）", code));
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                copy(input, output, MAX_REPLY);
                JSONObject json;
                try {
                    json = new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
                } catch (org.json.JSONException ex) {
                    throw new IOException(UiStrings.f("电脑返回了不兼容的响应（HTTP %1$s）", code), ex);
                }
                if (code != 200 || !json.optBoolean("ok")) {
                    throw new IOException(json.optString("error", UiStrings.f("电脑拒绝请求（HTTP %1$s）", code)));
                }
                return json;
            }
        } finally {
            connection.disconnect();
        }
    }

    static void copy(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long size = 0;
        for (int count; (count = input.read(buffer)) != -1; ) {
            if (Thread.currentThread().isInterrupted()) throw new IOException(UiStrings.t("操作已取消"));
            size += count;
            if (size > limit) throw new IOException(UiStrings.t("数据超出处理上限"));
            output.write(buffer, 0, count);
        }
    }

    private static String encode(String value) throws Exception {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }
}
