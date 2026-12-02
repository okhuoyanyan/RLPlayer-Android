package org.rlplayer.android;

import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

final class MetadataChinaChecks {
    private static final String PORTRAIT = "https://p1.music.126.net/example/123.jpg";
    private static final String COVER = "https://p2.music.126.net/example/456.jpg";

    static String fixed() throws Exception {
        JSONObject exact = artist(10, "张艺人", "Named Artist");
        JSONObject lookalike = artist(11, "张艺人巡演纪念", "Other Artist");
        JSONObject user = artist(12, "Named Artist", "张艺人").put("accountId", 120);
        JSONArray artists = new JSONArray().put(user).put(lookalike).put(exact);
        require(MetadataChina.selectArtist(artists, "Named Artist").getLong("id") == 10,
                "exact official bilingual alias beats user account");
        require(MetadataChina.selectArtist(artists, "张艺") == null, "substring does not select an artist");
        require(MetadataChina.selectArtist(new JSONArray(artists.toString()).put(artist(13, "同名作者", "Named Artist")),
                "Named Artist") == null, "ambiguous alias is rejected");
        String description = "<title>张艺人（Named Artist） - 网易云音乐</title>"
                + "<meta name=\"description\" content=\"中文音乐人 &amp; 作曲者\" />";
        require(MetadataChina.profile(description, "张艺人").equals("中文音乐人 & 作曲者"), "verified source biography");
        require(MetadataChina.profile(description, "张艺人巡演纪念").isEmpty(), "different profile page is ignored");

        JSONObject correct = song(23, "曲目", "张艺人", 160000, 31, "专辑");
        JSONObject wrongName = song(24, "曲目 (现场版)", "张艺人", 160000, 31, "专辑");
        JSONObject wrongArtist = song(25, "曲目", "张艺人巡演纪念", 160000, 31, "专辑");
        JSONArray songs = new JSONArray().put(wrongName).put(wrongArtist).put(correct);
        require(MetadataChina.chooseSong(songs, "曲目", "张艺人", "专辑", 160100).getLong("id") == 23,
                "strict track, artist, release and duration");
        require(MetadataChina.chooseSong(songs, "曲目", "张艺人", "另一个专辑", 160100) == null
                        && MetadataChina.chooseSong(songs, "曲目", "张艺人", "专辑", 166000) == null,
                "wrong album and duration rejected");
        JSONArray conflict = new JSONArray(songs.toString()).put(song(27, "曲目", "张艺人", 160000, 32, "专辑"));
        require(MetadataChina.chooseSong(conflict, "曲目", "张艺人", "专辑", 0) == null
                        && MetadataChina.chooseSong(conflict, "曲目", "张艺人", "专辑", 160100) == null,
                "simultaneous title match with conflicting release or recording rejected");

        JSONObject albumSong = new JSONObject(correct.toString());
        albumSong.getJSONObject("album").put("picUrl", COVER);
        MetadataProvider provider = new MetadataProvider((url, limit) -> {
            if (url.contains(MetadataQqLyrics.CATALOG_PATH)) return MetadataChecks.emptyQqCatalog();
            if (url.contains("type=100")) return json("result", new JSONObject().put("artists", artists));
            if (url.contains("/artist/desc?")) return description.getBytes(StandardCharsets.UTF_8);
            if (url.contains("type=1")) return json("result", new JSONObject().put("songs", songs));
            if (url.contains("/api/song/lyric")) return json("lrc", new JSONObject().put("lyric", "[00:04.00]测试歌词"));
            if (url.contains("/api/song/detail/")) return json("songs", new JSONArray().put(albumSong));
            return null;
        });
        MetadataProvider.Hit portrait = provider.artist("Named Artist");
        require(portrait != null && portrait.source.equals(MetadataChina.SOURCE) && portrait.image.startsWith(PORTRAIT)
                && portrait.url.endsWith("id=10") && !portrait.text.isEmpty(), "official artist image and credited profile");
        MetadataProvider.Hit lyrics = provider.lyrics("曲目", "张艺人", "专辑", 160100);
        require(lyrics != null && lyrics.url.endsWith("id=23") && LocalLyrics.parse(lyrics.text).timed, "domestic lyric fallback");
        MetadataProvider.Hit cover = provider.cover("曲目", "张艺人", "专辑", "张艺人");
        require(cover != null && cover.image.startsWith(COVER) && cover.url.endsWith("id=31"), "domestic album art fallback");
        require(!portrait.image.equals(cover.image) && !MetadataChina.imageHost("p1.music.126.net.example.org"),
                "portrait differs from album artwork and image host must be exact");
        creditedPortrait();
        return "NETEASE_FIXED 官方姓名与别名、用户账号排除、曲目信用区分同名、冲突与占位图拒绝、独立艺人头像、严格曲目与时长";
    }

    private static void creditedPortrait() throws Exception {
        String name = "Example Person", title = "Example Song";
        JSONArray candidates = new JSONArray().put(artist(11, name, "").put("picUrl", COVER))
                .put(artist(12, name, "").put("picUrl", COVER));
        JSONObject match = song(21, title, name, 160000, 31, "Release");
        match.getJSONArray("artists").getJSONObject(0).put("id", 12);
        JSONObject otherTitle = new JSONObject(match.toString()).put("name", "An unrelated title");
        otherTitle.getJSONArray("artists").getJSONObject(0).put("id", 11);
        JSONArray good = new JSONArray().put(otherTitle).put(match).put(new JSONObject(match.toString()).put("id", 22));
        JSONObject conflict = new JSONObject(match.toString()).put("id", 23);
        conflict.getJSONArray("artists").getJSONObject(0).put("id", 11);
        require(MetadataChina.creditedArtist(good, name, title) == 12, "one ID across multiple issues of a song");
        require(MetadataChina.creditedArtist(new JSONArray(good.toString()).put(conflict), name, title) == 0,
                "simultaneous matching credits for distinct artists must be rejected");

        AtomicReference<JSONArray> songs = new AtomicReference<>(good);
        JSONObject profile = new JSONObject().put("id", 12).put("name", name).put("avatar", PORTRAIT)
                .put("briefDesc", "Profile of the recording artist");
        MetadataChina catalogue = new MetadataChina((url, limit) -> {
            if (url.contains("type=100")) return json("result", new JSONObject().put("artists", candidates));
            if (url.contains("type=1")) return json("result", new JSONObject().put("songs", songs.get()));
            if (url.endsWith("/api/artist/head/info/get?id=12")) return json("data", new JSONObject().put("artist", profile));
            throw new AssertionError("unexpected artist endpoint " + url);
        });
        require(catalogue.artist(name, () -> "") == null, "no recording title leaves the same-name artists unresolved");
        MetadataProvider.Hit found = catalogue.artist(name, () -> title + " (Live)");
        require(found != null && found.url.endsWith("id=12") && found.image.startsWith(PORTRAIT),
                "song credit verifies the profile and retrieves its independent avatar");
        songs.set(new JSONArray(good.toString()).put(conflict));
        require(catalogue.artist(name, () -> title) == null, "a matching conflict skips the independent avatar");
        songs.set(good);
        profile.put("id", 11);
        require(catalogue.artist(name, () -> title) == null, "wrong profile ID must not use a cover in the directory row");
        profile.put("id", 12).put("avatar", "https://p1.music.126.net/example/18686200114669622.jpg");
        require(catalogue.artist(name, () -> title) == null, "the service's default portrait must not be cached");
    }

    static String live() throws Exception {
        MetadataProvider.Transport http = (url, limit) -> {
            java.net.URL target = new java.net.URL(url);
            try {
                byte[] bytes = MetadataProvider.fetch(url, limit);
                String phase = bytes == null ? "missing" : "bytes=" + bytes.length;
                if (bytes != null && target.getPath().endsWith("/desc")) {
                    String html = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                    java.util.regex.Matcher title = java.util.regex.Pattern.compile("<title[^>]*>([^<]+)</title>").matcher(html);
                    phase += " title=" + (title.find() ? title.group(1) : "missing") + " hasDescription=" + html.contains("name=\"description\"");
                }
                android.util.Log.i("RLMetaCheck", target.getHost() + target.getPath() + " " + phase);
                return bytes;
            } catch (Exception ex) {
                android.util.Log.i("RLMetaCheck", target.getHost() + target.getPath() + " " + ex.getClass().getSimpleName() + " " + ex.getMessage());
                throw ex;
            }
        };
        MetadataChina china = new MetadataChina(http);
        MetadataProvider provider = new MetadataProvider(http);
        String first = checkArtist(provider, "Jay Chou", 6452);
        String second = checkArtist(provider, "宇多田ヒカル", 18122);
        MetadataProvider.Hit lyrics = china.lyrics("Lemon", "米津玄師", "Lemon", 256000);
        require(lyrics != null && lyrics.url.endsWith("id=536622304") && LocalLyrics.parse(lyrics.text).timed,
                "live domestic Japanese timed lyrics");
        MetadataProvider.Hit cover = china.cover("渡口", "蔡琴", "民歌蔡琴");
        require(cover != null && cover.url.endsWith("id=21430"), "live domestic cover exact album");
        String pixels = dimensions(provider, cover.image);
        return "NETEASE_LIVE_ARTIST " + first + "\nNETEASE_LIVE_ARTIST " + second
                + "\nNETEASE_LIVE_LYRICS source=" + lyrics.source + " timed=true " + lyrics.url
                + "\nNETEASE_LIVE_COVER source=" + cover.source + " image=" + pixels + " " + cover.url;
    }

    private static String checkArtist(MetadataProvider provider, String name, long id) throws Exception {
        MetadataProvider.Hit item = provider.artist(name);
        require(item != null && item.source.equals(MetadataChina.SOURCE) && item.url.endsWith("id=" + id)
                && !item.text.isEmpty() && !item.image.isEmpty(), "live domestic artist bio + portrait: " + name
                + (item == null ? " no hit" : " source=" + item.source + " bio=" + item.text.length() + " portrait=" + !item.image.isEmpty()));
        return name + " source=" + item.source + " bioChars=" + item.text.length() + " image="
                + dimensions(provider, item.image) + " " + item.url;
    }

    private static String dimensions(MetadataProvider provider, String image) throws Exception {
        byte[] data = provider.image(image);
        require(data != null && data.length > 0, "live image bytes");
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        require(bounds.outWidth > 0 && bounds.outHeight > 0, "known image format");
        return bounds.outWidth + "x" + bounds.outHeight + "/" + data.length + "B";
    }

    private static JSONObject artist(int id, String name, String alias) throws Exception {
        return new JSONObject().put("id", id).put("name", name).put("alias", new JSONArray().put(alias))
                .put("albumSize", 4).put("picUrl", PORTRAIT);
    }

    private static JSONObject song(int id, String title, String artist, int duration, int release, String album)
            throws Exception {
        return new JSONObject().put("id", id).put("name", title).put("duration", duration)
                .put("artists", new JSONArray().put(new JSONObject().put("name", artist)))
                .put("album", new JSONObject().put("id", release).put("name", album));
    }

    private static byte[] json(String field, Object value) throws Exception {
        return new JSONObject().put("code", 200).put(field, value).toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

