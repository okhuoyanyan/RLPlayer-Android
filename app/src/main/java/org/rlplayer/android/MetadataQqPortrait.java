package org.rlplayer.android;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** Public catalogue lookup. The artist credit on the actual track selects the entity. */
final class MetadataQqPortrait {
    private static final String SEARCH = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final int MAX_JSON = 1024 * 1024;
    private static final String MID = "[A-Za-z0-9]{14}";
    private static final String PATH = "/music/photo_new/T001R(?:150x150|300x300)M000(" + MID + ")(?:_[0-9]{1,2})?\\.jpg";

    static boolean allows(String host, String path) {
        return ("u.y.qq.com".equals(host) && "/cgi-bin/musicu.fcg".equals(path))
                || ("y.gtimg.cn".equals(host) && path.matches(PATH));
    }

    static boolean portraitLink(String url) {
        try {
            URI uri = URI.create(url);
            return "https".equals(uri.getScheme()) && "y.gtimg.cn".equals(uri.getHost())
                    && uri.getRawQuery() == null && uri.getFragment() == null && uri.getPath().matches(PATH);
        } catch (IllegalArgumentException badUrl) { return false; }
    }

    static boolean validPortrait(byte[] bytes) {
        if (bytes.length < 1024 || (bytes[0] & 255) != 255 || (bytes[1] & 255) != 216
                || (bytes[2] & 255) != 255) return false;
        if (bytes.length != 8014) return true;
        long fingerprint = 1469598103934665603L;
        for (byte b : bytes) fingerprint = (fingerprint ^ (b & 255)) * 1099511628211L;
        return fingerprint != 0x4310c45c57533c6dL;
    }

    static MetadataProvider.Hit artist(MetadataProvider.Transport io, String name, String track,
                                       String biography) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (track == null || track.trim().length() < 2 || track.length() > 200) return null;
        String base = track.trim().replaceFirst("(?i)\\s*\\(live\\)$", "").trim();
        if (base.length() < 2) return null;
        String entity = credit(search(io, base, 0, "song"), name, base);
        if (entity.isEmpty()) return null;
        JSONArray artists = search(io, name, 1, "singer");
        String portrait = portrait(artists, name, entity);
        return portrait.isEmpty() ? null : new MetadataProvider.Hit("artist-catalogue", biography, "", portrait);
    }

    private static JSONArray search(MetadataProvider.Transport io, String name, int kind, String collection) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        JSONObject comm = new JSONObject().put("ct", "19").put("cv", "1859").put("uin", "0");
        JSONObject request = new JSONObject().put("method", "DoSearchForQQMusicDesktop")
                .put("module", "music.search.SearchCgiService")
                .put("param", new JSONObject().put("num_per_page", 8).put("page_num", 1)
                        .put("query", name).put("search_type", kind));
        String query = new JSONObject().put("comm", comm).put("req", request).toString();
        byte[] bytes = io.read(SEARCH + "?data=" + URLEncoder.encode(query, "UTF-8"), MAX_JSON);
        JSONObject root = bytes == null ? null : new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        JSONObject req = root == null ? null : root.optJSONObject("req");
        JSONObject data = req == null || req.optInt("code", -1) != 0 ? null : req.optJSONObject("data");
        JSONObject body = data == null ? null : data.optJSONObject("body");
        JSONObject result = body == null ? null : body.optJSONObject(collection);
        return result == null ? null : result.optJSONArray("list");
    }

    static String credit(JSONArray songs, String name, String title) {
        String matched = "";
        for (int i = 0; songs != null && i < songs.length(); ++i) {
            JSONObject song = songs.optJSONObject(i);
            if (song == null || !MetadataProvider.same(song.optString("name"), title)) continue;
            JSONArray credits = song.optJSONArray("singer");
            for (int j = 0; credits != null && j < credits.length(); ++j) {
                JSONObject artist = credits.optJSONObject(j);
                if (artist == null || !MetadataProvider.same(name, artist.optString("name"))) continue;
                String id = artist.optString("mid");
                if (artist.optLong("id") <= 0 || artist.optLong("uin") != 0 || !id.matches(MID)) continue;
                if (!matched.isEmpty() && !matched.equals(id)) return "";
                matched = id;
            }
        }
        return matched;
    }

    private static String portrait(JSONArray artists, String name, String entity) {
        String result = "";
        for (int i = 0; artists != null && i < artists.length(); ++i) {
            JSONObject artist = artists.optJSONObject(i);
            if (artist == null || !MetadataProvider.same(name, artist.optString("singerName"))
                    || !entity.equals(artist.optString("singerMID"))) continue;
            String link = artist.optString("singerPic").replaceFirst("^http://", "https://").replace("150x150", "300x300");
            if (!portraitLink(link) || !URI.create(link).getPath().matches(".*M000" + entity + "(?:_[0-9]{1,2})?\\.jpg")) continue;
            if (!result.isEmpty() && !result.equals(link)) return "";
            result = link;
        }
        return result;
    }
}
