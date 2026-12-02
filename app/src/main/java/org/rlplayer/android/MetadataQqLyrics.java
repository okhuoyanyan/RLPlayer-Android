package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class MetadataQqLyrics {
    static final String SOURCE = "QQ 音乐";
    static final String ENDPOINT = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    static final String CATALOG_HOST = "c.y.qq.com";
    static final String CATALOG_PATH = "/soso/fcgi-bin/client_search_cp";
    private static final int BODY_LIMIT = 1024 * 1024;

    private final MetadataProvider.Transport transport;

    MetadataQqLyrics(MetadataProvider.Transport transport) { this.transport = transport; }

    MetadataProvider.Hit lyrics(String title, String artist, String album, long durationMs) throws Exception {
        String query = MetadataProvider.lyricSearchArtist(title, artist, album) + " " + MetadataProvider.lyricTitle(title);
        JSONArray items;
        try {
            items = catalog(query);
        } catch (IOException | org.json.JSONException unavailable) {
            items = desktopCatalog(query);
            if (items == null) throw unavailable;
        }
        String selected = selectRecording(items, title, artist, album, durationMs);
        return selected.isEmpty() ? null : fetchLyrics(selected);
    }

    private JSONArray catalog(String query) throws Exception {
        String url = "https://" + CATALOG_HOST + CATALOG_PATH + "?format=json&new_json=1&p=1&n=12&w="
                + java.net.URLEncoder.encode(query, StandardCharsets.UTF_8.name());
        byte[] raw = transport.read(url, BODY_LIMIT);
        if (raw == null) throw new IOException();
        JSONObject reply = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        if (reply.optInt("code", -1) != 0 || reply.optInt("subcode", 0) != 0) throw new IOException();
        return songList(reply.optJSONObject("data"));
    }

    private JSONArray desktopCatalog(String query) throws Exception {
        JSONObject data = request("music.search.SearchCgiService", "DoSearchForQQMusicDesktop",
                new JSONObject().put("search_type", 0).put("query", query).put("page_num", 1).put("num_per_page", 12));
        return data == null ? null : songList(data.optJSONObject("body"));
    }

    private static JSONArray songList(JSONObject data) throws IOException {
        JSONObject songs = data == null ? null : data.optJSONObject("song");
        JSONArray items = songs == null ? null : songs.optJSONArray("list");
        if (items == null) throw new IOException();
        return items;
    }

    private static String selectRecording(JSONArray items, String title, String artist, String album, long durationMs) {
        boolean knownRelease = album != null && !album.trim().isEmpty();
        String selected = "";
        double nearest = Double.POSITIVE_INFINITY;
        boolean ambiguous = false;
        boolean described = false;
        for (int index = 0; index < items.length(); index++) {
            JSONObject item = items.optJSONObject(index);
            if (item == null) continue;
            JSONObject release = item.optJSONObject("album");
            String mid = item.optString("mid");
            String remoteAlbum = release == null ? "" : release.optString("name").trim();
            if (!mid.matches("[A-Za-z0-9]{8,24}") || knownRelease && remoteAlbum.isEmpty()) continue;
            String remoteTitle = item.optString("title");
            String remoteArtist = credit(item.optJSONArray("singer"));
            if (knownRelease ? !MetadataProvider.lyricIdentity(title, artist, album, remoteTitle, remoteArtist, remoteAlbum)
                    : !sameUnlabelledRecording(title, artist, remoteTitle, remoteArtist)) continue;
            double gap = Math.abs(item.optDouble("interval") * 1000 - durationMs);
            if (!(gap <= (knownRelease ? 3000 : 2000))) continue;
            if (!knownRelease && !selected.isEmpty() && !selected.equals(mid)) {
                ambiguous = true;
                continue;
            }
            if (!knownRelease && selected.equals(mid)) {
                described |= !remoteAlbum.isEmpty();
                continue;
            }
            if (gap < nearest) {
                nearest = gap;
                described = !remoteAlbum.isEmpty();
                selected = mid;
                ambiguous = false;
            } else if (gap == nearest && !selected.equals(mid)) {
                ambiguous = true;
            }
        }
        return described && !ambiguous ? selected : "";
    }

    private MetadataProvider.Hit fetchLyrics(String selected) throws Exception {
        JSONObject lyrics = request("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo",
                new JSONObject().put("songMID", selected));
        if (lyrics == null) return null;
        String payload = lyrics.optString("lyric").trim();
        if (payload.isEmpty() || payload.length() > 350 * 1024) return null;
        String text;
        try { text = new String(java.util.Base64.getDecoder().decode(payload), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException invalid) { throw new IOException(); }
        if (text.length() > 256 * 1024 || !LocalLyrics.parse(text).hasBody()) return null;
        return new MetadataProvider.Hit(SOURCE, text, "https://y.qq.com/n/ryqq/songDetail/" + selected, "");
    }

    private static boolean sameUnlabelledRecording(String title, String artist, String remoteTitle, String remoteArtist) {
        if (!MetadataProvider.coverSame(MetadataProvider.lyricTitle(title), MetadataProvider.lyricTitle(remoteTitle))) return false;
        if (!MetadataProvider.coverSame(MetadataProvider.primaryArtist(artist), MetadataProvider.primaryArtist(remoteArtist))) return false;
        java.util.List<String> credited = MetadataProvider.creditedArtists(remoteArtist);
        for (String expected : MetadataProvider.creditedArtists(artist)) {
            if (credited.stream().noneMatch(actual -> MetadataProvider.coverSame(expected, actual))) return false;
        }
        return true;
    }

    private JSONObject request(String module, String method, JSONObject params) throws Exception {
        byte[] body = new JSONObject().put("req_1", new JSONObject().put("module", module)
                .put("method", method).put("param", params)).toString().getBytes(StandardCharsets.UTF_8);
        byte[] raw = transport.post(ENDPOINT, body, BODY_LIMIT);
        if (raw == null) return null;
        JSONObject reply = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        JSONObject request = reply.optJSONObject("req_1");
        if (reply.optInt("code", -1) != 0 || request == null || request.optInt("code", -1) != 0) throw new IOException();
        JSONObject result = request.optJSONObject("data");
        if (result == null) throw new IOException();
        return result;
    }

    private static String credit(JSONArray singers) {
        StringBuilder result = new StringBuilder();
        for (int index = 0; singers != null && index < singers.length(); index++) {
            JSONObject singer = singers.optJSONObject(index);
            if (singer == null || singer.optString("name").trim().isEmpty()) continue;
            if (result.length() > 0) result.append(" / ");
            result.append(singer.optString("name"));
        }
        return result.toString();
    }
}
