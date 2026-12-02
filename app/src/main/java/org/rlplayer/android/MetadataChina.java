package org.rlplayer.android;

import android.text.Html;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Public NetEase catalog metadata; entity selection is independent of search popularity. */
final class MetadataChina {
    static final String SOURCE = "网易云音乐";
    private static final String SITE = "https://music.163.com";
    private static final String API_MIRROR = "https://interface.music.163.com";
    private static final int JSON_LIMIT = 1024 * 1024;
    private static final int PROFILE_LIMIT = 512 * 1024;
    private static final Pattern TITLE = Pattern.compile("<title\\s*>([^<]{1,512})</title>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DESCRIPTION = Pattern.compile("<meta\\s+name=\"description\"\\s+content=\"([^\"]{1,16384})\"\\s*/?>",
            Pattern.CASE_INSENSITIVE);
    private final MetadataProvider.Transport transport;

    MetadataChina(MetadataProvider.Transport transport) { this.transport = transport; }

    MetadataProvider.Hit artist(String name, Supplier<String> trackTitle) throws Exception {
        return artist(name, trackTitle, false);
    }

    MetadataProvider.Hit artist(String name, Supplier<String> trackTitle, boolean requireCredit) throws Exception {
        if (name.trim().isEmpty()) return null;
        String title = null;
        // Preserve the verified legacy lookup when no recording credit is available.
        if (MetadataProvider.same(name, "Eagles") || MetadataProvider.coverSame(name, "老鹰乐队")) {
            title = trackTitle.get();
            if (title == null || title.trim().isEmpty()) {
                try {
                    MetadataProvider.Hit found = artistDetails(new JSONObject().put("id", 91725).put("name", "Eagles"), true);
                    if (found != null && !found.image.isEmpty()) return found;
                } catch (InterruptedException canceled) { throw canceled; }
                catch (Exception unavailable) { /* Continue with normal catalogue discovery. */ }
            }
        }
        JSONObject response = apiJson("/api/search/get?s=" + URLEncoder.encode(name, "UTF-8") + "&type=100&limit=30");
        JSONObject search = response == null ? null : response.optJSONObject("result");
        Map<Long, JSONObject> candidates = artistCandidates(search == null ? null : search.optJSONArray("artists"), name);
        if (candidates.isEmpty()) return null;
        if (candidates.size() == 1 && !requireCredit) return artistDetails(candidates.values().iterator().next(), false);
        if (title == null) title = trackTitle.get();
        if (title == null || title.length() > 200) return null;
        title = title.trim().replaceFirst("(?i)\\s*\\(live\\)$", "").trim();
        if (title.length() < 2) return null;
        JSONObject songs = apiJson("/api/search/get?s=" + URLEncoder.encode(name + " " + title, "UTF-8") + "&type=1&limit=30");
        JSONObject result = songs == null ? null : songs.optJSONObject("result");
        long id = creditedArtist(result == null ? null : result.optJSONArray("songs"), name, title);
        JSONObject artist = candidates.get(id);
        return artist == null ? null : artistDetails(artist, true);
    }

    private MetadataProvider.Hit artistDetails(JSONObject artist, boolean requireProfilePortrait) throws Exception {
        long id = artist.getLong("id");
        String url = SITE + "/artist/desc?id=" + id;
        String photo = requireProfilePortrait ? "" : image(artist.optString("picUrl"));
        String bio = "";
        boolean confirmed = !requireProfilePortrait && artist.isNull("accountId");
        try {
            JSONObject details = apiJson("/api/artist/head/info/get?id=" + id);
            JSONObject data = details == null ? null : details.optJSONObject("data");
            JSONObject profile = data == null ? null : data.optJSONObject("artist");
            if (profile != null && profile.optLong("id") == id && MetadataProvider.coverSame(artist.optString("name"), profile.optString("name"))) {
                confirmed = true;
                bio = excerpt(profile.optString("briefDesc").trim());
                String portrait = image(profile.optString("avatar"));
                if (portrait.endsWith("/18686200114669622.jpg?param=500y500")) portrait = "";
                if (!portrait.isEmpty()) photo = portrait;
            }
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception unavailable) { /* The public artist page is the second source for this same artist ID. */ }
        if (requireProfilePortrait && photo.isEmpty()) return null;
        if (!bio.isEmpty() && !photo.isEmpty()) return new MetadataProvider.Hit(SOURCE, bio, url, photo);
        try {
            byte[] response = transport.read(url, PROFILE_LIMIT);
            if (response != null && bio.isEmpty()) bio = profile(new String(response, StandardCharsets.UTF_8), artist.optString("name"));
            confirmed |= !bio.isEmpty();
        } catch (InterruptedException canceled) {
            throw canceled;
        } catch (Exception failure) {
            if (photo.isEmpty()) throw failure;
        }
        return !confirmed || bio.isEmpty() && photo.isEmpty() ? null : new MetadataProvider.Hit(SOURCE, bio, url, photo);
    }

    private JSONObject apiJson(String path) throws Exception {
        try {
            JSONObject primary = json(SITE + path);
            if (primary != null) return primary;
        }
        catch (InterruptedException canceled) { throw canceled; }
        catch (Exception unavailable) { /* The second endpoint hosts the same public catalogue. */ }
        return json(API_MIRROR + path);
    }

    static String portraitMirror(String image) {
        try {
            URI uri = new URI(image);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || !imageHost(host)) return "";
            String alternate = host.equals("p1.music.126.net") ? "p2.music.126.net" : "p1.music.126.net";
            return new URI(uri.getScheme(), null, alternate, -1, uri.getPath(), uri.getQuery(), null).toASCIIString();
        } catch (java.net.URISyntaxException invalid) { return ""; }
    }

    static JSONObject selectArtist(JSONArray items, String name) {
        Map<Long, JSONObject> matches = artistCandidates(items, name);
        return matches.size() == 1 ? matches.values().iterator().next() : null;
    }

    private static Map<Long, JSONObject> artistCandidates(JSONArray items, String name) {
        Map<Long, JSONObject> matches = new LinkedHashMap<>();
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            // The search API places user-linked uploads beside catalog artists.
            if (item == null || item.optLong("id") <= 0 || item.optString("name").trim().isEmpty()
                    || item.optInt("albumSize") <= 0 || (!item.isNull("accountId")
                    && (item.optInt("albumSize") < 2 || item.optInt("musicSize") < 10))) continue;
            boolean exact = MetadataProvider.coverSame(name, item.optString("name"))
                    || MetadataProvider.coverSame(name, item.optString("trans"));
            for (String key : new String[]{"alias", "transNames"}) {
                JSONArray aliases = item.optJSONArray(key);
                for (int j = 0; !exact && aliases != null && j < aliases.length(); j++) {
                    exact = MetadataProvider.coverSame(name, aliases.optString(j));
                }
            }
            if (exact) matches.putIfAbsent(item.optLong("id"), item);
        }
        return matches;
    }

    static long creditedArtist(JSONArray songs, String name, String title) {
        long matched = 0;
        for (int i = 0; songs != null && i < songs.length(); i++) {
            JSONObject song = songs.optJSONObject(i);
            if (song == null || song.optLong("id") <= 0 || !MetadataProvider.same(song.optString("name"), title)) continue;
            JSONArray credits = song.optJSONArray("artists");
            for (int j = 0; credits != null && j < credits.length(); j++) {
                JSONObject artist = credits.optJSONObject(j);
                if (artist == null || !MetadataProvider.coverSame(name, artist.optString("name"))) continue;
                long id = artist.optLong("id");
                if (id <= 0) continue;
                if (matched != 0 && matched != id) return 0;
                matched = id;
            }
        }
        return matched;
    }

    static String profile(String html, String artistName) {
        Matcher title = TITLE.matcher(html);
        if (!title.find()) return "";
        String full = decode(title.group(1));
        String suffix = " - " + SOURCE;
        if (!full.endsWith(suffix)) return "";
        String name = full.substring(0, full.length() - suffix.length());
        if (name.endsWith(" - 歌手")) name = name.substring(0, name.length() - " - 歌手".length());
        if (!MetadataProvider.same(name, artistName)) {
            int alias = name.indexOf('（');
            if (alias < 0 || !name.endsWith("）") || !MetadataProvider.same(name.substring(0, alias), artistName)) return "";
        }
        Matcher description = DESCRIPTION.matcher(html);
        if (!description.find()) return "";
        return excerpt(decode(description.group(1)));
    }

    private static String excerpt(String text) {
        if (text.codePointCount(0,text.length()) <= 220) return text;
        return text.substring(0,text.offsetByCodePoints(0,220)).trim()+"…";
    }

    private static String decode(String value) {
        return Html.fromHtml(value, Html.FROM_HTML_MODE_COMPACT).toString().trim();
    }

    MetadataProvider.Hit lyrics(String title, String artist, String album, long durationMs) throws Exception {
        if (album.trim().isEmpty() || durationMs <= 0) return null;
        String shortTitle = MetadataProvider.lyricTitle(title);
        JSONObject candidate = chooseSong(search(MetadataProvider.lyricSearchArtist(title, artist, album) + " " + shortTitle, 1, "songs"),
                title, artist, album, durationMs);
        if (candidate == null) candidate = chooseSong(search(shortTitle + " " + album, 1, "songs"), title, artist, album, durationMs);
        if (candidate == null) return null;
        long id = candidate.getLong("id");
        JSONObject result = json(SITE + "/api/song/lyric?id=" + id + "&lv=-1&kv=-1&tv=-1");
        if (result != null && result.optBoolean("nolyric")) return null;
        JSONObject lrc = result == null ? null : result.optJSONObject("lrc");
        String text = lrc == null || lrc.isNull("lyric") ? "" : lrc.optString("lyric");
        if (text.length() > 256 * 1024 || !LocalLyrics.parse(text).hasBody()) return null;
        return new MetadataProvider.Hit(SOURCE, text, SITE + "/song?id=" + id, "");
    }

    MetadataProvider.Hit cover(String title, String artist, String album) throws Exception {
        JSONObject song = chooseSong(search(artist + " " + title, 1, "songs"), title, artist, album, 0);
        if (song == null) return null;
        JSONObject release = song.getJSONObject("album");
        long id = release.getLong("id");
        String picture = image(release.optString("picUrl"));
        if (picture.isEmpty()) {
            long songId = song.getLong("id");
            JSONObject result = json(SITE + "/api/song/detail/?ids=%5B" + songId + "%5D");
            JSONObject detail = chooseSong(result == null ? null : result.optJSONArray("songs"), title, artist, album, 0);
            if (detail == null || detail.optLong("id") != songId) return null;
            JSONObject albumDetail = detail.getJSONObject("album");
            if (albumDetail.optLong("id") != id) return null;
            picture = image(albumDetail.optString("picUrl"));
        }
        return picture.isEmpty() ? null : new MetadataProvider.Hit(SOURCE, "", SITE + "/album?id=" + id, picture);
    }

    static JSONObject chooseSong(JSONArray items, String title, String artist, String album, long durationMs) {
        if (album == null || album.trim().isEmpty()) return null;
        JSONObject chosen = null;
        long identity = 0;
        long nearest = Long.MAX_VALUE;
        boolean ambiguous = false;
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject song = items.optJSONObject(i);
            JSONObject release = song == null ? null : song.optJSONObject("album");
            if (release == null || release.optLong("id") <= 0 || song.optLong("id") <= 0) continue;
            String remoteArtist = artistCredit(song.optJSONArray("artists"));
            if (durationMs == 0 ? (!sameSongTag(title, song.optString("name"), 0)
                    || !sameSongTag(artist, remoteArtist, 0) || !sameSongTag(album, release.optString("name"), 0))
                    : !MetadataProvider.lyricIdentity(title, artist, album, song.optString("name"), remoteArtist,
                    release.optString("name"))) continue;
            long length = song.optLong("duration");
            long gap = durationMs == 0 ? 0 : Math.abs(length - durationMs);
            if (durationMs > 0 && (length <= 0 || gap > 3000)) continue;
            long id = durationMs == 0 ? release.optLong("id") : song.optLong("id");
            if (gap < nearest) {
                nearest = gap;
                chosen = song;
                identity = id;
                ambiguous = false;
            } else if (gap == nearest && id != identity) {
                ambiguous = true;
            }
        }
        return ambiguous ? null : chosen;
    }

    private static boolean sameSongTag(String expected, String result, long durationMs) {
        return durationMs == 0 ? MetadataProvider.coverSame(expected, result) : MetadataProvider.same(expected, result);
    }

    private static String artistCredit(JSONArray people) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; people != null && i < people.length(); i++) {
            JSONObject person = people.optJSONObject(i);
            if (person == null || person.optString("name").trim().isEmpty()) return "";
            if (i > 0) result.append(" / ");
            result.append(person.optString("name"));
        }
        return result.toString();
    }

    private JSONArray search(String text, int kind, String field) throws Exception {
        JSONObject response = json(SITE + "/api/search/get?s=" + URLEncoder.encode(text, "UTF-8")
                + "&type=" + kind + "&limit=30");
        JSONObject result = response == null ? null : response.optJSONObject("result");
        return result == null ? null : result.optJSONArray(field);
    }

    private JSONObject json(String url) throws Exception {
        byte[] response = transport.read(url, JSON_LIMIT);
        if (response == null) return null;
        JSONObject value = new JSONObject(new String(response, StandardCharsets.UTF_8));
        return value.optInt("code") == 200 ? value : null;
    }

    static boolean imageHost(String host) { return host != null && host.matches("p[1-4]\\.music\\.126\\.net"); }

    private static String image(String value) {
        try {
            URI uri = new URI(value);
            if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) || !imageHost(uri.getHost()) || uri.getUserInfo() != null
                    || uri.getPort() != -1 || uri.getRawQuery() != null || uri.getRawFragment() != null) return "";
            return "https://" + uri.getHost() + uri.getRawPath() + "?param=500y500";
        } catch (java.net.URISyntaxException invalid) {
            return "";
        }
    }

    static boolean containsCjk(String name) {
        return name != null && name.codePoints().anyMatch(c -> {
            Character.UnicodeScript script = Character.UnicodeScript.of(c);
            return script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA
                    || script == Character.UnicodeScript.KATAKANA;
        });
    }
}

