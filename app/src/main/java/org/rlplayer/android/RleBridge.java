package org.rlplayer.android;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local RLE (EarLab / 人工耳) docking interface for RLPlayer-Android.
 * Supports:
 * 1) Loopback HTTP API on http://127.0.0.1:8899 matching PC RLPlayer 3.6.23:
 *    - GET  /api/ping
 *    - GET  /api/workbench/profiles
 *    - GET  /api/workbench/eqpresets
 *    - POST /api/workbench/eqpresets (action=save&slotId=1..8&name=...&source=rle&peq=<json>&apply=0|1)
 *    - POST /api/workbench/apply     (slotId=1..8 or peq=<json>)
 * 2) Android Intent / DeepLink docking:
 *    - Action: org.rlplayer.android.action.IMPORT_RLE_EQ
 *    - URI:    rlplayer://eq/import?name=...&slot=1..8&apply=1&peq=<json-or-apo>
 */
final class RleBridge {
    static final int PORT = 8899;
    static final String PREF_ENABLED = "rle_bridge_enabled";
    static final String ACTION_IMPORT_RLE_EQ = "org.rlplayer.android.action.IMPORT_RLE_EQ";

    interface Host {
        Context context();
        int activeBank();
        StudioBank bankSettings(int slot);
        String bankTitle(int slot);
        void saveRleEqPreset(int slotZeroBased, String label, JSONObject effects, boolean applyNow, String source);
        void applyRleDirect(JSONObject effects, boolean headphone, String label);
    }

    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService workers;

    RleBridge(Host host) {
        this.host = host;
    }

    static boolean isEnabled(Context context) {
        return context.getSharedPreferences("rlplayer", Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, true);
    }

    static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences("rlplayer", Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, enabled).apply();
    }

    synchronized boolean isListening() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    synchronized void syncState() {
        if (isEnabled(host.context())) start();
        else stop();
    }

    synchronized void start() {
        if (running) return;
        running = true;
        workers = Executors.newCachedThreadPool();
        acceptThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"));
                while (running && !serverSocket.isClosed()) {
                    Socket client = serverSocket.accept();
                    ExecutorService pool = workers;
                    if (pool != null && !pool.isShutdown()) {
                        pool.execute(() -> handleClient(client));
                    } else {
                        closeQuietly(client);
                    }
                }
            } catch (IOException ignored) {
                // Socket closed or port temporarily occupied
            } finally {
                running = false;
            }
        }, "RleBridge-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) {}
            serverSocket = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        acceptThread = null;
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(3000);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0].toUpperCase(Locale.ROOT) : "GET";
            String rawTarget = parts.length > 1 ? parts[1] : "/";
            int qIndex = rawTarget.indexOf('?');
            String path = qIndex >= 0 ? rawTarget.substring(0, qIndex) : rawTarget;
            String query = qIndex >= 0 ? rawTarget.substring(qIndex + 1) : "";

            int contentLength = 0;
            String contentType = "";
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String val = line.substring(colon + 1).trim();
                    if ("content-length".equals(name)) {
                        try { contentLength = Math.max(0, Math.min(256 * 1024, Integer.parseInt(val))); }
                        catch (NumberFormatException ignored) {}
                    } else if ("content-type".equals(name)) {
                        contentType = val.toLowerCase(Locale.ROOT);
                    }
                }
            }

            if ("OPTIONS".equals(method)) {
                writeResponse(socket.getOutputStream(), 204, "{}");
                return;
            }

            byte[] bodyBytes = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(bodyBytes, read, contentLength - read);
                if (n < 0) break;
                read += n;
            }
            String body = new String(bodyBytes, 0, read, StandardCharsets.UTF_8);
            JSONObject response = dispatch(method, path, query, contentType, body);
            writeResponse(socket.getOutputStream(), response.optBoolean("ok", false) ? 200 : 400, response.toString());
        } catch (Exception e) {
            try {
                writeResponse(socket.getOutputStream(), 500, new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage())).toString());
            } catch (Exception ignored) {}
        } finally {
            closeQuietly(socket);
        }
    }

    private JSONObject dispatch(String method, String path, String query, String contentType, String body) throws JSONException {
        if ("/api/ping".equals(path)) {
            return new JSONObject()
                    .put("ok", true)
                    .put("app", "RLPlayer-Android")
                    .put("version", BuildConfig.VERSION_NAME)
                    .put("eqSlots", EqSlots.COUNT)
                    .put("banks", StudioScreen.BANKS.length);
        }
        if ("/api/workbench/profiles".equals(path)) {
            JSONArray slots = new JSONArray();
            int active = Math.max(0, Math.min(StudioScreen.BANKS.length - 1, host.activeBank()));
            for (int i = 0; i < StudioScreen.BANKS.length; i++) {
                StudioBank b = host.bankSettings(i);
                slots.put(new JSONObject()
                        .put("id", StudioScreen.BANKS[i])
                        .put("name", host.bankTitle(i))
                        .put("volumeDb", b.effects.optDouble("volumeDb", 0))
                        .put("eqSlotId", b.effects.optInt("eqSlotId", 0))
                        .put("eqSlotName", b.effects.optString("eqSlotName", "")));
            }
            return new JSONObject()
                    .put("ok", true)
                    .put("active", StudioScreen.BANKS[active])
                    .put("slots", slots);
        }
        if ("/api/workbench/eqpresets".equals(path) && "GET".equals(method)) {
            EqSlots store = new EqSlots(host.context());
            JSONArray arr = new JSONArray();
            for (int i = 0; i < EqSlots.COUNT; i++) {
                String title = store.title(i);
                boolean empty = !store.has(i);
                JSONObject item = new JSONObject()
                        .put("id", Integer.toString(i + 1))
                        .put("slot", i)
                        .put("name", empty ? "" : title)
                        .put("source", empty ? "" : store.source(i))
                        .put("empty", empty);
                if (!empty) {
                    JSONObject raw = store.readRaw(i);
                    if (raw != null) item.put("peq", toEarLabPeqJson(raw));
                }
                arr.put(item);
            }
            return new JSONObject().put("ok", true).put("slots", arr);
        }
        if ("/api/workbench/eqpresets".equals(path) && "POST".equals(method)) {
            Map<String, String> params = parseParams(query, contentType, body);
            String peqRaw = params.get("peq");
            JSONObject jsonBody = contentType.contains("application/json") && body.trim().startsWith("{") ? new JSONObject(body) : null;
            if ((peqRaw == null || peqRaw.isEmpty()) && jsonBody != null) {
                peqRaw = jsonBody.has("peq") ? jsonBody.opt("peq").toString() : body;
            }
            if (peqRaw == null || peqRaw.trim().isEmpty()) {
                return new JSONObject().put("ok", false).put("error", "Missing peq payload");
            }
            EqPresetText parsed = EqPresetText.parse(peqRaw);
            String slotStr = firstNonEmpty(params.get("slotId"), params.get("id"),
                    jsonBody != null ? jsonBody.optString("slotId", jsonBody.optString("id", "1")) : "1");
            int slotZero = parseSlotIndex(slotStr);
            String name = firstNonEmpty(params.get("name"),
                    jsonBody != null ? jsonBody.optString("name", "") : "",
                    "RLE-" + (slotZero + 1));
            String source = firstNonEmpty(params.get("source"),
                    jsonBody != null ? jsonBody.optString("source", "rle") : "rle", "rle");
            boolean applyNow = parseBool(firstNonEmpty(params.get("apply"),
                    jsonBody != null ? jsonBody.optString("apply", "1") : "1", "1"));
            JSONObject effects = toEffectsLayer(parsed);
            main.post(() -> host.saveRleEqPreset(slotZero, name, effects, applyNow, source));
            return new JSONObject()
                    .put("ok", true)
                    .put("id", Integer.toString(slotZero + 1))
                    .put("name", name)
                    .put("bands", parsed.bands.size())
                    .put("preamp", parsed.preampDb)
                    .put("applied", applyNow);
        }
        if ("/api/workbench/apply".equals(path) && "POST".equals(method)) {
            Map<String, String> params = parseParams(query, contentType, body);
            JSONObject jsonBody = contentType.contains("application/json") && body.trim().startsWith("{") ? new JSONObject(body) : null;
            boolean headphone = parseBool(firstNonEmpty(params.get("headphone"),
                    jsonBody != null ? jsonBody.optString("headphone", "0") : "0", "0"));
            String peqRaw = firstNonEmpty(params.get("peq"),
                    jsonBody != null && jsonBody.has("peq") ? jsonBody.opt("peq").toString() : "", "");
            if (!peqRaw.isEmpty()) {
                EqPresetText parsed = EqPresetText.parse(peqRaw);
                String name = firstNonEmpty(params.get("name"),
                        jsonBody != null ? jsonBody.optString("name", "") : "", "RLE 校准曲线");
                JSONObject effects = toEffectsLayer(parsed);
                main.post(() -> host.applyRleDirect(effects, headphone, name));
                return new JSONObject().put("ok", true).put("bands", parsed.bands.size()).put("headphone", headphone);
            }
            int slotZero = parseSlotIndex(firstNonEmpty(params.get("slotId"), params.get("id"), "1"));
            EqSlots store = new EqSlots(host.context());
            JSONObject raw = store.readRaw(slotZero);
            if (raw == null) return new JSONObject().put("ok", false).put("error", "Slot is empty");
            String name = store.title(slotZero);
            main.post(() -> host.applyRleDirect(raw, headphone, name));
            return new JSONObject().put("ok", true).put("slot", slotZero + 1).put("name", name);
        }
        return new JSONObject().put("ok", false).put("error", "Unknown endpoint: " + path);
    }

    static boolean importFromIntent(MainActivity host, Intent intent) {
        if (host == null || intent == null) return false;
        String action = intent.getAction();
        Uri data = intent.getData();
        boolean isRleAction = ACTION_IMPORT_RLE_EQ.equals(action);
        boolean isRleUri = data != null && "rlplayer".equalsIgnoreCase(data.getScheme())
                && "eq".equalsIgnoreCase(data.getHost());
        if (!isRleAction && !isRleUri) return false;

        String peq = firstNonEmpty(intent.getStringExtra("peq"), intent.getStringExtra("json"),
                intent.getStringExtra("text"), data != null ? data.getQueryParameter("peq") : null, "");
        String name = firstNonEmpty(intent.getStringExtra("name"),
                data != null ? data.getQueryParameter("name") : null, "RLE 移动校准");
        int slotZero = parseSlotIndex(firstNonEmpty(
                intent.hasExtra("slot") ? Integer.toString(intent.getIntExtra("slot", 1)) : intent.getStringExtra("slotId"),
                data != null ? data.getQueryParameter("slot") : null, "1"));
        boolean headphone = intent.getBooleanExtra("headphone",
                data != null && "1".equals(data.getQueryParameter("headphone")));
        boolean apply = intent.getBooleanExtra("apply",
                data == null || !"0".equals(data.getQueryParameter("apply")));

        if (peq.isEmpty() && data != null && "content".equalsIgnoreCase(data.getScheme())) {
            EqImport.preview(host, data, (bank, result) -> {
                StudioBank current = host.studioSettings(bank);
                try {
                    JSONObject updated = new EqSlots(host).load(slotZero, current.effects);
                    host.saveRleEqPreset(slotZero, name, toEffectsLayer(result.parsed), apply, "rle");
                } catch (Exception e) {
                    host.saveImportedBank(bank, result.headphoneEffects(current.effects) == null ? current :
                            current.withPcm(current.multiplier, current.preset, current.effects));
                }
            });
            return true;
        }
        if (peq.isEmpty()) {
            host.toast(UiStrings.t("未收到 RLE 均衡器参数"));
            host.navigate(MainActivity.EFFECTS);
            return true;
        }
        try {
            EqPresetText parsed = EqPresetText.parse(peq);
            JSONObject layer = toEffectsLayer(parsed);
            if (headphone) {
                host.applyRleDirect(layer, true, name);
            } else {
                host.saveRleEqPreset(slotZero, name, layer, apply, "rle");
            }
            host.navigate(MainActivity.EFFECTS);
        } catch (Exception e) {
            host.toast(UiStrings.f("RLE 参数解析失败：%1$s", String.valueOf(e.getMessage())));
        }
        return true;
    }

    static JSONObject toEffectsLayer(EqPresetText parsed) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("eqPreampDb", parsed.preampDb);
        JSONArray eq = new JSONArray();
        for (EqPresetText.Band b : parsed.bands) {
            eq.put(new JSONObject()
                    .put("enabled", true)
                    .put("type", b.type)
                    .put("hz", b.hz)
                    .put("db", b.db)
                    .put("q", b.q));
        }
        out.put("eq", eq);
        return out;
    }

    static JSONObject toEarLabPeqJson(JSONObject effects) throws JSONException {
        JSONObject peq = new JSONObject();
        JSONArray bandsOut = new JSONArray();
        JSONArray eq = effects == null ? null : effects.optJSONArray("eq");
        peq.put("bypass", eq == null || eq.length() == 0 ? 1 : 0);
        peq.put("preamp", effects == null ? 0.0 : effects.optDouble("eqPreampDb", 0.0));
        if (eq != null) {
            for (int i = 0; i < eq.length(); i++) {
                JSONObject b = eq.optJSONObject(i);
                if (b == null) continue;
                bandsOut.put(new JSONObject()
                        .put("i", i + 1)
                        .put("on", b.optBoolean("enabled", true))
                        .put("type", b.optString("type", "PK"))
                        .put("freq", b.optDouble("hz", 1000))
                        .put("gain", b.optDouble("db", 0))
                        .put("q", b.optDouble("q", 1)));
            }
        }
        peq.put("bands", bandsOut);
        return peq;
    }

    static void copySpecToClipboard(Context context) {
        String spec = "RLPlayer Android RLE Docking API\n"
                + "1) HTTP (localhost): http://127.0.0.1:" + PORT + "\n"
                + "   GET  /api/ping\n"
                + "   GET  /api/workbench/profiles\n"
                + "   GET  /api/workbench/eqpresets\n"
                + "   POST /api/workbench/eqpresets  {slotId:\"1..8\", name:\"...\", source:\"rle\", apply:true, peq:{preamp, bands:[{i,on,type,freq,gain,q}]}}\n"
                + "   POST /api/workbench/apply      {slotId:\"1..8\" or peq:{...}, headphone:false}\n"
                + "2) Android Intent: " + ACTION_IMPORT_RLE_EQ + "\n"
                + "   Extras: peq (String JSON/APO), name (String), slot (1..8), apply (boolean), headphone (boolean)\n"
                + "3) DeepLink: rlplayer://eq/import?name=...&slot=1&apply=1&peq=<url-encoded>";
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("RLPlayer RLE API", spec));
    }

    private static int parseSlotIndex(String raw) {
        try {
            int val = Integer.parseInt(raw.trim());
            if (val >= 1 && val <= EqSlots.COUNT) return val - 1;
            if (val == 0) return 0;
        } catch (Exception ignored) {}
        return 0;
    }

    private static boolean parseBool(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v);
    }

    private static String firstNonEmpty(String... values) {
        if (values == null) return "";
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private static Map<String, String> parseParams(String query, String contentType, String body) {
        Map<String, String> map = new HashMap<>();
        parseForm(query, map);
        if (contentType != null && contentType.contains("application/x-www-form-urlencoded")) {
            parseForm(body, map);
        }
        return map;
    }

    private static void parseForm(String raw, Map<String, String> out) {
        if (raw == null || raw.isEmpty()) return;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                out.put(k, v);
            } catch (Exception ignored) {}
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1, cur;
        while ((cur = in.read()) != -1) {
            if (cur == '\n') break;
            if (cur != '\r') buf.write(cur);
            prev = cur;
            if (buf.size() > 16384) break;
        }
        if (cur == -1 && buf.size() == 0 && prev == -1) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeResponse(OutputStream out, int status, String json) throws IOException {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        String reason = status == 204 ? "No Content" : status == 200 ? "OK" : status == 400 ? "Bad Request" : "Internal Error";
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.write(payload);
        out.flush();
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }
}
