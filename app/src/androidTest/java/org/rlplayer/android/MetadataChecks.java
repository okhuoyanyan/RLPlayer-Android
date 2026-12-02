package org.rlplayer.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class MetadataChecks extends Instrumentation {
    private Bundle parameters;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        parameters = arguments;
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            String mock = run(this);
            String live = parameters != null && "1".equals(parameters.getString("metadata_live")) ? "\n" + live(this) : "";
            result.putString("stream", "\n" + mock + live + "\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable error) {
            result.putString("stream", "\n" + android.util.Log.getStackTraceString(error));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    static String run(Instrumentation test) throws Exception {
        mock(test.getTargetContext());
        return "METADATA_PASS strict identity and duration, synchronized vs plain, embedded precedence, cache, refresh, cancellation and provenance";
    }

    static void mock(Context target) throws Exception {
        android.graphics.Bitmap large = android.graphics.Bitmap.createBitmap(1920, 2150, android.graphics.Bitmap.Config.ARGB_8888);
        java.io.ByteArrayOutputStream portraitBytes = new java.io.ByteArrayOutputStream();
        try { require(large.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, portraitBytes), "fixture portrait encoding"); }
        finally { large.recycle(); }
        byte[] fitted = MetadataRepository.fitVerifiedPortrait(portraitBytes.toByteArray());
        android.graphics.BitmapFactory.Options dimensions = new android.graphics.BitmapFactory.Options();
        dimensions.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(fitted, 0, fitted.length, dimensions);
        require(dimensions.outWidth == 960 && dimensions.outHeight == 1075, "official portrait is downsampled before the 2048px disk cache");
        require(MetadataProvider.creditedArtists("yukina/GET IN THE RING").equals(java.util.List.of("yukina", "GET IN THE RING")),
                "verified compact Latin credit splits into the singer and the circle");
        require(MetadataProvider.creditedArtists("AC/DC／M/A/R/R/S／長谷川智樹").equals(java.util.List.of("AC/DC", "M/A/R/R/S", "長谷川智樹")),
                "known band names containing slashes survive mixed credits");
        require(MetadataProvider.creditedArtists("Other/Project").equals(java.util.List.of("Other/Project")),
                "unverified compact slash remains in the name");
        require(VerifiedArtistSources.profile("Yukina", () -> "different song") == null,
                "an ambiguous short name requires the recorded track anchor");
        require(VerifiedArtistSources.profile("yukina", () -> "雪琥珀 -snow amber- (Remix)") != null,
                "the correct recording resolves the singer credit");
        MetadataProvider.Hit quintet = VerifiedArtistSources.profile("灿烂金属铜管五重奏", () -> "");
        require(quintet != null && quintet.url.contains("artist-gso-brass-quintet") && VerifiedArtistSources.allowsImage(quintet.image)
                        && !VerifiedArtistSources.allowsImage("https://www.gso.org.cn/other.jpg"),
                "the short ensemble alias resolves only to the verified official portrait");
        JSONObject releaseTrack = new JSONObject().put("collectionName", "Verified Album").put("trackName", "Verified Track")
                .put("artistName", "Actual Artist").put("collectionArtistName", "Actual Artist").put("trackTimeMillis", 200000)
                .put("collectionId", 4).put("trackId", 8).put("trackViewUrl", "https://music.apple.com/test/8")
                .put("collectionViewUrl", "https://music.apple.com/test/4").put("releaseDate", "2012-06-15T07:00:00Z")
                .put("primaryGenreName", "Classical");
        MetadataProvider.EditionFacts release = MetadataProvider.appleFacts(new JSONArray().put(releaseTrack), "Verified Track",
                "Actual Artist", "Verified Album", "Actual Artist", 201000, false);
        require(release != null && "2012".equals(release.year()) && "Classical".equals(release.genre())
                && release.label().isEmpty() && release.url().endsWith("/8"), "exact matched recording exposes only proven metadata and source");
        JSONObject sameTitleWrongEdition = new JSONObject(releaseTrack.toString()).put("trackId", 9);
        require(MetadataProvider.appleFacts(new JSONArray().put(releaseTrack).put(sameTitleWrongEdition), "Verified Track",
                "Actual Artist", "Verified Album", "Actual Artist", 201000, false) == null,
                "different recording IDs matching loose tags must remain ambiguous");
        require(MetadataProvider.appleFacts(new JSONArray().put(releaseTrack), "Verified Track", "Actual Artist",
                "Verified Album", "Actual Artist", 180000, false) == null, "recording factual lookup rejects mismatched duration");
        String synchronizedLyrics = "[00:05.50]首句\n[00:10.00]下一句";
        JSONObject correct = candidate("曲目", 120, synchronizedLyrics);
        JSONObject wrongVersion = candidate("曲目", 132, "[00:00.00]错误版本");
        JSONObject wrongTitle = candidate("曲目（现场）", 120, "[00:00.00]错误曲目");
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> mode = new AtomicReference<>("ok");
        MetadataProvider provider = new MetadataProvider((url, maximum) -> {
            requests.incrementAndGet();
            if (mode.get().equals("failure")) throw new java.io.IOException("mock unavailable");
            if (url.contains(MetadataQqLyrics.CATALOG_PATH)) return emptyQqCatalog();
            if (url.contains("/api/get")) return bytes(wrongVersion);
            if (url.contains("lrclib.net/api/search")) return bytes(new JSONArray().put(wrongTitle).put(wrongVersion).put(correct));
            if (url.contains("music.163.com/api/search")) return bytes(new JSONObject().put("code", 200));
            throw new AssertionError(url);
        });
        MetadataProvider.Hit hit = provider.lyrics("曲目", "艺人", "专辑", 120000);
        require(hit != null && hit.source.equals("LRCLIB") && LocalLyrics.parse(hit.text).active(5500) == 0, "strict LRCLIB fallback match");
        correct.put("syncedLyrics", JSONObject.NULL);
        hit = provider.lyrics("曲目", "艺人", "专辑", 120000);
        require(hit != null && !LocalLyrics.parse(hit.text).timed && hit.text.equals("无时间轴"), "plain remains plain");
        correct.put("syncedLyrics", synchronizedLyrics);

        MetadataProvider wiki = new MetadataProvider((url, maximum) -> bytes(new JSONObject("{\"query\":{\"pages\":[{\"pageid\":11,\"extract\":\"An artist biography\",\"terms\":{\"description\":[\"English singer\"]},\"thumbnail\":{\"source\":\"https://thumb.wikimedia.org/portrait.jpg\"}}]}}")));
        MetadataProvider.Hit biography = wiki.artist("Example Person");
        require(biography != null && biography.image.contains("wikimedia.org") && biography.url.endsWith("curid=11"), "Wikipedia source and image");
        String firstArtist = "10000000-1000-1000-1000-100000000000", secondArtist = "20000000-2000-2000-2000-200000000000";
        JSONArray entities = new JSONArray().put(new JSONObject().put("id", firstArtist).put("name", "Example Person")
                .put("aliases", new JSONArray().put(new JSONObject().put("name", "例示さん"))));
        require(firstArtist.equals(MetadataProvider.exactArtistId(entities, "例示さん")), "verified alias binds to artist entity");
        entities.put(new JSONObject().put("id", secondArtist).put("name", "例示さん"));
        require(MetadataProvider.exactArtistId(entities, "例示さん").isEmpty(), "reject ambiguous artist alias");

        byte[] tag = flacLyrics(synchronizedLyrics);
        require(MetadataLyricsTags.read(new ByteArrayInputStream(tag)).equals(synchronizedLyrics), "embedded FLAC timed lyrics");
        LocalLyrics id3 = LocalLyrics.parse(MetadataLyricsTags.read(new ByteArrayInputStream(id3Lyrics())));
        require(id3.timed && id3.lines.get(0).timeMs == 5500 && id3.lines.get(0).text.equals("首句"), "embedded ID3 SYLT milliseconds");
        checkWaveLyrics(target);
        File embedded = File.createTempFile("metadata-embedded-", ".flac", target.getCacheDir());
        File artwork = new File(embedded.getParentFile(), embedded.getName() + ".png");
        String storage = "metadata-check-" + UUID.randomUUID();
        MetadataRepository repository = new MetadataRepository(target, provider, storage);
        try {
            java.nio.file.Files.write(embedded.toPath(), tag);
            android.graphics.Bitmap cover = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888);
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(artwork)) {
                require(cover.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream), "write real embedded cover fixture");
            } finally { cover.recycle(); }
            MusicLibrary.Track local = track("local", Uri.fromFile(embedded), Uri.fromFile(artwork));
            int before = requests.get();
            CountDownLatch localReady = new CountDownLatch(1);
            AtomicReference<MetadataRepository.TrackResult> localResult = new AtomicReference<>();
            repository.lookupLocalLyrics(local, result -> { localResult.set(result); localReady.countDown(); });
            require(localReady.await(4, TimeUnit.SECONDS), "offline embedded lookup");
            MetadataRepository.TrackResult result = localResult.get();
            require(result.lyrics.timed && result.lyricsSource.equals("内嵌歌词") && result.coverSource.equals("内嵌封面")
                    && requests.get() == before, "embedded precedence and no request");

            MusicLibrary.Track remote = track("remote", Uri.fromFile(new File(embedded.getParentFile(), "unreadable-metadata.wav")), null);
            result = lookup(repository, remote, false);
            require(result.lyrics.timed && result.trackId.equals("remote") && result.lyricsSource.equals("LRCLIB"), "online result provenance");
            before = requests.get();
            lookup(repository, remote, false);
            require(requests.get() == before, "fresh persisted result avoids network");
            mode.set("failure");
            result = lookup(repository, remote, true);
            require(result.lyrics.timed && !result.message.isEmpty() && requests.get() > before, "failed refresh retains successful result");
            require(repository.cachedTrack(remote).lyrics.active(10000) == 1, "offline timeline seek");

            String newer = "[00:02.00]本地替换";
            java.nio.file.Files.write(embedded.toPath(), flacLyrics(newer));
            MusicLibrary.Track sameIdentityLocal = track("remote", Uri.fromFile(embedded), null);
            int noNetwork = requests.get();
            result = lookup(repository, sameIdentityLocal, false);
            require(result.lyricsSource.equals("内嵌歌词") && result.lyrics.active(2000) == 0
                    && result.lyrics.lines.get(0).text.equals("本地替换") && requests.get() == noNetwork,
                    "new embedded lyrics replace previously cached online display without a network request");

            CountDownLatch canceledCallback = new CountDownLatch(1);
            MetadataRepository.Request canceled = repository.lookupTrack(remote, false, true, true, ignored -> canceledCallback.countDown());
            canceled.cancel();
            require(!canceledCallback.await(300, TimeUnit.MILLISECONDS), "cancel suppresses stale callback");
        } finally {
            java.nio.file.Files.deleteIfExists(embedded.toPath());
            java.nio.file.Files.deleteIfExists(artwork.toPath());
            target.deleteSharedPreferences(storage);
        }
    }

    private static void checkWaveLyrics(Context target) throws Exception {
        byte[] tag = id3Lyrics();
        int padded = tag.length + (tag.length & 1);
        java.nio.ByteBuffer riff = java.nio.ByteBuffer.allocate(20 + padded).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        riff.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(riff.capacity() - 8);
        riff.put("WAVEid3 ".getBytes(StandardCharsets.US_ASCII)).putInt(tag.length).put(tag);
        File sample = File.createTempFile("metadata-id3-", ".wav", target.getCacheDir());
        try {
            java.nio.file.Files.write(sample.toPath(), riff.array());
            LocalLyrics parsed = LocalLyrics.parse(AudioMetadata.embeddedLyrics(target, Uri.fromFile(sample)));
            require(parsed.timed && parsed.active(5499) == -1 && parsed.active(5500) == 0
                    && parsed.lines.get(0).text.equals("首句"), "embedded RIFF/WAV ID3 SYLT milliseconds");
        } finally { java.nio.file.Files.deleteIfExists(sample.toPath()); }
    }

    private static MetadataRepository.TrackResult lookup(MetadataRepository repository, MusicLibrary.Track track, boolean refresh) throws Exception {
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<MetadataRepository.TrackResult> result = new AtomicReference<>();
        AtomicReference<Boolean> main = new AtomicReference<>(false);
        repository.lookupTrack(track, false, true, refresh, value -> {
            result.set(value);
            main.set(Looper.myLooper() == Looper.getMainLooper());
            ready.countDown();
        });
        require(ready.await(4, TimeUnit.SECONDS), "mock lyrics completion");
        require(main.get(), "completion on main thread");
        return result.get();
    }

    private static MusicLibrary.Track track(String id, Uri uri, Uri artwork) {
        return new MusicLibrary.Track(id, uri, "曲目", "艺人", artwork == null ? "专辑" : "", 120000,
                44100, 16, "audio/flac", artwork);
    }

    private static byte[] flacLyrics(String text) {
        byte[] entry = ("LYRICS=" + text).getBytes(StandardCharsets.UTF_8);
        int size = 12 + entry.length;
        return ByteBuffer.allocate(8 + size).order(ByteOrder.BIG_ENDIAN)
                .put("fLaC".getBytes(StandardCharsets.US_ASCII)).putInt(0x84000000 | size)
                .order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(1).putInt(entry.length).put(entry).array();
    }

    private static byte[] id3Lyrics() {
        byte[] line = "首句".getBytes(StandardCharsets.UTF_8);
        int payload = 7 + line.length + 5, frame = 10 + payload;
        return ByteBuffer.allocate(10 + frame).order(ByteOrder.BIG_ENDIAN)
                .put((byte) 'I').put((byte) 'D').put((byte) '3').put((byte) 3).put((byte) 0).put((byte) 0).putInt(frame)
                .put("SYLT".getBytes(StandardCharsets.US_ASCII)).putInt(payload).putShort((short) 0)
                .put((byte) 3).put("eng".getBytes(StandardCharsets.US_ASCII)).put((byte) 2).put((byte) 1).put((byte) 0)
                .put(line).put((byte) 0).putInt(5500).array();
    }

    private static byte[] bytes(Object object) { return object.toString().getBytes(StandardCharsets.UTF_8); }
    private static JSONObject candidate(String title, int seconds, String lyrics) throws Exception {
        return new JSONObject().put("trackName", title).put("artistName", "艺人").put("albumName", "专辑")
                .put("duration", seconds).put("syncedLyrics", lyrics).put("plainLyrics", "无时间轴");
    }

    static byte[] emptyQqCatalog() throws Exception {
        return bytes(new JSONObject().put("code", 0).put("subcode", 0)
                .put("data", new JSONObject().put("song", new JSONObject().put("list", new JSONArray()))));
    }

    static String live(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        String storage = "metadata-live-" + UUID.randomUUID();
        AtomicInteger requests = new AtomicInteger();
        MetadataProvider.Transport publicHttp = MetadataProvider.publicTransport();
        MetadataProvider.Transport countedHttp = new MetadataProvider.Transport() {
            @Override public byte[] read(String url, int limit) throws Exception {
                requests.incrementAndGet();
                return publicHttp.read(url, limit);
            }

            @Override public byte[] post(String url, byte[] body, int limit) throws Exception {
                requests.incrementAndGet();
                return publicHttp.post(url, body, limit);
            }
        };
        MetadataRepository repository = new MetadataRepository(target, new MetadataProvider(countedHttp), storage);
        Uri audio = Uri.fromFile(new File(target.getCacheDir(), storage + ".wav"));
        MusicLibrary.Track lyricSong = new MusicLibrary.Track("public-lyrics", audio, "Let It Be", "The Beatles",
                "Let It Be", 243000, 44100, 16, "audio/wav", null);
        MusicLibrary.Track coverSong = new MusicLibrary.Track("public-cover", audio, "Come Together", "The Beatles",
                "Abbey Road (Remastered)", 259000, 44100, 16, "audio/wav", null);
        try {
            MetadataRepository.TrackResult lyrics = liveTrack(repository, lyricSong, false);
            MetadataRepository.TrackResult cover = liveTrack(repository, coverSong, true);
            CountDownLatch ready = new CountDownLatch(1);
            AtomicReference<MetadataRepository.ArtistResult> portrait = new AtomicReference<>();
            MetadataRepository.Request request = repository.lookupArtist("Ringo Starr", true, result -> {
                portrait.set(result); ready.countDown();
            });
            if (!ready.await(85, TimeUnit.SECONDS)) request.cancel();
            MetadataRepository.ArtistResult artist = portrait.get();
            int networkCalls = requests.get();
            MetadataRepository.TrackResult cachedLyrics = repository.cachedTrack(lyricSong);
            MetadataRepository.TrackResult cachedCover = repository.cachedTrack(coverSong);
            MetadataRepository.ArtistResult cachedArtist = repository.cachedArtist("Ringo Starr");
            boolean cached = networkCalls == requests.get() && (lyrics == null || lyrics.lyrics == null || cachedLyrics.lyrics != null)
                    && (cover == null || cover.cover == null || cachedCover.cover != null)
                    && (artist == null || artist.description.isEmpty() || cachedArtist.description.equals(artist.description))
                    && (artist == null || artist.image == null || cachedArtist.image != null);
            return "METADATA_LIVE_LYRICS " + (lyrics != null && lyrics.lyrics != null
                    ? lyrics.lyricsSource + " timed=" + lyrics.lyrics.timed + " cache=" + (cachedLyrics.lyrics != null)
                    : unavailable(lyrics == null ? "" : lyrics.message))
                    + "\nMETADATA_LIVE_COVER " + (cover != null && cover.cover != null
                    ? cover.coverSource + " cache=" + (cachedCover.cover != null) : unavailable(cover == null ? "" : cover.message))
                    + "\nMETADATA_LIVE_ARTIST " + (artist != null && !artist.description.isEmpty()
                    ? artist.source + " image=" + (artist.image != null) + " cache=" + !cachedArtist.description.isEmpty()
                        + (artist.message.isEmpty() ? "" : " message=" + artist.message)
                    : unavailable(artist == null ? "" : artist.message))
                    + "\nMETADATA_LIVE_OFFLINE_CACHE verified=" + cached + " networkCalls=" + networkCalls;
        } finally {
            for (File dir : java.util.List.of(new File(target.getCacheDir(), storage),
                    new File(target.getFilesDir(), storage + "-covers"))) {
                File[] pictures = dir.listFiles();
                if (pictures != null) for (File image : pictures) java.nio.file.Files.deleteIfExists(image.toPath());
                java.nio.file.Files.deleteIfExists(dir.toPath());
            }
            target.deleteSharedPreferences(storage);
            target.deleteSharedPreferences(storage + "-covers");
        }
    }

    private static MetadataRepository.TrackResult liveTrack(MetadataRepository repository, MusicLibrary.Track track,
                                                             boolean cover) throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<MetadataRepository.TrackResult> value = new AtomicReference<>();
        MetadataRepository.Request request = repository.lookupTrack(track, cover, !cover, true, result -> {
            value.set(result); ready.countDown();
        });
        if (!ready.await(70, TimeUnit.SECONDS)) request.cancel();
        return value.get();
    }

    private static String unavailable(String message) { return "UNAVAILABLE " + (message.isEmpty() ? "timeout" : message); }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
