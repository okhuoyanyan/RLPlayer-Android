package org.rlplayer.android;

import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

final class MetadataProviderContract {
    public static void main(String[] args) throws Exception {
        mock();
        qqLyricsMock();
        if (args.length == 1 && "lyrics-live".equals(args[0])) {
            liveLyrics();
            return;
        }
        System.out.println("METADATA_HOST_PASS LRCLIB strict matching/timeline, iTunes selection, CAA fallback, Wikipedia disambiguation");
        if (args.length == 1 && "live".equals(args[0])) {
            MetadataProvider provider = new MetadataProvider(MetadataProvider.publicTransport());
            attempt("lyrics", () -> {
                MetadataProvider.Hit hit = provider.lyrics("Let It Be", "The Beatles", "Let It Be", 243000);
                return hit == null ? "no match" : hit.source + " timed=" + LocalLyrics.parse(hit.text).timed;
            });
            attempt("tf-destiny", () -> lyricReport(provider.lyrics("不由己", "陈彼得/游戏科学/8082Audio",
                    "《黑神话：悟空》游戏音乐精选集", 284408)));
            attempt("tf-koibumi", () -> lyricReport(provider.lyrics("恋文 (情书)", "VISUAL ARTS", "Rewrite Original SoundTrack", 388200)));
            attempt("tf-hotel", () -> lyricReport(provider.lyrics("Hotel California", "Eagles", "The Very Best of Eagles", 432093)));
            attempt("chen-portrait", () -> {
                MetadataProvider.Hit hit = provider.artist("陈彼得");
                byte[] bytes = hit == null ? null : provider.image(hit.image);
                require(bytes != null && hit.url.endsWith("id=2168"), "official singer ID and photo");
                java.awt.image.BufferedImage photo = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                require(photo != null, "verified portrait image");
                return hit.source + " official artist 2168 " + photo.getWidth() + "x" + photo.getHeight();
            });
            attempt("eagles-portrait", () -> {
                MetadataProvider.Hit hit = provider.artist("Eagles");
                byte[] bytes = hit == null ? null : provider.image(hit.image);
                require(bytes != null && hit.url.endsWith("id=91725"), "verified Eagles artist ID, separate from The Eagles");
                java.awt.image.BufferedImage photo = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                require(photo != null, "verified band portrait image");
                return hit.source + " official band 91725 " + photo.getWidth() + "x" + photo.getHeight();
            });
            attempt("cover", () -> {
                MetadataProvider.Hit hit = provider.cover("Come Together", "The Beatles", "Abbey Road (Remastered)", "");
                return hit == null ? "no match" : hit.source + " imageBytes=" + provider.image(hit.image).length;
            });
            attempt("eagles-album", () -> {
                java.util.concurrent.atomic.AtomicReference<java.awt.image.BufferedImage> decoded = new java.util.concurrent.atomic.AtomicReference<>();
                MetadataProvider.Hit hit = provider.cover("Hotel California", "Eagles", "The Very Best of Eagles", "", value -> {
                    byte[] image = provider.image(value.image);
                    if (image == null || image.length < 3 || (image[0] & 255) != 255 || (image[1] & 255) != 216) return false;
                    decoded.set(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(image)));
                    return decoded.get() != null;
                });
                require(hit != null && hit.url.contains("636866317"), "exact Eagles release");
                require(decoded.get().getWidth() == 600 && decoded.get().getHeight() == 600, "official Eagles 600×600 JPEG");
                return hit.source + " exact album JPEG " + decoded.get().getWidth() + "x" + decoded.get().getHeight();
            });
            attempt("accardo-album", () -> {
                MetadataProvider.Hit hit = provider.cover("24 Caprices for Violin, Op. 1 - No. 24 in A Minor", "Salvatore Accardo",
                        "Paganini: Diabolus in Musica", "");
                require(hit != null && hit.url.contains("1452219696"), "exact Accardo release");
                java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(provider.image(hit.image)));
                require(image != null, "original Accardo album image");
                return hit.source + " exact Accardo album " + image.getWidth() + "x" + image.getHeight();
            });
            attempt("artist", () -> {
                MetadataProvider.Hit hit = provider.artist("Ringo Starr");
                return hit == null ? "no match" : hit.source + " bioChars=" + hit.text.length() + " imageBytes=" + provider.image(hit.image).length;
            });
        }
    }

    private static void qqLyricsMock() throws Exception {
        JSONObject catalog = new JSONObject().put("name", "Album");
        JSONArray credit = new JSONArray().put(new JSONObject().put("name", "Artist"));
        String original = "original1234";
        JSONArray songs = new JSONArray()
                .put(new JSONObject().put("title", "Track (Instrumental)").put("mid", "instrumental1")
                        .put("interval", 120).put("album", catalog).put("singer", credit))
                .put(new JSONObject().put("title", "Track").put("mid", original)
                        .put("interval", 120).put("album", catalog).put("singer", credit));
        java.util.concurrent.atomic.AtomicBoolean catalogAvailable = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger desktopSearches = new java.util.concurrent.atomic.AtomicInteger();
        MetadataProvider.Transport fake = new MetadataProvider.Transport() {
            @Override public byte[] read(String url, int maximum) throws Exception {
                if (url.contains("/api/get")) return bytes(lyrics("Track", "Artist", 120, null));
                if (!url.contains(MetadataQqLyrics.CATALOG_PATH) || !catalogAvailable.get()) return null;
                return bytes(new JSONObject().put("code", 0).put("subcode", 0)
                        .put("data", new JSONObject().put("song", new JSONObject().put("list", songs))));
            }
            @Override public byte[] post(String url, byte[] body, int maximum) throws Exception {
                JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8)).getJSONObject("req_1");
                JSONObject data;
                if (req.getString("method").equals("DoSearchForQQMusicDesktop")) {
                    desktopSearches.incrementAndGet();
                    data = new JSONObject().put("body", new JSONObject().put("song", new JSONObject().put("list", songs)));
                } else {
                    require(req.getJSONObject("param").getString("songMID").equals(original), "lyrics query must use original recording ID");
                    data = new JSONObject().put("lyric", java.util.Base64.getEncoder()
                            .encodeToString("[00:01.50]fixture one\n[00:03.00]fixture two".getBytes(StandardCharsets.UTF_8)));
                }
                return bytes(new JSONObject().put("code", 0).put("req_1", new JSONObject().put("code", 0).put("data", data)));
            }
        };
        MetadataProvider provider = new MetadataProvider(fake);
        require(provider.lyrics("Track", "Artist", "Album", 120000).source.equals(MetadataQqLyrics.SOURCE),
                "synchronized QQ candidate must win over plain LRCLIB");
        MetadataQqLyrics qq = new MetadataQqLyrics(fake);
        require(qq.lyrics("Track", "Artist", "", 120000).url.endsWith(original), "unique recording with missing album");
        require(desktopSearches.get() == 0, "valid public catalogue does not need desktop search");
        catalogAvailable.set(false);
        require(qq.lyrics("Track", "Artist", "Album", 120000).url.endsWith(original)
                && desktopSearches.get() == 1, "desktop fallback after unavailable public catalogue");
        catalogAvailable.set(true);
        songs.put(new JSONObject().put("title", "Track").put("mid", "unlabelled123").put("interval", 121)
                .put("singer", credit));
        require(qq.lyrics("Track", "Artist", "", 120000) == null && desktopSearches.get() == 1,
                "ambiguous recording with missing album stays rejected");
    }

    private static void liveLyrics() throws Exception {
        MetadataProvider provider = new MetadataProvider(MetadataProvider.publicTransport());
        String title = "不由己", artist = "陈彼得/游戏科学/8082Audio", album = "《黑神话：悟空》游戏音乐精选集";
        MetadataProvider.LyricReport report = provider.lyricCandidates(title, artist, album, 284408);
        for (MetadataProvider.LyricAvailability availability : report.sources()) {
            long count = report.candidates().stream().filter(hit -> hit.source.equals(availability.source())).count();
            System.out.println(availability.source() + " " + availability.status() + " candidates=" + count);
            for (MetadataProvider.Hit hit : report.candidates()) {
                if (!hit.source.equals(availability.source())) continue;
                LocalLyrics document = LocalLyrics.parse(hit.text);
                long timestamps = document.lines.stream().filter(line -> document.timed && line.timeMs >= 0).count();
                System.out.println("  " + lyricReport(hit) + " rowTimestamps=" + timestamps + " url=" + hit.url);
            }
        }
        MetadataQqLyrics qq = new MetadataQqLyrics(MetadataProvider.publicTransport());
        verifyLiveQq(qq, "晴天", "周杰伦", "叶惠美", 269000, "0039MnYb0qxYhV");
        verifyLiveQq(qq, "十年", "陈奕迅", "黑白灰", 205000, "001OyHbk2MSIi4");
        verifyLiveQq(qq, title, artist, album, 284408, "003EMnVK25cUv8");
        MetadataProvider.Hit unlabelled = new MetadataQqLyrics(MetadataProvider.publicTransport()).lyrics(title, artist, "", 284408);
        require(unlabelled != null && unlabelled.url.endsWith("/003EMnVK25cUv8"), "unlabelled source must match original recording");
        System.out.println("QQ without album: " + lyricReport(unlabelled) + " url=" + unlabelled.url);
    }

    private static void verifyLiveQq(MetadataQqLyrics qq, String title, String artist, String album,
                                     long duration, String expected) throws Exception {
        MetadataProvider.Hit hit = qq.lyrics(title, artist, album, duration);
        require(hit != null && hit.url.endsWith("/" + expected) && LocalLyrics.parse(hit.text).timed,
                "QQ catalogue must identify the expected original recording for " + title);
        System.out.println("QQ public catalogue " + title + ": " + lyricReport(hit) + " url=" + hit.url);
    }

    private static String lyricReport(MetadataProvider.Hit hit) {
        if (hit == null) return "no safe match";
        LocalLyrics song = LocalLyrics.parse(hit.text);
        return hit.source + " timed=" + song.timed + " lines=" + song.lines.size() + " instrumental=" + hit.instrumental;
    }

    private static void mock() throws Exception {
        JSONObject wrongMatch = lyrics("Track (Live)", "Artist", 120, "[00:01.00]wrong");
        JSONObject rightMatch = lyrics("Track", "Artist", 120, "[00:01.50]first\n[00:04.00]second");
        MetadataProvider lrclib = new MetadataProvider((url, max) -> url.contains("/api/get") ? bytes(wrongMatch)
                : bytes(new JSONArray().put(lyrics("Track", "Other Artist", 120, "[00:01]wrong"))
                    .put(lyrics("Track", "Artist", 130, "[00:01]wrong")).put(rightMatch)));
        LocalLyrics actual = LocalLyrics.parse(lrclib.lyrics("Track", "Artist", "Album", 120000).text);
        require(actual.timed && actual.active(1499) == -1 && actual.active(1500) == 0 && actual.active(4000) == 1, "time and exact fallback");
        rightMatch.put("syncedLyrics", JSONObject.NULL);
        actual = LocalLyrics.parse(lrclib.lyrics("Track", "Artist", "Album", 120000).text);
        require(!actual.timed && actual.lines.get(0).text.equals("plain"), "JSON null does not become a lyric");

        JSONObject exactPlain = lyrics("Track", "Artist", 120, null);
        MetadataProvider invalidSearch = new MetadataProvider((url, max) -> {
            if (url.contains("/api/get")) return bytes(exactPlain);
            if (url.contains("/api/search")) return bytes(new JSONObject().put("unexpected", true));
            return null;
        });
        require(invalidSearch.lyrics("Track", "Artist", "Album", 120000).text.equals("plain"),
                "malformed LRCLIB search preserves exact plain lyrics");
        exactPlain.put("instrumental", true);
        require(invalidSearch.lyrics("Track", "Artist", "Album", 120000).instrumental,
                "malformed LRCLIB search preserves exact instrumental result");
        MetadataProvider canceledSearch = new MetadataProvider((url, max) -> {
            if (url.contains("/api/get")) return bytes(exactPlain);
            throw new InterruptedException();
        });
        try {
            canceledSearch.lyrics("Track", "Artist", "Album", 120000);
            throw new AssertionError("interrupted LRCLIB search must propagate");
        } catch (InterruptedException expected) { }

        JSONObject apple = new JSONObject().put("results", new JSONArray()
                .put(apple("Wrong Artist", "Album", "Track"))
                .put(apple("Artist", "Album 2", "Track")).put(apple("Artist", "Album", "Track")));
        MetadataProvider covers = new MetadataProvider((url, max) -> bytes(apple));
        require(covers.cover("Track", "Artist", "Album", "").source.equals("iTunes"), "strict iTunes choice");
        String firstArt = "https://is1-ssl.mzstatic.com/primary.jpg", secondArt = "https://is1-ssl.mzstatic.com/alternate.jpg";
        MetadataProvider coverFallback = new MetadataProvider((url, max) -> {
            JSONObject release = apple("Artist", "Album", "Track");
            release.put("artworkUrl100", url.contains("country=US") ? firstArt : secondArt);
            return bytes(new JSONObject().put("results", new JSONArray().put(release)));
        });
        require(coverFallback.cover("Track", "Artist", "Album", "", candidate -> {
            if (candidate.image.equals(firstArt)) throw new java.io.IOException("mock invalid image");
            return true;
        }).image.equals(secondArt), "alternate store after primary image failure");
        String originalArt = "https://is1-ssl.mzstatic.com/image/thumb/Music/test.jpg/100x100bb.jpg";
        String largeArt = originalArt.replace("100x100", "600x600");
        MetadataProvider appleSizes = new MetadataProvider((url, max) -> bytes(new JSONObject().put("results",
                new JSONArray().put(apple("Artist", "Album", "Track").put("artworkUrl100", originalArt)))));
        require(appleSizes.cover("Track", "Artist", "Album", "", candidate -> true).image.equals(largeArt),
                "known official Apple endpoint prefers 600px");
        java.util.ArrayList<String> tried = new java.util.ArrayList<>();
        require(appleSizes.cover("Track", "Artist", "Album", "", candidate -> {
            tried.add(candidate.image);
            if (candidate.image.equals(largeArt)) throw new java.io.IOException("600px unavailable");
            return true;
        }).image.equals(originalArt) && tried.equals(java.util.Arrays.asList(largeArt, originalArt)),
                "large image failure immediately tries original before another provider");
        String movement = "24 Caprices for Violin, Op. 1: No. 24 in A Minor";
        MetadataProvider classical = new MetadataProvider((url, max) -> bytes(new JSONObject().put("results", new JSONArray()
                .put(apple("Salvatore Accardo", "Paganini: Diabolus in Musica", movement.replace("No. 24", "No. 5")).put("collectionViewUrl", "wrong-movement"))
                .put(apple("Other Artist", "Paganini: Diabolus in Musica", movement).put("collectionViewUrl", "wrong-artist"))
                .put(apple("Salvatore Accardo", "Paganini: Diabolus in Musica (Live)", movement).put("collectionViewUrl", "wrong-release"))
                .put(apple("Salvatore Accardo", "Paganini: Diabolus in Musica", movement).put("collectionViewUrl", "exact-record")))));
        require(classical.cover("24 Caprices for Violin, Op. 1 - No. 24 in A Minor", "Salvatore Accardo",
                "Paganini: Diabolus in Musica", "").url.equals("exact-record"), "classical separator equivalence preserves movement, credit and release");
        apple.put("results", new JSONArray());
        String id = "f34a9f3e-aa1b-4c11-aba6-66ba11e4022e";
        JSONObject brainz = new JSONObject().put("releases", new JSONArray().put(new JSONObject()
            .put("title", "Album").put("id", id).put("release-group", new JSONObject().put("id", id))
            .put("artist-credit", new JSONArray().put(new JSONObject().put("name", "Artist")))));
        covers = new MetadataProvider((url, max) -> bytes(url.contains("apple") ? apple : brainz));
        require(covers.cover("Track", "Artist", "Album", "").image.endsWith(id + "/front-500"), "CAA fallback");
        MetadataProvider wiki = new MetadataProvider((url, max) -> bytes(new JSONObject("{\"query\":{\"pages\":[{\"pageid\":11,\"extract\":\"A musician biography\",\"pageprops\":{\"disambiguation\":\"\"}}]}}")));
        require(wiki.artist("Example") == null, "do not substitute a disambiguation article");
        MetadataProvider independentBand = new MetadataProvider((url, max) -> {
            if (url.startsWith("https://music.163.com/api/artist/")) throw new java.io.IOException("primary API unavailable");
            require(url.startsWith("https://interface.music.163.com/api/artist/head/info/get?id=91725"), "official exact backup entity");
            return bytes(new JSONObject().put("code", 200).put("data", new JSONObject().put("artist", new JSONObject()
                    .put("id", 91725).put("name", "Eagles").put("briefDesc", "American rock band")
                    .put("avatar", "http://p1.music.126.net/portrait-key/portrait.jpg"))));
        });
        MetadataProvider.Hit bandPortrait = independentBand.artist("Eagles", value -> value.image.startsWith("https://p2.music.126.net/"));
        require(bandPortrait != null && bandPortrait.url.endsWith("id=91725")
                && bandPortrait.image.endsWith("/portrait-key/portrait.jpg?param=500y500"),
                "mirror serves the same independent picture after an image failure");
        qqPortrait();
    }

    private static void qqPortrait() throws Exception {
        String title = "Example Song", name = "Example Person", mid = "002OUIDk2T63l5", other = "002dGYUU4SLgTD";
        JSONObject credit = new JSONObject().put("name", name).put("mid", mid).put("id", 18).put("uin", 0);
        JSONObject wrong = new JSONObject(credit.toString()).put("mid", other).put("id", 19);
        JSONObject exact = new JSONObject().put("name", title).put("singer", new JSONArray().put(credit));
        require(MetadataQqPortrait.credit(new JSONArray().put(exact), name, title).equals(mid), "track credit selects the artist MID");
        require(MetadataQqPortrait.credit(new JSONArray().put(exact)
                .put(new JSONObject().put("name", title).put("singer", new JSONArray().put(wrong))), name, title).isEmpty(),
                "conflicting same-name identities are rejected");
        require(!MetadataQqPortrait.validPortrait("<html>not an image</html>".getBytes(StandardCharsets.UTF_8)), "HTML is not a portrait");
        require(!MetadataQqPortrait.portraitLink("https://y.gtimg.cn/music/photo_new/T001R300x300M000" + mid + ".jpg?other"),
                "portrait URLs do not accept arbitrary query parameters");

        MetadataProvider provider = new MetadataProvider((url, maximum) -> {
            if (url.contains("u.y.qq.com")) {
                String query = java.net.URLDecoder.decode(url, StandardCharsets.UTF_8);
                if (query.contains("\"search_type\":0")) return bytes(new JSONObject().put("req", new JSONObject().put("code", 0)
                        .put("data", new JSONObject().put("body", new JSONObject().put("song", new JSONObject()
                                .put("list", new JSONArray().put(exact)))))));
                JSONObject singer = new JSONObject().put("singerName", name).put("singerMID", mid)
                        .put("singerPic", "https://y.gtimg.cn/music/photo_new/T001R150x150M000" + mid + ".jpg");
                return bytes(new JSONObject().put("req", new JSONObject().put("code", 0).put("data", new JSONObject()
                        .put("body", new JSONObject().put("singer", new JSONObject().put("list", new JSONArray().put(singer)))))));
            }
            if (url.contains("wikipedia.org")) return bytes(new JSONObject().put("query", new JSONObject().put("pages", new JSONArray()
                    .put(new JSONObject().put("pageid", 11).put("extract", "Verified biography")
                            .put("terms", new JSONObject().put("description", new JSONArray().put("English singer")))))));
            if (url.contains("musicbrainz.org")) return bytes(new JSONObject().put("count", 0).put("artists", new JSONArray()));
            return null;
        });
        MetadataProvider.Hit hit = provider.artist(name, () -> title, candidate -> true);
        require(hit != null && hit.text.equals("Verified biography") && hit.image.contains("300x300")
                && hit.image.contains(mid) && hit.source.equals("artist-catalogue"), "QQ fallback keeps verified biography and upgrades portrait size");
        MetadataProvider.Hit noAnchor = provider.artist(name, () -> "", candidate -> true);
        require(noAnchor == null || noAnchor.image.isEmpty(), "missing local title never guesses an artist identity");
    }

    private static JSONObject apple(String artist, String album, String title) throws Exception {
        return new JSONObject().put("artistName", artist).put("collectionName", album).put("trackName", title)
                .put("artworkUrl100", "https://is1-ssl.mzstatic.com/image.jpg");
    }
    private static JSONObject lyrics(String title, String artist, int duration, String content) throws Exception {
        return new JSONObject().put("trackName", title).put("artistName", artist).put("albumName", "Album")
                .put("duration", duration).put("syncedLyrics", content).put("plainLyrics", "plain");
    }
    private static byte[] bytes(Object object) { return object.toString().getBytes(StandardCharsets.UTF_8); }
    private static void require(boolean test, String stage) {
        if (!test) throw new AssertionError(stage);
    }
    private interface Probe { String run() throws Exception; }
    private static void attempt(String kind, Probe probe) {
        try { System.out.println("METADATA_HOST_LIVE " + kind + " " + probe.run()); }
        catch (Exception error) { System.out.println("METADATA_HOST_LIVE " + kind + " UNAVAILABLE " + error.getClass().getSimpleName()); }
    }
}
