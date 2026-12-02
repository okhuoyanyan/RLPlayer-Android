package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;

final class MetadataProvider {
    interface Transport {
        byte[] read(String url, int maximum) throws Exception;
        default byte[] post(String url, byte[] body, int maximum) throws Exception { return null; }
    }
    static final String LRCLIB = "LRCLIB", APPLE = "iTunes", CAA = "MusicBrainz / Cover Art Archive";
    private static final int JSON_MAX = 1024 * 1024, IMAGE_MAX = 5 * 1024 * 1024;
    private static long nextBrainzRequest;
    final Transport transport;
    private final MetadataChina china;
    private final MetadataQqLyrics qqLyrics;
    private final MetadataSources policy;
    MetadataProvider(Transport transport) { this(transport,null); }
    MetadataProvider(Transport delegate,MetadataSources policy) {
        this.policy=policy;
        transport=policy==null?delegate:policy.guard(delegate);
        china=new MetadataChina(transport);
        qqLyrics=new MetadataQqLyrics(transport);
    }
    static MetadataProvider configured(android.content.Context context) {
        MetadataSources sources=new MetadataSources(context);
        return new MetadataProvider(publicTransport(sources),sources);
    }
    private java.util.List<String> order(String... defaults) {
        return policy==null?java.util.Arrays.asList(defaults):policy.ordered(defaults);
    }

    static final class Hit {
        final String source, text, url, image;
        final boolean instrumental;
        final String portraitSource, portraitUrl;
        Hit(String source, String text, String url, String image) {
            this(source, text, url, image, false);
        }
        Hit(String source, String text, String url, String image, boolean instrumental) {
            this(source, text, url, image, instrumental, "", "");
        }
        private Hit(String source, String text, String url, String image, boolean instrumental,
                    String portraitSource, String portraitUrl) {
            this.source = source; this.text = text; this.url = url; this.image = image;
            this.instrumental = instrumental;
            this.portraitSource = portraitSource;
            this.portraitUrl = portraitUrl;
        }
    }

    static boolean hasLyricsIdentity(String title, String artist, long durationMs) {
        return durationMs > 0 && !missingTag(title, "未命名音频", "未知曲目", "unknown title")
                && !missingTag(artist, "未知艺人", "unknown artist", "various artists", "群星");
    }

    Hit lyrics(String title, String artist, String album, long durationMs) throws Exception {
        if (!hasLyricsIdentity(title, artist, durationMs)) return null;
        Exception prior = null;
        Hit plain = null;
        Hit instrumental = null;
        var order=MetadataChina.containsCjk(title) ? order(MetadataQqLyrics.SOURCE,LRCLIB,MetadataChina.SOURCE)
                :order(LRCLIB,MetadataChina.SOURCE,MetadataQqLyrics.SOURCE);
        for(String id:order){
            try{
                Hit hit=switch(id){
                    case LRCLIB -> libLyrics(title,artist,album,durationMs);
                    case MetadataChina.SOURCE -> china.lyrics(title,artist,album,durationMs);
                    default -> qqLyrics.lyrics(title,artist,album,durationMs);
                };
                if(timed(hit))return hit;
                if(hit!=null && hit.instrumental)instrumental=hit;
                else if(plain==null)plain=hit;
            } catch(InterruptedException canceled){throw canceled;}
            catch(Exception failed){if(prior==null)prior=failed;}
        }
        if (plain != null) return plain;
        if (instrumental != null) return instrumental;
        if (prior != null) throw prior;
        return null;
    }

    enum LyricStatus { MATCH, NO_MATCH, UNAVAILABLE }
    record LyricAvailability(String source, LyricStatus status) {}
    record LyricReport(java.util.List<Hit> candidates, java.util.List<LyricAvailability> sources) {}

    LyricReport lyricCandidates(String title, String artist, String album, long durationMs) throws Exception {
        return lyricCandidates(title, artist, album, durationMs, source -> {}, partial -> {});
    }

    LyricReport lyricCandidates(String title, String artist, String album, long durationMs,
                                java.util.function.Consumer<String> starting) throws Exception {
        return lyricCandidates(title, artist, album, durationMs, starting, partial -> {});
    }

    LyricReport lyricCandidates(String title, String artist, String album, long durationMs,
                                java.util.function.Consumer<String> starting,
                                java.util.function.Consumer<LyricReport> progress) throws Exception {
        java.util.List<Hit> hits = new java.util.ArrayList<>();
        java.util.List<LyricAvailability> sources = new java.util.ArrayList<>();
        if (!hasLyricsIdentity(title, artist, durationMs)) return new LyricReport(hits, sources);
        var workers = java.util.concurrent.Executors.newFixedThreadPool(3);
        var completed = new java.util.concurrent.ExecutorCompletionService<LyricReport>(workers);
        try {
            var requested=order(LRCLIB,MetadataChina.SOURCE,MetadataQqLyrics.SOURCE);
            for(String id:requested){
                starting.accept(id);
                completed.submit(()->switch(id){
                    case LRCLIB -> libCandidates(title,artist,album,durationMs);
                    case MetadataChina.SOURCE -> catalogue(id,()->china.lyrics(title,artist,album,durationMs));
                    default -> catalogue(id,()->qqLyrics.lyrics(title,artist,album,durationMs));
                });
            }
            for (int index = 0; index < requested.size(); index++) {
                LyricReport next = completed.take().get();
                hits.addAll(next.candidates());
                if(policy!=null)hits.sort(java.util.Comparator.comparingInt(h->policy.rank(h.source)));
                sources.addAll(next.sources());
                progress.accept(new LyricReport(new java.util.ArrayList<>(hits), new java.util.ArrayList<>(sources)));
            }
            return new LyricReport(hits, sources);
        } finally { workers.shutdownNow(); }
    }

    private LyricReport libCandidates(String title, String artist, String album, long durationMs) throws Exception {
        java.util.List<Hit> result = new java.util.ArrayList<>();
        String artistQuery = encode(lyricSearchArtist(title, artist, album));
        String base = "https://lrclib.net/api/";
        boolean unavailable = false;
        try {
            JSONObject exact = object(base + "get?track_name=" + encode(title) + "&artist_name=" + artistQuery
                    + "&album_name=" + encode(album) + "&duration=" + Math.round(durationMs / 1000.0));
            addLyric(result, lyricHit(exact, title, artist, album, durationMs));
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception failed) { unavailable = true; }
        try {
            byte[] bytes = transport.read(base + "search?track_name=" + encode(lyricTitle(title))
                    + "&artist_name=" + artistQuery, JSON_MAX);
            if (bytes != null) {
                JSONArray matches = new JSONArray(new String(bytes, StandardCharsets.UTF_8));
                for (int i = 0; i < matches.length() && result.size() < 5; i++)
                    addLyric(result, lyricHit(matches.optJSONObject(i), title, artist, album, durationMs));
            }
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception failed) { unavailable = true; }
        return new LyricReport(result, java.util.Collections.singletonList(new LyricAvailability(LRCLIB, !result.isEmpty() ? LyricStatus.MATCH
                : unavailable ? LyricStatus.UNAVAILABLE : LyricStatus.NO_MATCH)));
    }

    private interface LyricLookup { Hit lookup() throws Exception; }

    private static LyricReport catalogue(String catalogue, LyricLookup action) throws InterruptedException {
        try {
            Hit hit = action.lookup();
            java.util.List<Hit> result = new java.util.ArrayList<>();
            addLyric(result, hit);
            return new LyricReport(result, java.util.Collections.singletonList(new LyricAvailability(catalogue,
                    hit == null ? LyricStatus.NO_MATCH : LyricStatus.MATCH)));
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception unavailable) {
            return new LyricReport(java.util.Collections.emptyList(), java.util.Collections.singletonList(new LyricAvailability(catalogue, LyricStatus.UNAVAILABLE)));
        }
    }

    private static boolean timed(Hit hit) {
        return hit != null && !hit.instrumental && LocalLyrics.parse(hit.text).timed;
    }

    private static void addLyric(java.util.List<Hit> result, Hit hit) {
        if (hit == null || hit.instrumental) return;
        for (Hit present : result) if (present.source.equals(hit.source) && present.text.equals(hit.text)) return;
        result.add(hit);
    }

    private Hit libLyrics(String title, String artist, String album, long durationMs) throws Exception {
        String queryArtist = lyricSearchArtist(title, artist, album);
        String base = "https://lrclib.net/api/", signature = "?track_name=" + encode(title) + "&artist_name=" + encode(queryArtist);
        Hit hit = null;
        Exception exactFailure = null;
        try {
            JSONObject exact = object(base + "get" + signature + "&album_name=" + encode(album)
                    + "&duration=" + Math.round(durationMs / 1000.0));
            hit = lyricHit(exact, title, artist, album, durationMs);
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception unavailable) { exactFailure = unavailable; }
        if (timed(hit)) return hit;

        JSONArray results;
        try {
            byte[] bytes = transport.read(base + "search?track_name=" + encode(lyricTitle(title))
                    + "&artist_name=" + encode(queryArtist), JSON_MAX);
            results = bytes == null ? new JSONArray() : new JSONArray(new String(bytes, StandardCharsets.UTF_8));
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception unavailable) {
            if (hit != null) return hit;
            throw unavailable;
        }
        Hit closest = null;
        double best = Double.POSITIVE_INFINITY;
        boolean ambiguous = false;
        for (int i = 0; i < results.length(); i++) {
            JSONObject candidate = results.optJSONObject(i);
            Hit item = lyricHit(candidate, title, artist, album, durationMs);
            if (item == null) continue;
            double rank = Math.abs(candidate.optDouble("duration") - durationMs / 1000.0) + (timed(item) ? 0 : 10);
            if (rank < best) { best = rank; closest = item; ambiguous = false; }
            else if (rank == best && !item.text.equals(closest.text)) ambiguous = true;
        }
        if (!ambiguous && timed(closest)) return closest;
        if (hit != null) return hit;
        if (!ambiguous && closest != null) return closest;
        if (exactFailure != null) throw exactFailure;
        return null;
    }

    private static Hit lyricHit(JSONObject value, String title, String artist, String album, long durationMs) {
        if (value == null || !lyricIdentity(title, artist, album, value.optString("trackName"), value.optString("artistName"), value.optString("albumName"))
                || !(Math.abs(value.optDouble("duration") * 1000 - durationMs) <= 3000)) return null;
        if (value.optBoolean("instrumental")) return new Hit(LRCLIB, "", "https://lrclib.net", "", true);
        String synced = value.isNull("syncedLyrics") ? "" : value.optString("syncedLyrics");
        String plain = value.isNull("plainLyrics") ? "" : value.optString("plainLyrics");
        if (synced.length() <= 256 * 1024) {
            LocalLyrics timed = LocalLyrics.parse(synced);
            if (timed.timed && timed.hasBody()) return new Hit(LRCLIB, synced, "https://lrclib.net", "");
        }
        return plain.length() <= 256 * 1024 && LocalLyrics.parse(plain).hasBody()
                ? new Hit(LRCLIB, plain, "https://lrclib.net", "") : null;
    }

    static java.util.List<String> creditedArtists(String credit) {
        if (credit == null || credit.trim().isEmpty()) return java.util.Collections.emptyList();
        java.util.List<String> known = VerifiedArtistSources.joinedCredit(credit);
        if (!known.isEmpty()) return known;
        String separator = MetadataChina.containsCjk(credit) ? "\\s*[/／]\\s*|[、;；]" : "\\s+[/／]\\s+|[;；]";
        java.util.ArrayList<String> authors = new java.util.ArrayList<>();
        String protectedCredit = credit.replaceAll("(?i)\\b(AC)[/／](DC)\\b", "$1\u0001$2")
                .replaceAll("(?i)\\b(M)[/／](A)[/／](R)[/／](R)[/／](S)\\b", "$1\u0001$2\u0001$3\u0001$4\u0001$5");
        for (String name : protectedCredit.split(separator)) {
            name = name.replace('\u0001', '/');
            String value = name.trim();
            if (!value.isEmpty() && !authors.contains(value)) authors.add(value);
        }
        return authors;
    }

    static String primaryArtist(String credit) {
        java.util.List<String> artists = creditedArtists(credit);
        return artists.isEmpty() ? "" : artists.get(0);
    }

    static boolean lyricIdentity(String title, String artist, String album, String remoteTitle, String remoteArtist, String remoteAlbum) {
        boolean release = coverSame(album, remoteAlbum) || coverSame(lyricAlbum(album), lyricAlbum(remoteAlbum));
        if (!release && rewriteKoibumi(title, artist, album))
            release = coverSame("Rewrite (Original Soundtrack)", remoteAlbum);
        if (!release && !blank(album) && !blank(remoteAlbum)) return false;
        if (coverTrackSame(title, remoteTitle) && coverSame(artist, remoteArtist)) return true;
        // A translated title or partial credit is acceptable only after the
        // album and main performer agree; callers independently check duration.
        boolean sameCredit = coverSame(primaryArtist(artist), primaryArtist(remoteArtist))
                || (rewriteKoibumi(title, artist, album)
                    && (same(primaryArtist(remoteArtist), "yanaginagi") || same(primaryArtist(remoteArtist), "やなぎなぎ")));
        return release && sameCredit
                && (coverTrackSame(title, remoteTitle) || coverTrackSame(lyricTitle(title), lyricTitle(remoteTitle)));
    }

    static String lyricSearchArtist(String title, String artist, String album) {
        return rewriteKoibumi(title, artist, album) ? "やなぎなぎ" : primaryArtist(artist);
    }

    private static boolean rewriteKoibumi(String title, String artist, String album) {
        // Official release 848264194 credits both yanaginagi and its publisher on this
        // track only. Files sometimes carry only the release artist, VISUAL ARTS.
        return same("Rewrite Original SoundTrack", album) && same("VISUAL ARTS", artist)
                && same("恋文", lyricTitle(title));
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String lyricAlbum(String name) {
        String s = normalize(name);
        if (!MetadataChina.containsCjk(s)) return s;
        return s.replaceFirst("\\s*\\([a-z0-9 .,:!?'&-]{2,100}\\)$", "").trim();
    }
    static String lyricTitle(String name) {
        String s = normalize(name);
        if (!MetadataChina.containsCjk(s)) return s;
        String previous;
        do {
            previous = s;
            java.util.regex.Matcher suffix = java.util.regex.Pattern.compile("\\s*\\(([^()]*)\\)$").matcher(s);
            if (!suffix.find()) break;
            String note = suffix.group(1);
            if (note.matches(".*(?:live|现场|現場|伴奏|instrumental|remix|cover|翻唱|纯音乐|純音樂|版).*")) break;
            s = s.substring(0, suffix.start()).trim();
        } while (!s.equals(previous));
        return s;
    }

    interface CoverAccept { boolean accept(Hit candidate) throws Exception; }
    private interface CoverSource { Hit get() throws Exception; }

    static final class CoverUnavailable extends IOException {
        final boolean matched;
        CoverUnavailable(boolean matched) { this.matched = matched; }
    }

    static String coverIdentityIssue(String title, String artist, String album, String albumArtist) {
        if (missingTag(album, "未知专辑", "unknown album", "untitled album", "未知唱片")) return "缺少专辑标签，无法确认封面";
        if (missingTag(artist, "未知艺人", "unknown artist", "various artists", "群星")
                && missingTag(albumArtist, "未知艺人", "unknown artist", "various artists", "群星")) return "缺少艺人标签，无法确认封面";
        if (missingTag(title, "未知曲目", "unknown title")) return "缺少曲名，无法核对曲目所属的专辑";
        return "";
    }

    static Hit publisherCover(String title, String artist, String album, String albumArtist,
                              long durationMs, int trackNumber, int discNumber) {
        PublisherCoverCatalog.Identity identity = PublisherCoverCatalog.lookup(title, artist, album, albumArtist,
                durationMs, trackNumber, discNumber);
        return identity == null ? null : identity.cover;
    }

    private static boolean missingTag(String value, String... substitutes) {
        String normalized = normalize(value);
        if (normalized.isEmpty() || normalized.equals("unknown") || normalized.equals("未知") || normalized.equals("-")) return true;
        for (String label : substitutes) if (normalized.equals(label)) return true;
        return false;
    }

    Hit cover(String title, String artist, String album, String albumArtist) throws Exception {
        return cover(title, artist, album, albumArtist, hit -> true);
    }

    java.util.List<Hit> singleCovers(String title, String artist, String album, long durationMs) throws Exception {
        if (!hasLyricsIdentity(title, artist, durationMs)) return java.util.Collections.emptyList();
        String query = "recording:\"" + lucene(title) + "\" AND artist:\"" + lucene(artist)
                + "\" AND dur:[" + Math.max(0, durationMs - 2500) + " TO " + (durationMs + 2500) + "]";
        JSONObject reply = object("https://musicbrainz.org/ws/2/recording/?fmt=json&limit=25&query=" + encode(query));
        JSONArray rows = reply == null ? null : reply.optJSONArray("recordings");
        if (rows == null || reply.optInt("count") > rows.length()) return java.util.Collections.emptyList();
        java.util.List<Hit> hits = new java.util.ArrayList<>();
        java.util.Set<String> releasesSeen = new java.util.HashSet<>();
        String matchedRecording = "";
        for (int i = 0; i < rows.length(); i++) {
            JSONObject recording = rows.optJSONObject(i);
            if (recording == null || !coverTrackSame(title, recording.optString("title"))
                    || !coverSame(artist, credit(recording)) || recording.optLong("length") <= 0
                    || Math.abs(recording.optLong("length") - durationMs) > 2500) continue;
            String recordingId = recording.optString("id");
            if (!musicBrainzId(recordingId)) continue;
            JSONArray releases = recording.optJSONArray("releases");
            if (!onRelease(releases, album, title)) continue;
            if (!matchedRecording.isEmpty() && !matchedRecording.equals(recordingId))
                return java.util.Collections.emptyList();
            matchedRecording = recordingId;
            for (int j = 0; releases != null && j < releases.length() && hits.size() < 5; j++) {
                JSONObject release = releases.optJSONObject(j);
                JSONObject group = release == null ? null : release.optJSONObject("release-group");
                if (group == null || !"Single".equals(group.optString("primary-type"))
                        || !"Official".equals(release.optString("status"))
                        || !coverTrackSame(title, release.optString("title"))
                        || release.optInt("track-count") != 1) continue;
                String id = release.optString("id");
                if (!musicBrainzId(id) || !releasesSeen.add(id)) continue;
                hits.add(new Hit(CAA, "", "https://musicbrainz.org/release/" + id,
                        "https://coverartarchive.org/release/" + id + "/front-500"));
            }
        }
        return hits;
    }

    private static boolean onRelease(JSONArray rows, String album, String title) {
        if (missingTag(album, "未知专辑", "unknown album") || coverTrackSame(album, title)) return true;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject release = rows.optJSONObject(i);
            if (release != null && coverSame(album, release.optString("title"))) return true;
        }
        return false;
    }

    private static boolean musicBrainzId(String id) {
        return id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    Hit cover(String title, String artist, String album, String albumArtist, CoverAccept accept) throws Exception {
        if (!coverIdentityIssue(title, artist, album, albumArtist).isEmpty()) return null;
        String credit = missingTag(albumArtist, "未知艺人", "unknown artist", "various artists", "群星") ? artist : albumArtist;
        boolean cjk = MetadataChina.containsCjk(title) || MetadataChina.containsCjk(credit) || MetadataChina.containsCjk(album);
        String first = cjk ? "TW" : "US", second = cjk ? "US" : "TW";
        if(policy!=null){
            var ids=cjk?order(APPLE,MetadataChina.SOURCE,APPLE,CAA):order(APPLE,APPLE,MetadataChina.SOURCE,CAA);
            java.util.List<CoverSource> queue=new java.util.ArrayList<>();
            int apple=0;
            for(String id:ids){
                if(id.equals(APPLE)){
                    String region=apple++==0?first:second;
                    queue.add(()->appleCover(title,artist,album,credit,region));
                }else if(id.equals(CAA))queue.add(()->brainzCover(album,credit));
                else queue.add(()->china.cover(title,artist,album));
            }
            return queue.isEmpty()?null:coverFrom(queue.toArray(new CoverSource[0]),accept);
        }
        CoverSource netease = () -> china.cover(title, artist, album);
        CoverSource[] sources = cjk
                ? new CoverSource[]{() -> appleCover(title, artist, album, credit, first), netease,
                    () -> appleCover(title, artist, album, credit, second), () -> brainzCover(album, credit)}
                : new CoverSource[]{() -> appleCover(title, artist, album, credit, first),
                    () -> appleCover(title, artist, album, credit, second), netease, () -> brainzCover(album, credit)};
        return coverFrom(sources, accept);
    }

    Hit coverFromProvider(String provider, String title, String artist, String album, String albumArtist,
                          CoverAccept accept) throws Exception {
        if (!coverIdentityIssue(title, artist, album, albumArtist).isEmpty()) return null;
        String credit = missingTag(albumArtist, "未知艺人", "unknown artist", "various artists", "群星") ? artist : albumArtist;
        boolean cjk = MetadataChina.containsCjk(title) || MetadataChina.containsCjk(credit) || MetadataChina.containsCjk(album);
        CoverSource[] sources = switch (provider) {
            case "itunes" -> new CoverSource[]{() -> appleCover(title, artist, album, credit, cjk ? "TW" : "US"),
                    () -> appleCover(title, artist, album, credit, cjk ? "US" : "TW")};
            case "netease" -> new CoverSource[]{() -> china.cover(title, artist, album)};
            case "caa" -> new CoverSource[]{() -> brainzCover(album, credit)};
            default -> throw new IllegalArgumentException(provider);
        };
        return coverFrom(sources, accept);
    }

    private static Hit coverFrom(CoverSource[] sources, CoverAccept accept) throws InterruptedException, CoverUnavailable {
        java.util.HashSet<String> attempted = new java.util.HashSet<>();
        boolean failed = false, matched = false;
        for (CoverSource source : sources) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            try {
                Hit hit = source.get();
                if (hit == null) continue;
                matched = true;
                if (APPLE.equals(hit.source)) {
                    String large = appleLargeArtwork(hit.image);
                    if (!large.isEmpty()) {
                        Hit detailed = new Hit(hit.source, hit.text, hit.url, large);
                        if (tryCover(attempted, accept, detailed)) return detailed;
                    }
                }
                if (tryCover(attempted, accept, hit)) return hit;
                if (CAA.equals(hit.source) && hit.url.startsWith("https://musicbrainz.org/release/")) {
                    String id = hit.url.substring(hit.url.lastIndexOf('/') + 1);
                    Hit release = new Hit(CAA, "", hit.url, "https://coverartarchive.org/release/" + id + "/front-500");
                    if (tryCover(attempted, accept, release)) return release;
                }
            } catch (InterruptedException canceled) { throw canceled; }
            catch (Exception problem) { failed = true; }
        }
        if (matched || failed) throw new CoverUnavailable(matched);
        return null;
    }

    private static boolean tryCover(java.util.Set<String> attempted, CoverAccept accept, Hit candidate) throws InterruptedException {
        if (!attempted.add(candidate.image)) return false;
        try { return accept.accept(candidate); }
        catch (InterruptedException canceled) { throw canceled; }
        catch (Exception unusable) { return false; }
    }

    private static String appleLargeArtwork(String original) {
        try {
            java.net.URI uri = new java.net.URI(original);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || !host.toLowerCase(Locale.ROOT).endsWith(".mzstatic.com")
                    || uri.getUserInfo() != null || uri.getPort() != -1 || uri.getRawQuery() != null || uri.getRawFragment() != null) return "";
            String path = uri.getRawPath();
            if (path == null || !path.startsWith("/image/thumb/") || !path.matches(".*/100x100bb\\.(jpg|jpeg|png)")) return "";
            return original.substring(0, original.lastIndexOf('/') + 1) + "600x600bb" + path.substring(path.lastIndexOf('.'));
        } catch (java.net.URISyntaxException malformed) { return ""; }
    }

    private Hit appleCover(String title, String artist, String album, String releaseArtist, String region) throws Exception {
        JSONArray songs = appleSongs(title, album, releaseArtist, region);
        Hit selected = null;
        String edition = "";
        for (int i = 0; songs != null && i < songs.length(); i++) {
            JSONObject song = songs.optJSONObject(i);
            if (!appleIdentity(song, title, artist, album, releaseArtist)) continue;
            String url = song.isNull("artworkUrl100") ? "" : song.optString("artworkUrl100");
            if (url.isEmpty()) continue;
            String identity = song.optString("collectionId", song.optString("collectionViewUrl"));
            if (selected != null && !edition.equals(identity)) return null;
            selected = new Hit(APPLE, "", song.optString("collectionViewUrl"), url);
            edition = identity;
        }
        return selected;
    }

    private JSONArray appleSongs(String title, String album, String releaseArtist, String region) throws Exception {
        JSONObject result = object("https://itunes.apple.com/search?term=" + encode(album + " " + title + " " + releaseArtist)
                + "&country=" + region + "&media=music&entity=song&limit=40");
        return result == null ? null : result.optJSONArray("results");
    }

    private static boolean appleIdentity(JSONObject song, String title, String artist, String album, String releaseArtist) {
        return song != null && coverSame(album, song.optString("collectionName")) && coverTrackSame(title, song.optString("trackName"))
                && (coverSame(artist, song.optString("artistName")) || coverSame(releaseArtist, song.optString("collectionArtistName")));
    }

    record EditionFacts(String year, String genre, String label, String source, String url) {
        boolean available() { return !year.isEmpty() || !genre.isEmpty() || !label.isEmpty(); }
    }

    EditionFacts editionFacts(String title, String artist, String album, String albumArtist, long duration, boolean release) throws Exception {
        if (missingTag(title, "未知曲目", "unknown title") || missingTag(album, "未知专辑", "unknown album")) return null;
        String credit = missingTag(albumArtist, "未知艺人", "unknown artist", "various artists", "群星") ? artist : albumArtist;
        if (missingTag(credit, "未知艺人", "unknown artist")) return null;
        String[] regions = MetadataChina.containsCjk(album + title + credit) ? new String[]{"jp", "cn", "us"}
                : new String[]{"us", "gb"};
        Exception unavailable = null;
        var providers=release?order(APPLE,CAA,MetadataSources.DISC):order(APPLE);
        for(String id:providers) {
            try {
                if(id.equals(APPLE)){
                    for (String region : regions) {
                        try {
                            EditionFacts exact=appleFacts(appleSongs(title,album,credit,region),title,artist,album,credit,duration,release);
                            if(exact!=null)return exact;
                        } catch(InterruptedException cancelled){throw cancelled;}
                        catch(Exception failed){unavailable=failed;}
                    }
                }else if(id.equals(CAA)){
                    EditionFacts facts=brainzFacts(album,credit);
                    if(facts!=null)return facts;
                }else if(policy!=null){
                    String token=policy.discogs();
                    if(token.isEmpty())continue;
                    String url="https://api.discogs.com/database/search?type=release&per_page=25&release_title="
                            +encode(album)+"&artist="+encode(credit);
                    policy.check(url);
                    EditionFacts facts=discogsFacts(PrivateLookup.json(url,"Discogs token="+token,null),album,credit);
                    if(facts!=null)return facts;
                }
            }catch(InterruptedException cancelled){throw cancelled;}
            catch(Exception failed){unavailable=new IOException("发行资料暂不可用");}
        }
        if (unavailable != null) throw unavailable;
        return null;
    }

    static EditionFacts discogsFacts(JSONObject response,String album,String credit) {
        JSONArray rows=response.optJSONArray("results");
        if(rows==null)return null;
        EditionFacts best=null;
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.optJSONObject(i);
            if(row==null || !"release".equals(row.optString("type")) || row.optLong("id")<=0
                    || !coverSame(credit+" - "+album,row.optString("title")))continue;
            String date=year(row.optString("year"));
            JSONArray labels=row.optJSONArray("label"), genres=row.optJSONArray("genre");
            var next=new EditionFacts(date,genres==null?"":genres.optString(0),
                    labels==null?"":labels.optString(0),"Discogs","https://www.discogs.com/release/"+row.optLong("id"));
            if(best!=null && (!best.year().equals(next.year())||!best.label().equals(next.label())))return null;
            best=next;
        }
        return best;
    }

    static EditionFacts appleFacts(JSONArray songs, String title, String artist, String album,
                                   String releaseArtist, long duration, boolean release) {
        EditionFacts exact = null;
        long identity = 0;
        for (int i = 0; songs != null && i < songs.length(); i++) {
            JSONObject song = songs.optJSONObject(i);
            if (!appleIdentity(song, title, artist, album, releaseArtist)) continue;
            // Unlike artwork, recording facts require an actual performer match and a known duration.
            long remoteDuration = song.optLong("trackTimeMillis");
            if (!coverSame(artist, song.optString("artistName")) || duration <= 0 || remoteDuration <= 0
                    || Math.abs(duration - remoteDuration) > 3000) continue;
            long candidate = song.optLong(release ? "collectionId" : "trackId");
            String url = song.optString(release ? "collectionViewUrl" : "trackViewUrl");
            if (candidate <= 0 || !url.matches("https://(?:music|itunes)\\.apple\\.com/[^\\s]+")) continue;
            if (identity != 0 && identity != candidate) return null;
            identity = candidate;
            EditionFacts facts = new EditionFacts(year(song.optString("releaseDate")), song.optString("primaryGenreName", ""), "", APPLE, url);
            if (facts.available()) exact = facts;
        }
        return exact;
    }

    private EditionFacts brainzFacts(String album, String artist) throws Exception {
        String query = "release:\"" + lucene(album) + "\" AND artist:\"" + lucene(artist) + "\"";
        JSONObject result = object("https://musicbrainz.org/ws/2/release/?query=" + encode(query) + "&fmt=json&limit=25");
        if (result == null || result.optInt("count") > 25) return null;
        JSONArray releases = result.optJSONArray("releases");
        String id = "", group = "", firstYear = "", label = "";
        boolean labelConflict = false;
        for (int i = 0; releases != null && i < releases.length(); i++) {
            JSONObject item = releases.optJSONObject(i);
            if (item == null || !same(album, item.optString("title")) || !same(artist, credit(item))) continue;
            String itemId = item.optString("id");
            JSONObject releaseGroup = item.optJSONObject("release-group");
            String itemGroup = releaseGroup == null ? "" : releaseGroup.optString("id");
            if (!itemId.matches("[0-9a-f-]{36}") || !itemGroup.matches("[0-9a-f-]{36}")) continue;
            if (!group.isEmpty() && !group.equals(itemGroup)) return null;
            group = itemGroup;
            String itemYear = year(item.optString("date"));
            if (id.isEmpty() || !itemYear.isEmpty() && (firstYear.isEmpty() || itemYear.compareTo(firstYear) < 0)) {
                id = itemId;
                firstYear = itemYear;
            }
            JSONArray labels = item.optJSONArray("label-info");
            for (int j = 0; labels != null && j < labels.length(); j++) {
                JSONObject info = labels.optJSONObject(j);
                JSONObject named = info == null ? null : info.optJSONObject("label");
                String value = named == null ? "" : named.optString("name");
                if (value.isEmpty() || value.startsWith("[")) continue;
                if (label.isEmpty()) label = value;
                else if (!same(label, value)) labelConflict = true;
            }
        }
        if (id.isEmpty()) return null;
        EditionFacts facts = new EditionFacts(firstYear, "", labelConflict ? "" : label, "MusicBrainz", "https://musicbrainz.org/release/" + id);
        return facts.available() ? facts : null;
    }

    private static String year(String date) {
        return date.matches("[1-9][0-9]{3}(?:-[0-9]{2}(?:-[0-9]{2}.*)?)?") ? date.substring(0, 4) : "";
    }

    private static boolean coverTrackSame(String first, String second) {
        if (coverSame(first, second)) return true;
        // Catalogs vary in how they separate work and movement. Leave words,
        // movement numbers, and hyphens inside names such as B-flat intact.
        return coverSame(movementSpacing(first), movementSpacing(second));
    }

    private static String movementSpacing(String name) {
        return normalize(name).replaceAll("\\s+\\p{Pd}\\s+|\\s*:\\s+", " ");
    }

    static boolean coverSame(String first, String second) {
        if (same(first, second)) return true;
        if (!MetadataChina.containsCjk(first) || !MetadataChina.containsCjk(second) || android.os.Build.VERSION.SDK_INT < 29) return false;
        return HanCoverIdentity.same(first, second);
    }

    @android.annotation.TargetApi(29)
    private static final class HanCoverIdentity {
        private static final ThreadLocal<android.icu.text.Transliterator> SIMPLIFIER =
                ThreadLocal.withInitial(() -> android.icu.text.Transliterator.getInstance("Traditional-Simplified"));
        static boolean same(String first, String second) {
            try { return MetadataProvider.same(SIMPLIFIER.get().transliterate(first), SIMPLIFIER.get().transliterate(second)); }
            catch (RuntimeException unavailable) { return false; }
        }
    }

    private Hit brainzCover(String album, String releaseArtist) throws Exception {
        String query = "release:\"" + lucene(album) + "\" AND artist:\"" + lucene(releaseArtist) + "\"";
        JSONObject result = object("https://musicbrainz.org/ws/2/release/?query=" + encode(query) + "&fmt=json&limit=12");
        JSONArray releases = result == null ? null : result.optJSONArray("releases");
        String group = null, id = null;
        for (int i = 0; releases != null && i < releases.length(); i++) {
            JSONObject release = releases.optJSONObject(i);
            if (release == null || !same(album, release.optString("title")) || !same(releaseArtist, credit(release))) continue;
            String nextId = release.optString("id");
            JSONObject releaseGroup = release.optJSONObject("release-group");
            String nextGroup = releaseGroup == null ? nextId : releaseGroup.optString("id", nextId);
            if (!nextId.matches("[0-9a-f-]{36}") || !nextGroup.matches("[0-9a-f-]{36}")) continue;
            if (group != null && !group.equals(nextGroup)) return null;
            if (id == null) { id = nextId; group = nextGroup; }
        }
        return id == null ? null : new Hit(CAA, "", "https://musicbrainz.org/release/" + id,
                "https://coverartarchive.org/release-group/" + group + "/front-500");
    }
    Hit artist(String name) throws Exception {
        return artist(name, candidate -> true);
    }

    Hit artist(String name, CoverAccept portrait) throws Exception {
        return artist(name, () -> "", portrait);
    }

    Hit artist(String name, java.util.function.Supplier<String> trackTitle, CoverAccept portrait) throws Exception {
        Exception error = null;
        Hit backup = null;
        java.util.HashSet<String> tried = new java.util.HashSet<>();
        Hit verified = VerifiedArtistSources.profile(name, trackTitle);
        if (verified != null) {
            if (!verified.image.isEmpty() && tryCover(tried, portrait, verified)) return verified;
            backup = verified;
        }
        try {
            Hit hit = china.artist(name, trackTitle, verified != null);
            if (hit != null) {
                if (backup == null) backup = hit;
                if (!hit.image.isEmpty() && tryCover(tried, portrait, hit)) return withPortrait(verified, hit);
                String mirrored = MetadataChina.portraitMirror(hit.image);
                if (!mirrored.isEmpty()) {
                    Hit alternate = new Hit(hit.source, hit.text, hit.url, mirrored);
                    if (tryCover(tried, portrait, alternate)) return withPortrait(verified, alternate);
                }
            }
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception failed) { error = failed; }
        boolean cjk = MetadataChina.containsCjk(name);
        String[] languages = cjk ? new String[]{"zh", "ja", "en"} : new String[]{"en", "zh"};
        for (String language : verified == null ? languages : new String[0]) {
            try {
                String host = "https://" + language + ".wikipedia.org";
                JSONObject result = object(host + "/w/api.php?action=query&format=json&formatversion=2&redirects=1"
                        + "&prop=extracts%7Cpageimages%7Cpageprops%7Cpageterms&exintro=1&explaintext=1&exchars=1100"
                        + "&pithumbsize=500&piprop=thumbnail&wbptterms=description&titles=" + encode(name));
                JSONObject query = result == null ? null : result.optJSONObject("query");
                JSONArray pages = query == null ? null : query.optJSONArray("pages");
                JSONObject page = pages == null ? null : pages.optJSONObject(0);
                JSONObject props = page == null ? null : page.optJSONObject("pageprops");
                if (page == null || page.optBoolean("missing") || (props != null && props.has("disambiguation"))) continue;
                JSONObject terms = page.optJSONObject("terms");
                JSONArray description = terms == null ? null : terms.optJSONArray("description");
                String body = page.optString("extract");
                String check = description == null ? body.substring(0, Math.min(body.length(), 320)) : description.optString(0);
                if (!musicDescription(check) || body.isEmpty()) continue;
                JSONObject thumbnail = page.optJSONObject("thumbnail");
                Hit hit = new Hit("Wikipedia (" + language + ")", body, host + "/?curid=" + page.optLong("pageid"),
                        thumbnail == null ? "" : thumbnail.optString("source"));
                if (backup == null || backup.text.isEmpty()) backup = hit;
                if (!hit.image.isEmpty() && tryCover(tried, portrait, hit)) return hit;
            } catch (InterruptedException canceled) { throw canceled; }
            catch (Exception failure) { if (error == null) error = failure; }
        }
        try {
            Hit qq = MetadataQqPortrait.artist(transport, name, trackTitle.get(),
                    backup == null ? "" : backup.text);
            if (qq != null && tryCover(tried, portrait, qq)) return withPortrait(verified, qq);
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception failure) { if (error == null) error = failure; }
        try {
            Hit linked = verified == null ? linkedArtistPortrait(name, backup == null ? "" : backup.text, tried, portrait) : null;
            if (linked != null) return linked;
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception failure) { if (error == null) error = failure; }
        if (backup != null) return new Hit(backup.source, backup.text, backup.url, "");
        if (error != null) throw error;
        return null;
    }

    private static Hit withPortrait(Hit profile, Hit portrait) {
        if (profile == null) return portrait;
        return new Hit(profile.source, profile.text, profile.url, portrait.image, false,
                portrait.source, portrait.url);
    }

    private Hit linkedArtistPortrait(String name, String biography, java.util.Set<String> tried,
                                     CoverAccept portraits) throws Exception {
        String query = "artist:\"" + lucene(name) + "\" OR alias:\"" + lucene(name) + "\"";
        JSONObject search = object("https://musicbrainz.org/ws/2/artist?fmt=json&limit=25&query=" + encode(query));
        if (search == null || search.optInt("count", 0) > 25) return null;
        String artistId = exactArtistId(search.optJSONArray("artists"), name);
        if (artistId.isEmpty()) return null;
        JSONObject artist = object("https://musicbrainz.org/ws/2/artist/" + artistId + "?fmt=json&inc=url-rels");
        if (artist == null || !artistId.equals(artist.optString("id"))) return null;
        JSONArray relations = artist.optJSONArray("relations");
        String entity = "";
        for (int i = 0; relations != null && i < relations.length(); i++) {
            JSONObject rel = relations.optJSONObject(i);
            JSONObject url = rel == null ? null : rel.optJSONObject("url");
            if (url == null || !"wikidata".equals(rel.optString("type"))) continue;
            String address = url.optString("resource");
            if (!address.matches("https://www\\.wikidata\\.org/wiki/Q[1-9][0-9]{0,12}")) continue;
            String found = address.substring(address.lastIndexOf('/') + 1);
            if (!entity.isEmpty() && !entity.equals(found)) return null;
            entity = found;
        }
        if (entity.isEmpty()) return null;
        JSONObject page = object("https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&property=P18&entity=" + entity);
        JSONObject claims = page == null ? null : page.optJSONObject("claims");
        JSONArray images = claims == null ? null : claims.optJSONArray("P18");
        for (int i = 0; images != null && i < Math.min(3, images.length()); i++) {
            JSONObject claim = images.optJSONObject(i);
            JSONObject snak = claim == null ? null : claim.optJSONObject("mainsnak");
            JSONObject data = snak == null ? null : snak.optJSONObject("datavalue");
            String file = data == null ? "" : data.optString("value");
            if (file.isEmpty() || file.length() > 240 || "deprecated".equals(claim.optString("rank"))
                    || !file.toLowerCase(Locale.ROOT).matches(".*\\.(jpg|jpeg|png|webp)")) continue;
            Hit hit = new Hit("MusicBrainz / Wikidata", biography, "https://commons.wikimedia.org/wiki/File:" + encode(file),
                    "https://commons.wikimedia.org/wiki/Special:FilePath/" + encode(file).replace("+", "%20") + "?width=500");
            if (tryCover(tried, portraits, hit)) return hit;
        }
        return null;
    }

    static String exactArtistId(JSONArray artists, String name) {
        String match = "";
        for (int i = 0; artists != null && i < artists.length(); i++) {
            JSONObject artist = artists.optJSONObject(i);
            if (artist == null) continue;
            String id = artist.optString("id");
            if (!id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) continue;
            boolean exact = same(artist.optString("name"), name);
            JSONArray aliases = artist.optJSONArray("aliases");
            for (int j = 0; !exact && aliases != null && j < aliases.length(); j++) {
                JSONObject alias = aliases.optJSONObject(j);
                if (alias != null && !"Search hint".equals(alias.optString("type"))) exact = same(alias.optString("name"), name);
            }
            if (!exact) continue;
            if (!match.isEmpty() && !match.equals(id)) return "";
            match = id;
        }
        return match;
    }

    byte[] image(String url) throws Exception {
        byte[] bytes = transport.read(url, IMAGE_MAX);
        return bytes != null && MetadataQqPortrait.portraitLink(url) && !MetadataQqPortrait.validPortrait(bytes) ? null : bytes;
    }

    private JSONObject object(String url) throws Exception {
        byte[] bytes = transport.read(url, JSON_MAX);
        return bytes == null ? null : new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private static String credit(JSONObject release) {
        JSONArray artists = release.optJSONArray("artist-credit");
        if (artists == null) return "";
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < artists.length(); i++) {
            JSONObject artist = artists.optJSONObject(i);
            if (artist != null) text.append(artist.optString("name")).append(artist.optString("joinphrase"));
        }
        return text.toString();
    }

    static boolean same(String first, String second) {
        String value = normalize(first);
        return !value.isEmpty() && value.equals(normalize(second));
    }

    private static final java.util.regex.Pattern TAG_SPACES=java.util.regex.Pattern.compile("[\\p{Z}\\s]+");
    static String normalize(String value) {
        if(value==null || value.isEmpty())return "";
        String folded=Normalizer.normalize(value,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).trim();
        return TAG_SPACES.matcher(folded).replaceAll(" ");
    }

    private static boolean musicDescription(String value) {
        return value.toLowerCase(Locale.ROOT).matches("(?s).*(singer|songwriter|musician|composer|orchestra|rock band|music group|musical artist|pianist|violinist|conductor|rapper|歌手|作曲|音樂|音乐|楽団|樂團|乐团|樂隊|乐队|演奏|指揮|指挥).*");
    }
    private static String lucene(String value) { return value.replace("\\", "\\\\").replace("\"", "\\\""); }
    private static String encode(String value) throws IOException { return URLEncoder.encode(value, "UTF-8"); }

    static Transport publicTransport() { return publicTransport(null); }
    private static Transport publicTransport(MetadataSources sources) {
        return new Transport() {
            @Override public byte[] read(String url, int maximum) throws Exception { return fetch(url, maximum,sources); }
            @Override public byte[] post(String url, byte[] body, int maximum) throws Exception {
                if (!MetadataQqLyrics.ENDPOINT.equals(url)) throw new IOException();
                HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
                try {
                    connection.setInstanceFollowRedirects(false);
                    connection.setRequestMethod("POST");
                    connection.setDoOutput(true);
                    connection.setConnectTimeout(4500);
                    connection.setReadTimeout(6500);
                    connection.setFixedLengthStreamingMode(body.length);
                    connection.setRequestProperty("Accept", "application/json");
                    connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                    connection.setRequestProperty("Referer", "https://y.qq.com/");
                    connection.setRequestProperty("User-Agent", "Mozilla/5.0");
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    try (java.io.OutputStream output = connection.getOutputStream()) { output.write(body); }
                    if (connection.getResponseCode() != 200) throw new IOException();
                    try (InputStream input = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                        byte[] buffer = new byte[8192];
                        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
                        for (int count; (count = input.read(buffer)) != -1;) {
                            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                            if (out.size() + count > maximum || System.nanoTime() > deadline) throw new IOException();
                            out.write(buffer, 0, count);
                        }
                        return out.toByteArray();
                    }
                } finally { connection.disconnect(); }
            }
        };
    }

    static byte[] fetch(String link, int maximum) throws Exception { return fetch(link,maximum,null); }
    private static byte[] fetch(String link,int maximum,MetadataSources sources) throws Exception {
        String originalHost = new URL(link).getHost().toLowerCase(Locale.ROOT);
        for (int hop = 0; hop < 5; hop++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if(sources!=null)sources.check(link);
            URL url = new URL(link);
            String host = url.getHost().toLowerCase(Locale.ROOT);
            boolean qqCatalog = host.equals(MetadataQqLyrics.CATALOG_HOST) && url.getPath().equals(MetadataQqLyrics.CATALOG_PATH);
            if (!"https".equalsIgnoreCase(url.getProtocol()) || (url.getPort() != -1 && url.getPort() != 443)
                    || url.getUserInfo() != null || (!allowed(host) && !qqCatalog && !MetadataQqPortrait.allows(host, url.getPath())
                    && !PublisherCoverCatalog.allowsImage(url.toString()) && !VerifiedArtistSources.allowsImage(url.toString()))
                    || ((originalHost.equals("y.gtimg.cn") || originalHost.equals("u.y.qq.com"))
                    && (!host.equals(originalHost) || !MetadataQqPortrait.allows(host, url.getPath())))
                    || (originalHost.equals(MetadataQqLyrics.CATALOG_HOST) && !qqCatalog)
                    || (MetadataChina.imageHost(originalHost) && !MetadataChina.imageHost(host))
                    || (originalHost.equals("music.163.com") && !host.equals("music.163.com")
                    && !(host.equals("y.music.163.com") && url.getPath().equals("/m/artist/desc")))) throw new IOException("未识别的元数据服务地址");
            if (host.equals("musicbrainz.org")) awaitBrainz();
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(4500);
            connection.setReadTimeout(6500);
            boolean qq = qqCatalog || MetadataQqPortrait.allows(host, url.getPath());
            connection.setRequestProperty("User-Agent", qq ? "Mozilla/5.0" : "RLPlayer-Android/0.4");
            if (qq) connection.setRequestProperty("Referer", "https://y.qq.com/");
            boolean profile = (host.equals("music.163.com") || host.equals("y.music.163.com"))
                    && (url.getPath().equals("/artist/desc") || url.getPath().equals("/m/artist/desc"));
            connection.setRequestProperty("Accept", maximum == IMAGE_MAX ? "image/*" : profile ? "text/html" : "application/json");
            try {
                int status = connection.getResponseCode();
                if (status == 404) return null;
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) throw new IOException("元数据服务重定向缺少地址");
                    link = new URL(url, location).toExternalForm();
                    continue;
                }
                if (status != 200) throw new IOException("元数据服务 HTTP " + status);
                if (MetadataChina.imageHost(host)) {
                    String type = connection.getContentType();
                    if (type == null || !type.toLowerCase(Locale.ROOT).startsWith("image/")) {
                        throw new IOException("网易云音乐头像地址没有返回图像");
                    }
                }
                try (InputStream input = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(
                            host.equals("musicbrainz.org") && url.getPath().startsWith("/ws/2/work/") ? 45 : 15);
                    for (int read; (read = input.read(buffer)) != -1;) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                        if (out.size() + read > maximum) throw new IOException("元数据响应超过大小上限");
                        if (System.nanoTime() > deadline) throw new IOException("元数据服务响应超时");
                        out.write(buffer, 0, read);
                    }
                    return out.toByteArray();
                }
            } finally { connection.disconnect(); }
        }
        throw new IOException("元数据服务重定向次数过多");
    }

    private static synchronized void awaitBrainz() throws InterruptedException {
        long now = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        if (nextBrainzRequest != 0 && now < nextBrainzRequest) Thread.sleep(nextBrainzRequest - now);
        nextBrainzRequest = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) + 1100;
    }

    private static boolean allowed(String host) {
        return host.equals("music.163.com") || host.equals("y.music.163.com") || host.equals("interface.music.163.com")
                || MetadataChina.imageHost(host) || host.equals("lrclib.net") || host.equals("itunes.apple.com") || host.endsWith(".mzstatic.com")
                || host.equals("musicbrainz.org") || host.equals("coverartarchive.org") || host.endsWith(".archive.org")
                || host.equals("archive.org") || host.equals("upload.wikimedia.org") || host.equals("thumb.wikimedia.org")
                || host.equals("commons.wikimedia.org") || host.equals("www.wikidata.org")
                || host.equals("en.wikipedia.org") || host.equals("zh.wikipedia.org") || host.equals("ja.wikipedia.org");
    }
}
