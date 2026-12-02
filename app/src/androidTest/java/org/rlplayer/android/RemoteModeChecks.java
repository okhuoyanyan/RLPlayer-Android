package org.rlplayer.android;

import android.app.Instrumentation;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

final class RemoteModeChecks {
    static String run(Instrumentation instrumentation) throws Exception {
        require("http://192.168.1.4:8080".equals(RemoteModeTransport.address("192.168.1.4:8080")), "LAN IP");
        require("https://computer.example:8443".equals(RemoteModeTransport.address("https://Computer.Example:8443/")), "HTTPS domain");
        require("https://computer.example:443".equals(RemoteModeTransport.address("Computer.Example:443")), "bare domain and port default to HTTPS");
        require("https://computer.example".equals(RemoteModeTransport.address("computer.example")), "bare domain defaults to HTTPS");
        for (String bad : new String[]{"http://example.com", "http://8.8.8.8", "http://192.168.1.2@other.test",
                "https://user:pass@computer.example", "https://computer.example/#fragment", "https://computer.example/?token=value", "https://a.test/a"}) {
            try { RemoteModeTransport.address(bad); throw new AssertionError("accepted untrusted origin " + bad); }
            catch (IllegalArgumentException expected) { }
        }
        String reply = "HTTP/1.1 200 OK\r\nST: urn:rlplayer-org:service:MobileRemote:1\r\n"
                + "LOCATION: http://192.168.1.4:8080/api/mobile/v1/hello\r\n\r\n";
        require(RemoteModeDiscovery.parse(reply, "192.168.1.4") != null, "matching SSDP unicast target");
        require(RemoteModeDiscovery.parse(reply, "192.168.1.5") == null, "SSDP cannot nominate another host");
        RemoteModeController.Endpoint firstPort = RemoteModeDiscovery.parse(reply, "192.168.1.4");
        RemoteModeController.Endpoint secondPort = RemoteModeDiscovery.parse(reply.replace(":8080/", ":8081/"), "192.168.1.4");
        require(firstPort != null && secondPort != null && !firstPort.address.equals(secondPort.address)
                && !firstPort.name.equals(secondPort.name), "two listening ports on one computer have distinct labels");
        String identity = "1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef";
        String advertised = reply.replace("\r\n\r\n", "\r\nX-RLPlayer-Id: " + identity + "\r\nX-RLPlayer-Name: Fixture-PC\r\n\r\n");
        RemoteModeController.Endpoint named = RemoteModeDiscovery.parse(advertised, "192.168.1.4");
        require(named != null && "Fixture-PC".equals(named.name) && identity.equals(named.computerId), "discovery shows the real PC name and a stable identity");
        require(RemoteModeDiscovery.parse(advertised, "192.168.1.5") == null, "named discovery requires a matching source");
        credentialsRoundTrip(instrumentation, identity);
        rediscoveryAfterDroppedProbe(reply);
        reconnectAcrossPorts(instrumentation, identity);
        org.json.JSONArray sourceBands = new org.json.JSONArray();
        for (int i = 0; i < 20; i++) sourceBands.put(new JSONObject().put("type", new String[]{"PK", "LS", "HS"}[i % 3])
                .put("freq", 10.0 + i * 999).put("gain", i - 9.5).put("q", .1 + i / 2.0).put("on", i % 2 == 0));
        JSONObject desktop = new JSONObject().put("bypass", true).put("preamp", -6.25).put("name", "PC reference")
                .put("bands", sourceBands);
        JSONObject effects = RemotePeq.editor(desktop);
        JSONObject encoded = RemotePeq.wire(desktop, effects);
        require(encoded.getBoolean("bypass") && encoded.getDouble("preamp") == -6.25
                && "PC reference".equals(encoded.getString("name"))
                && encoded.getJSONArray("bands").toString().equals(sourceBands.toString()), "desktop 20-band PEQ lossless adapter");
        sourceBands.getJSONObject(0).put("type", "future-filter");
        try { RemotePeq.editor(desktop); throw new AssertionError("rewrote an unsupported filter"); }
        catch (IllegalArgumentException expected) { }
        sourceBands.getJSONObject(0).put("type", "PK").put("freq", 25000);
        try { RemotePeq.editor(desktop); throw new AssertionError("clamped an unsupported frequency"); }
        catch (IllegalArgumentException expected) { }
        JSONObject baselinePeq = new JSONObject().put("bypass", true).put("preamp", -6.25)
                .put("name", "baseline + &").put("bands", new org.json.JSONArray());
        JSONObject changedPeq = new JSONObject(baselinePeq.toString()).put("preamp", -3);
        JSONObject peqSave = RemotePeq.saveForm("B", baselinePeq, changedPeq);
        try (ServerSocket server = new ServerSocket(0, 3, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            FutureTask<Boolean> requests = new FutureTask<>(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    require("POST /api/mobile/v1/command HTTP/1.1".equals(reader.readLine()), "mobile API route");
                    int length = 0;
                    boolean authorization = false;
                    for (String line; (line = reader.readLine()) != null && !line.isEmpty();) {
                        String lower = line.toLowerCase(java.util.Locale.ROOT);
                        if (lower.startsWith("authorization:")) authorization = line.endsWith("Bearer fake-fixture-only");
                        if (lower.startsWith("content-length:")) length = Integer.parseInt(line.substring(15).trim());
                    }
                    char[] payload = new char[length];
                    int offset = 0;
                    while (offset < length) {
                        int count = reader.read(payload, offset, length - offset);
                        if (count < 0) throw new AssertionError("truncated command");
                        offset += count;
                    }
                    require(authorization && new String(payload).equals("action=play&id=second+track%2B%25"), "Bearer and form encoding");
                    respond(socket, "200 OK", "{\"ok\":true}", "");
                }
                try (Socket socket = server.accept()) {
                    respond(socket, "302 Found", "", "Location: /api/mobile/v1/leak\r\n");
                }
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    require("POST /api/mobile/v1/studio HTTP/1.1".equals(reader.readLine()), "PEQ save route");
                    int length = 0;
                    for (String line; (line = reader.readLine()) != null && !line.isEmpty();) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                            length = Integer.parseInt(line.substring(15).trim());
                    }
                    StringBuilder body = new StringBuilder(length);
                    for (int i = 0; i < length; i++) {
                        int next = reader.read();
                        if (next < 0) throw new AssertionError("truncated PEQ request");
                        body.append((char) next);
                    }
                    java.util.Map<String, String> form = new java.util.HashMap<>();
                    for (String field : body.toString().split("&")) {
                        String[] pair = field.split("=", 2);
                        form.put(pair[0], java.net.URLDecoder.decode(pair[1], "UTF-8"));
                    }
                    require("B".equals(form.get("slot")) && "save".equals(form.get("action"))
                            && baselinePeq.toString().equals(form.get("ifPeq")) && changedPeq.toString().equals(form.get("peq")),
                            "full slot baseline and new PEQ are independently encoded");
                    respond(socket, "409 Conflict", "{\"ok\":false}", "");
                }
                return true;
            });
            new Thread(requests, "remote-mode-http-fixture").start();
            String address = "http://127.0.0.1:" + server.getLocalPort();
            JSONObject form = new JSONObject().put("action", "play").put("id", "second track+%");
            require(RemoteModeTransport.json(address, "POST", "/command", "fake-fixture-only", form).getBoolean("ok"),
                    "command processed");
            try {
                RemoteModeTransport.json(address, "GET", "/status", "fake-fixture-only", null);
                throw new AssertionError("followed a redirect");
            } catch (RemoteModeTransport.Failure blocked) {
                require(blocked.status == 302, "redirect remains blocked");
            }
            try {
                RemoteModeTransport.json(address, "POST", "/studio", "fake-fixture-only", peqSave);
                throw new AssertionError("treated a concurrent PEQ change as saved");
            } catch (RemoteModeTransport.Failure conflict) {
                require(conflict.status == 409 && RemotePeq.CONFLICT.equals(conflict.getMessage()), "localized stale PEQ result");
            }
            require(requests.get(5, TimeUnit.SECONDS), "fixture completed");
        }
        return "REMOTE_MODE_PASS address policy, discovery retries, authenticated port migration, form encoding, Bearer, redirect blocked, exact twenty-band PEQ, atomic-conflict contract";
    }

    private static void credentialsRoundTrip(Instrumentation instrumentation, String identity) throws Exception {
        var context = instrumentation.getTargetContext();
        String store = "rlnet-test-" + java.util.UUID.randomUUID();
        var credentials = new RemoteModeCredentials(context, store);
        JSONObject first = new JSONObject().put("address", "http://192.168.1.4:8080").put("token", "fixture-only")
                .put("computerId", identity);
        JSONObject another = new JSONObject().put("address", "http://192.168.1.5:8080").put("token", "second-fixture-only");
        try {
            credentials.save(first);
            credentials.save(another);
            var moved = new RemoteModeController.Endpoint("http://192.168.1.4:8081", "Fixture-PC", false, identity);
            require("fixture-only".equals(credentials.find(moved).getString("token")), "trust follows the same computer to a new port");
            require("fixture-only".equals(credentials.findComputer(identity).getString("token")), "library source uses exact computer identity");
            require("second-fixture-only".equals(credentials.read().getString("token")), "recent PC survives alongside earlier authorization");
            context.getSharedPreferences(store, 0).edit().putString("iv", "invalid").putString("encrypted", "invalid").commit();
            require(credentials.read() == null, "unreadable restored trust can be renewed");
            credentials.save(first);
            require(credentials.find(moved) != null, "an approved grant safely replaces an unreadable archive");
        } finally { credentials.clear(); }
    }

    private static void reconnectAcrossPorts(Instrumentation test, String identity) throws Exception {
        var context = test.getTargetContext();
        var vault = new RemoteModeCredentials(context, "rlnet-port-test-" + java.util.UUID.randomUUID());
        var controller = new RemoteModeController(context);
        String device = "b".repeat(64), token = "c".repeat(64);
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (ServerSocket oldPort = new ServerSocket(0, 1, loopback);
             ServerSocket movedPort = new ServerSocket(0, 3, loopback)) {
            oldPort.setSoTimeout(200);
            movedPort.setSoTimeout(4000);
            String oldAddress = "http://127.0.0.1:" + oldPort.getLocalPort();
            String movedAddress = "http://127.0.0.1:" + movedPort.getLocalPort();
            vault.save(new JSONObject().put("address", oldAddress).put("name", "Moved PC")
                    .put("computerId", identity).put("deviceId", device).put("token", token));
            var credentials = RemoteModeController.class.getDeclaredField("credentials");
            credentials.setAccessible(true);
            credentials.set(controller, vault);
            var cache = RemoteModeController.class.getDeclaredMethod("cacheDiscovery", java.util.List.class);
            cache.setAccessible(true);
            cache.invoke(controller, java.util.List.of(new RemoteModeController.Endpoint(movedAddress, "Moved PC", true, identity)));
            FutureTask<Void> responder = new FutureTask<>(() -> {
                try (Socket socket = movedPort.accept()) {
                    require("GET /api/mobile/v1/hello HTTP/1.1".equals(readRequest(socket).get("method")), "moved port /hello");
                    respond(socket, "200 OK", new JSONObject().put("ok", true).put("protocol", 1)
                            .put("computerId", identity).put("libraryAudio", true).toString(), "");
                }
                try (Socket socket = movedPort.accept()) {
                    var request = readRequest(socket);
                    require("POST /api/mobile/v1/trust HTTP/1.1".equals(request.get("method"))
                            && !request.containsKey("authorization"), "establish identity before sending bearer");
                    String challenge = "";
                    for (String field : request.get("body").split("&")) {
                        if (field.startsWith("challenge=")) challenge = field.substring(10);
                        if (field.startsWith("id=")) require(device.equals(field.substring(3)), "correct saved device");
                    }
                    require(RemoteModeApproval.validId(challenge), "fresh trust challenge");
                    var mac = javax.crypto.Mac.getInstance("HmacSHA256");
                    mac.init(new javax.crypto.spec.SecretKeySpec(token.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
                    byte[] proof = mac.doFinal(("RLNet/v1/" + identity + "/" + challenge).getBytes(StandardCharsets.US_ASCII));
                    StringBuilder hex = new StringBuilder();
                    for (byte value : proof) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
                    respond(socket, "200 OK", new JSONObject().put("ok", true).put("proof", hex).toString(), "");
                }
                try (Socket socket = movedPort.accept()) {
                    var request = readRequest(socket);
                    require("GET /api/mobile/v1/status HTTP/1.1".equals(request.get("method"))
                            && ("Bearer " + token).equals(request.get("authorization")), "protected read at verified port");
                    respond(socket, "200 OK", "{\"ok\":true}", "");
                }
                return null;
            });
            new Thread(responder, "remote-reconnect-moved-port").start();
            var connected = new java.util.concurrent.CompletableFuture<RemoteModeController.Snapshot>();
            test.runOnMainSync(() -> {
                controller.setForeground(false);
                controller.reconnect((snapshot, error) -> {
                    if (snapshot == null) connected.completeExceptionally(new AssertionError(error));
                    else connected.complete(snapshot);
                });
            });
            var state = connected.get(6, TimeUnit.SECONDS);
            require(state.online && state.endpoint.libraryAudio && movedAddress.equals(state.endpoint.address)
                    && movedAddress.equals(vault.read().getString("address")), "saved credential reconnects to moved port");
            responder.get(4, TimeUnit.SECONDS);
            try (Socket stale = oldPort.accept()) { throw new AssertionError("stale port was contacted despite fresh discovery"); }
            catch (java.net.SocketTimeoutException expected) { }
        } finally {
            test.runOnMainSync(controller::close);
            vault.clear();
        }
    }

    private static java.util.Map<String, String> readRequest(Socket socket) throws Exception {
        socket.setSoTimeout(4000);
        var result = new java.util.HashMap<String, String>();
        var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        result.put("method", reader.readLine());
        for (String line; (line = reader.readLine()) != null && !line.isEmpty();) {
            int separator = line.indexOf(':');
            result.put(line.substring(0, separator).toLowerCase(java.util.Locale.ROOT), line.substring(separator + 1).trim());
        }
        int length = Integer.parseInt(result.getOrDefault("content-length", "0"));
        var body = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            int next = reader.read();
            if (next < 0) throw new java.io.EOFException();
            body.append((char) next);
        }
        result.put("body", body.toString());
        return result;
    }

    private static void rediscoveryAfterDroppedProbe(String reply) throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (DatagramSocket server = new DatagramSocket(0, loopback); DatagramSocket client = new DatagramSocket(0, loopback)) {
            server.setSoTimeout(3500);
            FutureTask<Void> responses = new FutureTask<>(() -> {
                DatagramPacket probe = new DatagramPacket(new byte[2048], 2048);
                server.receive(probe); // Simulate losing the first query without sending a reply.
                probe.setLength(2048);
                server.receive(probe);
                for (String location : new String[]{"127.0.0.1:8080", "127.0.0.1:8080", "127.0.0.1:8081", "127.0.0.2:8082"}) {
                    byte[] bytes = reply.replace("192.168.1.4:8080", location).replace("\r\n\r\n",
                            "\r\nX-RLPlayer-Id: " + "a".repeat(64) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                    server.send(new DatagramPacket(bytes, bytes.length, probe.getSocketAddress()));
                }
                return null;
            });
            new Thread(responses, "remote-ssdp-fixture").start();
            byte[] query = "M-SEARCH fixture".getBytes(StandardCharsets.US_ASCII);
            var found = RemoteModeDiscovery.collect(java.util.List.of(client),
                    new DatagramPacket(query, query.length, loopback, server.getLocalPort()));
            responses.get(4, TimeUnit.SECONDS);
            require(found.stream().map(endpoint -> endpoint.address).collect(java.util.stream.Collectors.toSet())
                    .equals(java.util.Set.of("http://127.0.0.1:8080", "http://127.0.0.1:8081")),
                    "retry after dropped probe discovers both instances without duplicate or foreign-source replies");
        }
    }

    private static void respond(Socket socket, String status, String json, String header) throws Exception {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        OutputStream out = socket.getOutputStream();
        out.write(("HTTP/1.1 " + status + "\r\nConnection: close\r\nContent-Type: application/json\r\n"
                + header + "Content-Length: " + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static void require(boolean yes, String detail) {
        if (!yes) throw new AssertionError(detail);
    }
}
