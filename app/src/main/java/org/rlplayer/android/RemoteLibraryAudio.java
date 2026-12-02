package org.rlplayer.android;

import android.content.Context;
import android.net.Network;
import android.net.Uri;

import org.json.JSONObject;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;

final class RemoteLibraryAudio {
    static final String PATH = "rlnet";
    private static final int BLOCK_BYTES = 512 * 1024;

    private record Source(String computerId, String trackId, String name) { }

    static boolean validTrackId(String id) { return id.matches("[A-Za-z0-9_-]{1,128}"); }

    static boolean offered(RemoteModeController.Endpoint endpoint, JSONObject item) {
        return endpoint != null && endpoint.libraryAudio && RemoteModeApproval.validId(endpoint.computerId)
                && item.optBoolean("libraryAudio") && validTrackId(item.optString("id"))
                && NetworkMusicSource.validName(item.optString("sourceName"));
    }

    static MusicLibrary.Track track(Context context, RemoteModeController.Endpoint endpoint, JSONObject item) {
        if (!offered(endpoint, item)) throw new IllegalArgumentException("PC library track cannot be played here");
        String id = item.optString("id"), name = item.optString("sourceName");
        Uri uri = new Uri.Builder().scheme("content").authority(NetworkMusicSource.authority(context))
                .appendPath(PATH).appendPath(endpoint.computerId).appendPath(id).appendPath(name).build();
        int sampleRate = item.optInt("sampleRate");
        String mime = NetworkMusicProvider.fileMime(name);
        int dsdRate = sampleRate >= 2_000_000 && AudioMetadata.dsdName(name, mime) ? sampleRate : 0;
        int dsdLevel = dsdRate == 0 ? 0 : dsdRate / (dsdRate % 44100 == 0 ? 44100 : 48000);
        return new MusicLibrary.Track(PATH + ":" + endpoint.computerId + ":" + id, uri,
                item.optString("title", name), item.optString("artist"), item.optString("album"),
                Math.round(Math.max(0.0, item.optDouble("duration", 0)) * 1000), sampleRate,
                item.optInt("bits"), mime, null,
                item.optString("albumArtist"), item.optInt("trackNumber"), item.optInt("discNumber"), false,
                dsdRate, dsdLevel, name);
    }

    static boolean owns(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme()) || uri.getAuthority() == null
                || !uri.getAuthority().endsWith(".network-music")) return false;
        var path = uri.getPathSegments();
        return !path.isEmpty() && PATH.equals(path.get(0));
    }

    static String name(Uri uri) { return source(uri).name(); }

    private static Source source(Uri uri) {
        var path = uri.getPathSegments();
        if (path.size() != 4 || !PATH.equals(path.get(0)) || !RemoteModeApproval.validId(path.get(1))
                || !validTrackId(path.get(2)) || !NetworkMusicSource.validName(path.get(3)))
            throw new IllegalArgumentException("Invalid PC library audio URI");
        return new Source(path.get(1), path.get(2), path.get(3));
    }

    static NetworkMusicTransport.Reader open(Context context, Uri uri) throws IOException {
        Source source = source(uri);
        try {
            JSONObject saved = new RemoteModeCredentials(context).findComputer(source.computerId());
            if (saved == null) throw new IOException();
            String origin = saved.getString("address");
            Network route = RemoteModeDiscovery.localNetwork(context, origin);
            RemoteModeApproval.verify(route,
                    new RemoteModeController.Endpoint(origin, "", false, source.computerId()), saved);
            return openTrusted(route, origin, saved.getString("token"), source.trackId());
        } catch (Exception failed) {
            throw new IOException(UiStrings.t("无法读取电脑音频，请检查电脑连接"), failed);
        }
    }

    static NetworkMusicTransport.Reader openTrusted(Network network, String origin, String token, String id)
            throws IOException {
        HttpURLConnection check = request(network, origin, token, id, true, null);
        final long length;
        try {
            if (check.getResponseCode() != HttpURLConnection.HTTP_OK) throw new IOException();
            length = parseLength(check.getHeaderField("Content-Length"));
            if (length <= 0) throw new IOException();
        } finally {
            check.disconnect();
        }
        return new NetworkMusicTransport.Reader() {
            private final java.util.LinkedHashMap<Long, byte[]> blocks = new java.util.LinkedHashMap<>(4, .75f, true);

            @Override public long size() { return length; }

            @Override public int read(long offset, byte[] destination, int count) throws IOException {
                if (offset < 0 || count < 0) throw new IOException();
                if (offset >= length || count == 0 || destination.length == 0) return 0;
                int wanted = (int) Math.min(Math.min(Math.min(count, destination.length), BLOCK_BYTES), length - offset);
                Long blockOffset = null;
                for (var entry : blocks.entrySet()) {
                    long start = entry.getKey();
                    if (offset >= start && offset - start <= entry.getValue().length - wanted) {
                        blockOffset = start;
                        break;
                    }
                }
                byte[] block;
                if (blockOffset == null) {
                    int amount = (int) Math.min(BLOCK_BYTES, length - offset);
                    block = range(network, origin, token, id, offset, amount, length);
                    blockOffset = offset;
                    blocks.put(blockOffset, block);
                    if (blocks.size() > 3) blocks.remove(blocks.keySet().iterator().next());
                } else block = blocks.get(blockOffset);
                System.arraycopy(block, (int) (offset - blockOffset), destination, 0, wanted);
                return wanted;
            }

            @Override public void close() { blocks.clear(); }
        };
    }

    private static long parseLength(String length) throws IOException {
        try { return Long.parseLong(length); }
        catch (NumberFormatException invalid) { throw new IOException(invalid); }
    }

    private static byte[] range(Network route, String origin, String token, String id,
                                long start, int count, long length) throws IOException {
        long end = start + count - 1;
        HttpURLConnection connection = request(route, origin, token, id, false, "bytes=" + start + "-" + end);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_PARTIAL
                    || !("bytes " + start + "-" + end + "/" + length)
                            .equalsIgnoreCase(connection.getHeaderField("Content-Range")) || !identityEncoding(connection))
                throw new IOException();
            byte[] data = new byte[count];
            try (InputStream input = connection.getInputStream()) {
                int received = 0;
                while (received < count) {
                    int got = input.read(data, received, count - received);
                    if (got < 0) throw new EOFException();
                    received += got;
                }
                if (input.read() != -1) throw new IOException();
            }
            return data;
        } finally {
            connection.disconnect();
        }
    }

    private static HttpURLConnection request(Network route, String origin, String token, String id, boolean head,
                                             String range) throws IOException {
        for (int attempt = 1; ; attempt++) {
            HttpURLConnection connection = RemoteModeTransport.source(route, origin, token, id, head);
            if (range != null) connection.setRequestProperty("Range", range);
            try {
                if (connection.getResponseCode() != HttpURLConnection.HTTP_UNAVAILABLE || attempt == 3) return connection;
            } catch (IOException failed) {
                connection.disconnect();
                throw failed;
            }
            connection.disconnect();
            try { Thread.sleep(150L * attempt); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException();
            }
        }
    }

    private static boolean identityEncoding(HttpURLConnection connection) {
        String encoding = connection.getHeaderField("Content-Encoding");
        return encoding == null || "identity".equalsIgnoreCase(encoding);
    }

    private RemoteLibraryAudio() { }
}
