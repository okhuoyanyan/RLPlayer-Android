package org.rlplayer.android;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

final class RemoteLibraryAudioChecks {
    static String run() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(5000);
            FutureTask<Void> requests = new FutureTask<>(() -> {
                serve(listener, "HEAD", "", "200 OK\r\nContent-Length: 1100000", 0, 0);
                serve(listener, "GET", "bytes=0-524287", "206 Partial Content\r\nContent-Length: 524288\r\n"
                        + "Content-Range: bytes 0-524287/1100000", 0, 524288);
                serve(listener, "GET", "bytes=1099900-1099999", "503 Service Unavailable\r\nContent-Length: 0", 0, 0);
                serve(listener, "GET", "bytes=1099900-1099999", "206 Partial Content\r\nContent-Length: 100\r\n"
                        + "Content-Range: bytes 1099900-1099999/1100000", 1099900, 100);
                serve(listener, "GET", "bytes=600000-1099999", "206 Partial Content\r\nContent-Length: 0\r\n"
                        + "Content-Range: bytes 1-500000/1100000", 0, 0);
                serve(listener, "GET", "bytes=600000-1099999", "302 Found\r\nContent-Length: 0\r\n"
                        + "Location: /leak", 0, 0);
                return null;
            });
            new Thread(requests, "remote-library-audio-test").start();
            String origin = "http://127.0.0.1:" + listener.getLocalPort();
            byte[] data = new byte[4096];
            try (var reader = RemoteLibraryAudio.openTrusted(null, origin, "test-only", "track_1")) {
                require(reader.size() == 1100000, "HEAD length");
                checkBytes(reader, data, 0, data.length);
                checkBytes(reader, data, 100, 300);
                checkBytes(reader, data, 1099900, 100);
                checkBytes(reader, data, 1100000, 0);
                for (int n = 0; n < 2; n++) {
                    try { reader.read(600000, data, 64); throw new AssertionError("accepted wrong or redirected range"); }
                    catch (IOException expected) { }
                }
                checkBytes(reader, data, 1099980, 20);
            }
            requests.get(5, TimeUnit.SECONDS);
        }
        coldCover();
        return "REMOTE_LIBRARY_AUDIO_RANGE_PASS 1100000 bytes, exact offsets, cache, EOF, bounded 503 retry, bad range/redirect rejected; cold cover >4 seconds";
    }

    private static void coldCover() throws Exception {
        byte[] expected = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jQ1sAAAAASUVORK5CYII=");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(5000);
            FutureTask<Void> request = new FutureTask<>(() -> {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(5000);
                    var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    require("GET /api/mobile/v1/cover?id=track_1 HTTP/1.1".equals(input.readLine()), "paired cover route");
                    while (!input.readLine().isEmpty()) { }
                    Thread.sleep(4400);
                    var output = socket.getOutputStream();
                    output.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: image/png\r\nContent-Length: "
                            + expected.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    output.write(expected);
                }
                return null;
            });
            new Thread(request, "remote-library-cold-cover-test").start();
            String origin = "http://127.0.0.1:" + listener.getLocalPort();
            require(java.util.Arrays.equals(expected, RemoteModeTransport.cover(null, origin, "test-only", "track_1")),
                    "cold cover cannot reuse the status response timeout");
            request.get(5, TimeUnit.SECONDS);
        }
    }

    private static void checkBytes(NetworkMusicTransport.Reader reader, byte[] data, int offset, int count) throws Exception {
        int read = reader.read(offset, data, count == 0 ? 1 : count);
        require(read == count, "wrong byte count at " + offset);
        for (int i = 0; i < count; i++) require(data[i] == sample(offset + i), "wrong byte at " + (offset + i));
    }

    private static void serve(ServerSocket listener, String method, String range, String response, int offset, int count)
            throws Exception {
        try (Socket socket = listener.accept()) {
            socket.setSoTimeout(5000);
            BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            require((method + " /api/mobile/v1/source?id=track_1 HTTP/1.1").equals(input.readLine()), "paired source request");
            var headers = new HashMap<String, String>();
            for (String line; (line = input.readLine()) != null && !line.isEmpty();) {
                int split = line.indexOf(':');
                headers.put(line.substring(0, split).toLowerCase(Locale.ROOT), line.substring(split + 1).trim());
            }
            require("Bearer test-only".equals(headers.get("authorization")) && "identity".equals(headers.get("accept-encoding"))
                    && range.equals(headers.getOrDefault("range", "")), "Bearer/Range sent on the paired origin only");
            var output = socket.getOutputStream();
            output.write(("HTTP/1.1 " + response + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] bytes = new byte[count];
            for (int i = 0; i < count; i++) bytes[i] = sample(offset + i);
            output.write(bytes);
        }
    }

    private static byte sample(int offset) { return (byte) (offset ^ (offset >>> 9) ^ (offset >>> 16)); }

    private static void require(boolean valid, String detail) { if (!valid) throw new AssertionError(detail); }
}
