package org.rlplayer.android;

import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

// Host-side contract check. Compile this file and PcRemote.java with org.json on the classpath.
public final class PcRemoteContract {
    private static final String TRACK = "C:\\音乐\\A & B.wav";
    private static final byte[] UPLOAD = {'R', 'I', 'F', 'F', 0, (byte) 255};

    public static void main(String[] args) throws Exception {
        if (args.length == 2) {
            checkPrivateWindowsInstance(Integer.parseInt(args[0]), new File(args[1]));
            return;
        }
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger step = new AtomicInteger();
        AtomicInteger settingsReads = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        server.createContext("/", exchange -> {
            try {
                if (exchange.getRequestURI().getPath().equals("/api/settings")) {
                    require(exchange.getRequestMethod().equals("GET"), "settings read only");
                    int read = settingsReads.incrementAndGet();
                    JSONObject result = new JSONObject().put("ok", true);
                    if (read <= 2) result.put("kv", new JSONObject()
                            .put("filter", "poly-sinc-tight-lp").put("filterNx", "poly-sinc-short-mp")
                            .put("rate", "192000").put("device", "USB A & B")
                            .put("shaper", "Shaped").put("dsd", "nat128").put("crossfeed", "true")
                            .put("volume", "-120").put("metaon", "1").put("srcbits", "24")
                            .put("file", "C:\\must-not-override.wav").put("queueIndex", "100")
                            .put("inmon", "1").put("rid", "must-not-redirect-track"));
                    if (read == 4) result.put("kv", new JSONObject().put("volume", "NaN"));
                    respond(exchange, 200, result);
                    return;
                }
                int index = step.incrementAndGet();
                String path = exchange.getRequestURI().getPath();
                String query = exchange.getRequestURI().getQuery();
                String method = exchange.getRequestMethod();
                byte[] body = exchange.getRequestBody().readAllBytes();
                String decoded = URLDecoder.decode(new String(body, StandardCharsets.UTF_8), StandardCharsets.UTF_8);
                JSONObject result = new JSONObject().put("ok", true);
                int code = 200;
                switch (index) {
                    case 1:
                        require(path.equals("/api/status") && method.equals("GET"), "status read");
                        result.put("playing", true).put("paused", false);
                        break;
                    case 2:
                        require(path.equals("/api/queue") && method.equals("GET"), "queue read");
                        result.put("items", new String[]{TRACK, TRACK});
                        result.put("cues", new double[][]{{1.25, 7}, {7, -1}});
                        break;
                    case 3:
                    case 4:
                        require(path.equals("/api/play") && method.equals("POST"), "play write");
                        String params = index == 3 ? "&queueIndex=0&cue_start=1.25&cue_end=7.0"
                                : "&queueIndex=1&cue_start=7.0&cue_end=-1.0";
                        require(decoded.startsWith("file=" + TRACK + params + "&"), "queue index, path, cue boundaries");
                        require(decoded.contains("&rate=192000") && decoded.contains("&filter=poly-sinc-tight-lp")
                                && decoded.contains("&filterNx=poly-sinc-short-mp") && decoded.contains("&device=USB A & B")
                                && decoded.contains("&dsd=128&dsdnative=1") && decoded.contains("&crossfeed=1")
                                && decoded.contains("&shaper=shaped"), "saved PC audio settings and display aliases");
                        for (String denied : new String[]{"volume", "metaon", "srcbits", "rid", "inmon"}) {
                            require(!decoded.contains("&" + denied + "="), "excluded key " + denied);
                        }
                        require(decoded.indexOf("&queueIndex=") == decoded.lastIndexOf("&queueIndex=")
                                && !decoded.contains("must-not-override"), "saved settings cannot override track identity");
                        break;
                    case 5:
                    case 6:
                        require(path.equals("/api/pause") && method.equals("POST")
                                && query.equals("on=" + (index == 5 ? "1" : "0")), "pause/resume write");
                        break;
                    case 7:
                        require(path.equals("/api/stop") && method.equals("POST"), "stop write");
                        break;
                    case 8:
                        require(path.equals("/api/upload") && method.equals("POST")
                                && query.equals("name=试听+&+1.wav"), "upload destination and name");
                        require(Arrays.equals(body, UPLOAD) && exchange.getRequestHeaders()
                                .getFirst("Content-Length").equals(Integer.toString(UPLOAD.length)), "complete fixed-length upload");
                        result.put("path", TRACK).put("size", body.length);
                        break;
                    case 9:
                        require(path.equals("/api/add") && method.equals("POST")
                                && decoded.equals("file=" + TRACK), "add returned path");
                        break;
                    case 10:
                        require(path.equals("/api/stop") && method.equals("POST"), "failed command");
                        result.put("ok", false).put("error", "电脑版拒绝");
                        code = 409;
                        break;
                    default:
                        throw new AssertionError("Unexpected request " + index);
                }
                respond(exchange, code, result);
            } catch (Throwable ex) {
                failure.set(ex);
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        File temp = File.createTempFile("rlplayer-protocol-", ".wav");
        try {
            PcRemote remote = new PcRemote("127.0.0.1:" + server.getAddress().getPort());
            require(remote.status().getBoolean("playing"), "status response");
            JSONObject queue = remote.queue();
            remote.play(queue, 0);
            remote.play(queue, 1);
            remote.pause(true);
            remote.pause(false);
            remote.stop();
            Files.write(temp.toPath(), UPLOAD);
            remote.add(remote.upload(temp, "试听 & 1.wav"));
            try {
                remote.stop();
                throw new AssertionError("Server error must reach caller");
            } catch (java.io.IOException ex) {
                require("电脑版拒绝".equals(ex.getMessage()), "error response");
            }
            try {
                remote.play(queue, 0);
                throw new AssertionError("Missing settings must cancel play");
            } catch (java.io.IOException ex) {
                require(ex.getMessage().contains("播放已取消"), "invalid settings explain how to retry");
            }
            try {
                remote.play(queue, 0);
                throw new AssertionError("Malformed volume must cancel play");
            } catch (java.io.IOException ex) {
                require(ex.getMessage().contains("播放已取消"), "malformed volume explains cancellation");
            }
            require(step.get() == 10, "all protocol steps");
            require(settingsReads.get() == 4, "fresh settings read for each play attempt");
            System.out.println("PC remote contract passed (10 HTTP requests + 4 settings reads)");
        } finally {
            Files.deleteIfExists(temp.toPath());
            server.stop(0);
            if (failure.get() != null) throw new AssertionError("HTTP contract mismatch", failure.get());
        }
        checkDelayedTransportStates();
    }

    private static void checkDelayedTransportStates() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> reported = new AtomicReference<>("stopped");
        AtomicReference<String> requested = new AtomicReference<>("stopped");
        AtomicInteger remainingStaleReads = new AtomicInteger();
        AtomicInteger posts = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        server.createContext("/", exchange -> {
            try {
                String path = exchange.getRequestURI().getPath();
                JSONObject result = new JSONObject().put("ok", true);
                if (path.equals("/api/settings")) {
                    respond(exchange, 200, result.put("kv", new JSONObject().put("rate", "src")));
                    return;
                }
                if ("POST".equals(exchange.getRequestMethod())) {
                    exchange.getRequestBody().readAllBytes();
                    posts.incrementAndGet();
                    if (path.equals("/api/play")) requested.set("playing");
                    if (path.equals("/api/pause")) {
                        requested.set(exchange.getRequestURI().getQuery().equals("on=1") ? "paused" : "playing");
                    }
                    if (path.equals("/api/stop")) requested.set("stopped");
                    remainingStaleReads.set(2);
                } else {
                    reads.incrementAndGet();
                    if (remainingStaleReads.getAndDecrement() <= 0) reported.set(requested.get());
                    String state = reported.get();
                    result.put("playing", !state.equals("stopped")).put("paused", state.equals("paused"))
                            .put("current", state.equals("stopped") ? "" : TRACK).put("cueStart", 1.25);
                }
                respond(exchange, 200, result);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            PcRemote client = new PcRemote("127.0.0.1:" + server.getAddress().getPort());
            JSONObject queue = new JSONObject().put("items", new JSONArray().put(TRACK))
                    .put("cues", new JSONArray().put(new JSONArray().put(1.25).put(7)));
            client.play(queue, 0);
            java.util.function.Predicate<JSONObject> match = PcRemote.matchingTrack(queue, 0);
            require(match.test(client.awaitStatus(match, 1500)), "delayed play converges");
            client.pause(true);
            require(client.awaitStatus(status -> status.optBoolean("paused"), 1500).getBoolean("paused"),
                    "delayed pause converges");
            client.pause(false);
            require(!client.awaitStatus(status -> !status.optBoolean("paused"), 1500).getBoolean("paused"),
                    "delayed resume converges");
            client.stop();
            require(!client.awaitStatus(status -> !status.optBoolean("playing"), 1500).getBoolean("playing"),
                    "delayed stop converges");
            require(posts.get() == 4 && reads.get() == 12, "each command is sent once; stale reads are retried");
            JSONObject stale = client.awaitStatus(status -> false, 175);
            require(!stale.getBoolean("playing"), "timeout returns last snapshot");
            require(posts.get() == 4, "timeout does not repeat writes");
            System.out.println("PC remote delayed transport states passed (play / pause / resume / stop)");
        } finally {
            server.stop(0);
        }
    }

    private static void checkPrivateWindowsInstance(int port, File silence) throws Exception {
        PcRemote client = new PcRemote("127.0.0.1:" + port);
        require(client.queue().getJSONArray("items").length() == 0, "expected private, empty queue");
        require(!client.status().getBoolean("playing"), "expected stopped instance");
        String uploaded = client.upload(silence, "无声验证 & 1.wav");
        require(Arrays.equals(Files.readAllBytes(silence.toPath()),
                Files.readAllBytes(new File(uploaded).toPath())), "server received matching track bytes");
        client.add(uploaded);
        JSONObject queue = client.queue();
        require(queue.getJSONArray("items").getString(0).equals(uploaded), "queue contains uploaded file");
        require(!client.status().getBoolean("playing"), "upload and add must not start playback");
        try {
            client.play(queue, 0);
            waitFor(client, true, false);
            JSONObject rendered = client.awaitStatus(status -> status.optInt("outRate") == 192000, 4500);
            require(rendered.optInt("outRate") == 192000, "started with the saved 192 kHz output");
            client.pause(true);
            waitFor(client, true, true);
            client.pause(false);
            waitFor(client, true, false);
        } finally {
            client.stop();
        }
        waitFor(client, false, false);
        System.out.println("PC remote integration passed on an isolated Windows instance");
    }

    private static void waitFor(PcRemote client, boolean playing, boolean paused) throws Exception {
        for (int attempt = 0; attempt < 40; attempt++) {
            JSONObject status = client.status();
            if (status.getBoolean("playing") == playing && status.getBoolean("paused") == paused) return;
            Thread.sleep(50);
        }
        throw new AssertionError("PC state did not reach playing=" + playing + ", paused=" + paused);
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, JSONObject result)
            throws java.io.IOException {
        byte[] payload = result.toString().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, payload.length);
        exchange.getResponseBody().write(payload);
    }
}
