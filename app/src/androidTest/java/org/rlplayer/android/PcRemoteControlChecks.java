package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

final class PcRemoteControlChecks {
    private static final long STATE_TIMEOUT_MS = 8_000;

    static String run(String address, String pathA, String pathB) throws Exception {
        String base = isolatedBase(address);
        String first = fixturePath(pathA, "rlp-pc-remote-qa-a.wav");
        String second = fixturePath(pathB, "rlp-pc-remote-qa-b.wav");
        PcRemote remote = new PcRemote(base);

        JSONObject initialStatus = remote.status();
        JSONObject queue = remote.queue();
        requireNullBackend(base);
        require(!initialStatus.getBoolean("playing") && !initialStatus.getBoolean("paused"), "test PC must be idle");
        String previous = initialStatus.optString("current");
        require(previous.isEmpty() || first.equals(pathKey(previous)) || second.equals(pathKey(previous)),
                "test PC reports a different current file");
        JSONArray items = queue.getJSONArray("items");
        require(items.length() == 2, "test queue must contain exactly the two explicitly named fixtures");
        String item0 = pathKey(items.getString(0)), item1 = pathKey(items.getString(1));
        require((item0.equals(first) && item1.equals(second)) || (item0.equals(second) && item1.equals(first)),
                "unexpected file in test queue");
        JSONArray cues = queue.optJSONArray("cues");
        if (cues != null) {
            require(cues.length() == 2, "test queue cue metadata");
            for (int i = 0; i < cues.length(); i++) {
                JSONArray cue = cues.getJSONArray(i);
                require(cue.getDouble(0) == -1 && cue.getDouble(1) == -1, "test fixtures must be whole tracks");
            }
        }
        int initialIndex = queue.getInt("index");
        require(initialIndex == 0 || initialIndex == 1, "initial test queue index");
        int selected = 1 - initialIndex;
        String chosen = pathKey(items.getString(selected));

        boolean issuedPlay = false;
        boolean verifiedStop = false;
        try {
            issuedPlay = true;
            remote.play(queue, selected);
            JSONObject playing = remote.awaitStatus(PcRemote.matchingTrack(queue, selected), STATE_TIMEOUT_MS);
            require(PcRemote.matchingTrack(queue, selected).test(playing), "PC did not start the chosen fixture");
            JSONObject activeQueue = remote.queue();
            require(activeQueue.getInt("index") == selected && sameQueue(items, activeQueue.getJSONArray("items")),
                    "actual PC queue index did not move to the requested fixture");

            requireOwned(remote, chosen);
            remote.pause(true);
            JSONObject paused = remote.awaitStatus(state -> owned(state, chosen) && state.optBoolean("paused"), STATE_TIMEOUT_MS);
            require(owned(paused, chosen) && paused.getBoolean("paused"), "PC did not pause the chosen fixture");

            requireOwned(remote, chosen);
            remote.pause(false);
            JSONObject resumed = remote.awaitStatus(PcRemote.matchingTrack(queue, selected), STATE_TIMEOUT_MS);
            require(PcRemote.matchingTrack(queue, selected).test(resumed), "PC did not resume the chosen fixture");

            requireOwned(remote, chosen);
            remote.stop();
            JSONObject stopped = remote.awaitStatus(state -> !state.optBoolean("playing") && !state.optBoolean("paused"), STATE_TIMEOUT_MS);
            verifiedStop = !stopped.getBoolean("playing") && !stopped.getBoolean("paused");
            require(verifiedStop, "PC did not stop");
            JSONObject finalQueue = remote.queue();
            require(finalQueue.getInt("index") == selected && sameQueue(items, finalQueue.getJSONArray("items")),
                    "stop must leave the selected QA queue item and both files");
            return "PC_REMOTE_CONTROL isolatedBackend=null initialIndex=" + initialIndex
                    + " playingIndex=" + activeQueue.getInt("index") + " finalIndex=" + finalQueue.getInt("index")
                    + " played=true paused=true resumed=true stopped=true queueItems=2";
        } finally {
            if (issuedPlay && !verifiedStop && owned(remote.status(), chosen)) remote.stop();
        }
    }

    private static boolean sameQueue(JSONArray expected, JSONArray actual) throws Exception {
        if (expected.length() != actual.length()) return false;
        for (int i = 0; i < expected.length(); i++) {
            if (!pathKey(expected.getString(i)).equals(pathKey(actual.getString(i)))) return false;
        }
        return true;
    }

    private static boolean owned(JSONObject state, String chosen) {
        return chosen.equals(pathKey(state.optString("current")));
    }

    private static void requireOwned(PcRemote remote, String chosen) throws Exception {
        require(owned(remote.status(), chosen), "PC switched away from the explicit QA fixture; refusing further controls");
    }

    private static String fixturePath(String path, String filename) {
        String normalized = pathKey(path);
        require(normalized.matches("^[a-z]:\\\\[^\\p{Cntrl}]+$")
                        && normalized.endsWith("\\" + filename)
                        && !normalized.contains("\\..\\") && !normalized.contains("\\.\\"),
                "explicit absolute Windows QA fixture path required for " + filename);
        return normalized;
    }

    private static String pathKey(String value) {
        return value == null ? "" : value.replace('/', '\\').toLowerCase(Locale.ROOT);
    }

    private static String isolatedBase(String value) throws Exception {
        require(value != null, "pc_remote_control_base is required");
        URI uri = new URI(value);
        String host = uri.getHost();
        String path = uri.getPath();
        require("http".equals(uri.getScheme()) && host != null && host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
                        && uri.getPort() >= 1024 && uri.getPort() <= 65535 && uri.getPort() != 8899
                        && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                        && (path.isEmpty() || path.equals("/")),
                "explicit private IPv4 HTTP test port required; production port 8899 is prohibited");
        String[] octets = host.split("\\.");
        for (String valuePart : octets) require(Integer.parseInt(valuePart) <= 255, "invalid host IPv4");
        int first = Integer.parseInt(octets[0]), second = Integer.parseInt(octets[1]);
        require(first == 10 || (first == 172 && second >= 16 && second <= 31) || (first == 192 && second == 168),
                "only a private LAN test PC is allowed");
        return "http://" + host + ":" + uri.getPort();
    }

    private static void requireNullBackend(String base) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(base + "/api/settings").openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(4000);
            if (connection.getResponseCode() != 200) throw new IOException("PC QA settings unavailable");
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                for (int count; (count = input.read(buffer)) >= 0;) {
                    if (output.size() + count > 256 * 1024) throw new IOException("PC QA settings exceed response limit");
                    output.write(buffer, 0, count);
                }
                JSONObject response = new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
                require(response.optBoolean("ok") && "null".equals(response.getJSONObject("kv").optString("backend")),
                        "dedicated test PC must explicitly save backend=null");
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}

