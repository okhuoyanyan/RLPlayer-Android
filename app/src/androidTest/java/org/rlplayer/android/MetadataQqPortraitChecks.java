package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class MetadataQqPortraitChecks {
    private static final String MID = "002OUIDk2T63l5", MID_OTHER = "002dGYUU4SLgTD";

    static String run(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        distinctTrackAnchors(app);
        cancellationAllowsRetry(app);
        existingBiographyAndPortraitSurviveRefresh(app);
        portraitWithoutBiographySurvivesFailedRefresh(app);
        missingPortraitKeepsBiography(app);
        verifiedPortraitFallsBackToAnchoredArtist(app);
        verifiedQuartetPortraitIsRecordingScoped();
        return "METADATA_QQ_PASS track-specific identities and caches stay isolated; cancellation interrupts work and permits retry; biography and portrait caches survive refresh and empty-image outcomes";
    }

    private static void distinctTrackAnchors(Context app) throws Exception {
        String storage = storage("anchors");
        CountDownLatch first = new CountDownLatch(1), second = new CountDownLatch(1), release = new CountDownLatch(1), done = new CountDownLatch(2);
        List<String> titles = Collections.synchronizedList(new ArrayList<>());
        byte[] jpeg = jpeg();
        MetadataProvider provider = new MetadataProvider((url, maximum) -> {
            if (url.contains("u.y.qq.com")) {
                String query = URLDecoder.decode(url, StandardCharsets.UTF_8);
                if (query.contains("\"search_type\":0")) {
                    String title = query.contains("First Song") ? "First Song" : "Second Song";
                    titles.add(title);
                    if (title.equals("First Song")) {
                        first.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("first anchor release");
                    } else second.countDown();
                    return bytes(song(title));
                }
                return bytes(singer());
            }
            if (url.contains("y.gtimg.cn")) return jpeg;
            if (url.contains("wikipedia.org")) return bytes(emptyWiki());
            if (url.contains("musicbrainz.org")) return bytes(emptyBrainz());
            return null;
        });
        MetadataRepository repository = new MetadataRepository(app, provider, storage);
        MetadataRepository.Request firstRequest = null, secondRequest = null;
        try {
            MusicLibrary.Track firstTrack = track("first", "First Song", "Example Person");
            MusicLibrary.Track secondTrack = track("second", "Second Song", "Example Person");
            firstRequest = repository.lookupArtist("Example Person", true, firstTrack, ignored -> done.countDown());
            require(first.await(2, TimeUnit.SECONDS), "first current-track anchor started");
            secondRequest = repository.lookupArtist("Example Person", true, secondTrack, ignored -> done.countDown());
            require(second.await(1, TimeUnit.SECONDS), "a different current track must not join the first track's identity query");
            release.countDown();
            require(done.await(5, TimeUnit.SECONDS), "both current-track lookups complete");
            require(titles.size() == 2 && titles.contains("First Song") && titles.contains("Second Song"), "both local titles were queried");
            MetadataRepository.ArtistResult firstCached = repository.cachedArtist("Example Person", firstTrack);
            MetadataRepository.ArtistResult secondCached = repository.cachedArtist("Example Person", secondTrack);
            require(firstCached.image != null && secondCached.image != null && !firstCached.image.equals(secondCached.image),
                    "different MIDs must not overwrite another current track's portrait cache");
        } finally {
            release.countDown();
            if (firstRequest != null) firstRequest.cancel();
            if (secondRequest != null) secondRequest.cancel();
            cleanup(app, storage);
        }
    }

    private static void cancellationAllowsRetry(Context app) throws Exception {
        String storage = storage("cancel");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), retried = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        AtomicInteger searches = new AtomicInteger();
        AtomicBoolean staleCallback = new AtomicBoolean();
        byte[] jpeg = jpeg();
        MetadataProvider provider = new MetadataProvider((url, maximum) -> {
            if (url.contains("u.y.qq.com")) {
                String query = URLDecoder.decode(url, StandardCharsets.UTF_8);
                if (query.contains("\"search_type\":0")) {
                    if (searches.incrementAndGet() == 1) {
                        entered.countDown();
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("cancellation release");
                        } catch (InterruptedException canceled) {
                            interrupted.countDown();
                            throw canceled;
                        }
                    }
                    return bytes(song("Cancel Song"));
                }
                return bytes(singer());
            }
            if (url.contains("y.gtimg.cn")) return jpeg;
            if (url.contains("wikipedia.org")) return bytes(emptyWiki());
            if (url.contains("musicbrainz.org")) return bytes(emptyBrainz());
            return null;
        });
        MetadataRepository repository = new MetadataRepository(app, provider, storage);
        MetadataRepository.Request first = null, retry = null;
        try {
            first = repository.lookupArtist("Cancel Person", true, track("cancel", "Cancel Song", "Cancel Person"), ignored -> staleCallback.set(true));
            require(entered.await(2, TimeUnit.SECONDS), "cancellable query started");
            first.cancel();
            require(interrupted.await(1, TimeUnit.SECONDS), "sole cancellation interrupts the actual background operation");
            release.countDown();
            retry = repository.lookupArtist("Cancel Person", true, track("cancel", "Cancel Song", "Cancel Person"), ignored -> retried.countDown());
            require(retried.await(2, TimeUnit.SECONDS), "a canceled artist query must not leave a poisoned coalescing entry");
            require(!staleCallback.get() && searches.get() >= 2, "stale callback suppressed and retry performed real work");
        } finally {
            release.countDown();
            if (first != null) first.cancel();
            if (retry != null) retry.cancel();
            cleanup(app, storage);
        }
    }

    private static void existingBiographyAndPortraitSurviveRefresh(Context app) throws Exception {
        String storage = storage("cache");
        AtomicReference<String> biography = new AtomicReference<>("Old verified biography");
        AtomicBoolean refreshing = new AtomicBoolean();
        AtomicInteger qqRefreshes = new AtomicInteger();
        byte[] jpeg = jpeg();
        MetadataProvider provider = new MetadataProvider((url, maximum) -> {
            if (url.contains("u.y.qq.com")) {
                if (refreshing.get()) qqRefreshes.incrementAndGet();
                String query = URLDecoder.decode(url, StandardCharsets.UTF_8);
                return bytes(query.contains("\"search_type\":0") ? song("Cache Song") : singer());
            }
            if (url.contains("y.gtimg.cn")) return jpeg;
            if (url.contains("wikipedia.org")) return bytes(wiki(biography.get()));
            if (url.contains("musicbrainz.org")) return bytes(emptyBrainz());
            return null;
        });
        MetadataRepository repository = new MetadataRepository(app, provider, storage);
        try {
            MetadataRepository.ArtistResult initial = artist(repository, "Cache Person", "Cache Song");
            require(initial != null && initial.image != null && initial.description.equals("Old verified biography"), "cold cache fetched verified bio and portrait");
            Uri original = initial.image;
            refreshing.set(true);
            biography.set("Replacement biography must not overwrite the verified cache");
            MetadataRepository.ArtistResult refreshed = artist(repository, "Cache Person", "Cache Song");
            require(refreshed != null && refreshed.image != null && refreshed.description.equals("Old verified biography"), "image-only completion retains the existing biography and portrait");
            require(refreshed.image.equals(original) && qqRefreshes.get() == 0, "existing portrait avoids a replacement identity query");
        } finally { cleanup(app, storage); }
    }

    private static void portraitWithoutBiographySurvivesFailedRefresh(Context app) throws Exception {
        String storage = storage("portrait-only");
        AtomicInteger qqCalls = new AtomicInteger();
        byte[] jpeg = jpeg();
        MetadataProvider provider = new MetadataProvider((url, maximum) -> {
            if (url.contains("u.y.qq.com")) {
                qqCalls.incrementAndGet();
                String query = URLDecoder.decode(url, StandardCharsets.UTF_8);
                return bytes(query.contains("\"search_type\":0") ? song("Cache Song") : singer());
            }
            if (url.contains("y.gtimg.cn")) return jpeg;
            if (url.contains("wikipedia.org")) return bytes(emptyWiki());
            if (url.contains("musicbrainz.org")) return bytes(emptyBrainz());
            return null;
        });
        MetadataRepository repository = new MetadataRepository(app, provider, storage);
        try {
            MetadataRepository.ArtistResult initial = artist(repository, "Cache Person", "Cache Song");
            require(initial != null && initial.image != null && initial.description.isEmpty(), "cold portrait-only cache");
            Uri original = initial.image;
            int before = qqCalls.get();
            MetadataRepository.ArtistResult refreshed = artist(repository, "Cache Person", "Cache Song");
            require(refreshed != null && refreshed.image != null && refreshed.image.equals(original)
                    && refreshed.description.isEmpty() && qqCalls.get() == before,
                    "failed biography refresh must not invalidate an existing portrait");
        } finally { cleanup(app, storage); }
    }

    private static MetadataRepository.ArtistResult artist(MetadataRepository repository, String name, String title) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<MetadataRepository.ArtistResult> result = new AtomicReference<>();
        MetadataRepository.Request request = repository.lookupArtist(name, true, track(storage("track"), title, name), value -> {
            result.set(value); done.countDown();
        });
        if (!done.await(5, TimeUnit.SECONDS)) request.cancel();
        return result.get();
    }

    private static void missingPortraitKeepsBiography(Context app) throws Exception {
        String storage = storage("no-portrait");
        AtomicInteger images = new AtomicInteger();
        MetadataProvider provider = new MetadataProvider((url, maximum) -> {
            if (url.contains("u.y.qq.com")) {
                String query = URLDecoder.decode(url, StandardCharsets.UTF_8);
                return bytes(query.contains("\"search_type\":0") ? song("Empty Song") : response("singer", new JSONArray()));
            }
            if (url.contains("y.gtimg.cn")) { images.incrementAndGet(); throw new AssertionError("empty portrait must not download"); }
            if (url.contains("wikipedia.org")) return bytes(wiki("Verified biography without portrait"));
            if (url.contains("musicbrainz.org")) return bytes(emptyBrainz());
            return null;
        });
        MetadataRepository repository = new MetadataRepository(app, provider, storage);
        try {
            MetadataRepository.ArtistResult result = artist(repository, "Example Person", "Empty Song");
            require(result != null && result.image == null && result.description.equals("Verified biography without portrait")
                    && images.get() == 0, "an empty portrait leaves verified biography intact without an image download");
        } finally { cleanup(app, storage); }
    }

    private static void verifiedPortraitFallsBackToAnchoredArtist(Context app) throws Exception {
        String storage = storage("verified-fallback");
        String name = "岩永知樹", title = "Exact cellist recording";
        byte[] jpeg = jpeg();
        AtomicBoolean broken = new AtomicBoolean();
        MetadataProvider mock = new MetadataProvider((url, maximum) -> {
            if (url.contains("i-strings.net")) {
                broken.set(true);
                return "invalid image".getBytes(StandardCharsets.UTF_8);
            }
            if (url.contains("u.y.qq.com")) {
                String query = URLDecoder.decode(url, StandardCharsets.UTF_8);
                if (query.contains("\"search_type\":0")) {
                    JSONObject credit = new JSONObject().put("name", name).put("mid", MID).put("id", 18).put("uin", 0);
                    return bytes(response("song", new JSONArray().put(new JSONObject().put("name", title)
                            .put("singer", new JSONArray().put(credit)))));
                }
                return bytes(response("singer", new JSONArray()
                        .put(singer(name, MID_OTHER)).put(singer(name, MID))));
            }
            if (url.contains("y.gtimg.cn")) {
                require(url.contains(MID) && !url.contains(MID_OTHER), "same-name alternate must not download");
                return jpeg;
            }
            return null;
        });
        MetadataRepository repo = new MetadataRepository(app, mock, storage);
        try {
            MetadataRepository.ArtistResult result = artist(repo, name, title);
            require(broken.get() && result != null && result.image != null && result.source.equals("i-strings")
                            && result.description.contains("東京藝術大学") && result.portraitSource.equals("artist-catalogue"),
                    "failed official image falls back to exactly credited portrait while retaining official biography");
        } finally { cleanup(app, storage); }
    }

    private static void verifiedQuartetPortraitIsRecordingScoped() throws Exception {
        String quartet = "Czech Philharmonic String Quartet";
        MetadataProvider.Hit exact = VerifiedArtistSources.profile(quartet, () -> "Csikos Post");
        MetadataProvider.Hit unrelated = VerifiedArtistSources.profile(quartet, () -> "Different recording");
        require(exact != null && exact.source.equals("Philia Hall") && exact.url.endsWith("/180319.php")
                        && VerifiedArtistSources.allowsImage(exact.image)
                        && unrelated != null && unrelated.image.isEmpty()
                        && VerifiedArtistSources.profile("Czech Philharmonic Orchestra", () -> "Csikos Post") == null
                        && !VerifiedArtistSources.allowsImage(exact.image + "?other"),
                "official historical quartet portrait is linked only to the verified recording and exact asset");
    }

    private static JSONObject singer(String name, String mid) throws Exception {
        return new JSONObject().put("singerName", name).put("singerMID", mid)
                .put("singerPic", "https://y.gtimg.cn/music/photo_new/T001R300x300M000" + mid + ".jpg");
    }

    private static MusicLibrary.Track track(String id, String title, String artist) {
        return new MusicLibrary.Track(id, Uri.parse("file:///metadata-qq-fixture.wav"), title, artist, "Album",
                180000, 44100, 16, "audio/wav", null);
    }

    private static JSONObject song(String title) throws Exception {
        String mid = title.equals("Second Song") ? MID_OTHER : MID;
        JSONObject credit = new JSONObject().put("name", "Example Person").put("mid", mid).put("id", 18).put("uin", 0);
        if (title.equals("Cancel Song")) credit.put("name", "Cancel Person");
        if (title.equals("Cache Song")) credit.put("name", "Cache Person");
        JSONObject song = new JSONObject().put("name", title).put("singer", new JSONArray().put(credit));
        return response("song", new JSONArray().put(song));
    }

    private static JSONObject singer() throws Exception {
        JSONArray people = new JSONArray();
        for (String name : new String[]{"Example Person", "Cancel Person", "Cache Person"}) {
            people.put(new JSONObject().put("singerName", name).put("singerMID", MID)
                    .put("singerPic", "https://y.gtimg.cn/music/photo_new/T001R300x300M000" + MID + ".jpg"));
        }
        people.put(new JSONObject().put("singerName", "Example Person").put("singerMID", MID_OTHER)
                .put("singerPic", "https://y.gtimg.cn/music/photo_new/T001R300x300M000" + MID_OTHER + ".jpg"));
        return response("singer", people);
    }

    private static JSONObject response(String collection, JSONArray items) throws Exception {
        return new JSONObject().put("req", new JSONObject().put("code", 0).put("data", new JSONObject()
                .put("body", new JSONObject().put(collection, new JSONObject().put("list", items)))));
    }

    private static JSONObject wiki(String biography) throws Exception {
        JSONObject page = new JSONObject().put("pageid", 11).put("extract", biography)
                .put("terms", new JSONObject().put("description", new JSONArray().put("English singer")));
        return new JSONObject().put("query", new JSONObject().put("pages", new JSONArray().put(page)));
    }

    private static JSONObject emptyWiki() throws Exception {
        return new JSONObject().put("query", new JSONObject().put("pages", new JSONArray()));
    }

    private static JSONObject emptyBrainz() throws Exception {
        return new JSONObject().put("count", 0).put("artists", new JSONArray());
    }

    private static byte[] jpeg() {
        Bitmap bitmap = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xffc68c4f);
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            require(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes), "JPEG fixture");
            require(bytes.size() >= 1024, "JPEG fixture meets the production minimum");
            return bytes.toByteArray();
        } finally { bitmap.recycle(); }
    }

    private static String storage(String prefix) { return "metadata-qq-" + prefix + "-" + UUID.randomUUID(); }
    private static byte[] bytes(Object value) { return value.toString().getBytes(StandardCharsets.UTF_8); }

    private static void cleanup(Context app, String storage) throws Exception {
        File dir = new File(app.getCacheDir(), storage);
        File[] files = dir.listFiles();
        if (files != null) for (File file : files) Files.deleteIfExists(file.toPath());
        Files.deleteIfExists(dir.toPath());
        app.deleteSharedPreferences(storage);
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
