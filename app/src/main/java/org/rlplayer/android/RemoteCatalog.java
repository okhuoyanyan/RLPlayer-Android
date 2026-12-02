package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

/** Browsing index for paired PCs whose mobile protocol exposes only ordered track pages. */
final class RemoteCatalog {
    static final int FETCH_SIZE = 100;
    private static final int PARALLEL_PAGES = 3;

    interface PageSource { JSONObject fetch(int offset) throws Exception; }

    record Track(String id, String title, String artist, String album, int rate, int bits, double duration,
                 String sourceName, boolean libraryAudio, String libraryAudioSource) { }
    record Group(String title, String subtitle, List<Track> tracks) { }

    final List<Group> albums;
    final List<Group> artists;

    private RemoteCatalog(List<Group> albums, List<Group> artists) {
        this.albums = albums;
        this.artists = artists;
    }

    static RemoteCatalog load(PageSource source, BooleanSupplier valid, ExecutorService pages) throws Exception {
        try { return loadOnce(source, valid, pages); }
        catch (CatalogChanged changed) { return loadOnce(source, valid, pages); }
    }

    private static RemoteCatalog loadOnce(PageSource source, BooleanSupplier valid, ExecutorService pages) throws Exception {
        Map<String, Group> albums = new LinkedHashMap<>();
        Map<String, Group> artists = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        checkValid(valid);
        JSONObject first = source.fetch(0);
        int total = first.optInt("total", -1);
        String revision = first.optString("revision");
        if (total < 0 || total > 10_000_000) throw invalidPage();
        merge(first, 0, total, revision, albums, artists, seen);
        for (int offset = FETCH_SIZE; offset < total; offset += PARALLEL_PAGES * FETCH_SIZE) {
            checkValid(valid);
            List<Future<JSONObject>> batch = new ArrayList<>(PARALLEL_PAGES);
            try {
                for (int next = offset; next < Math.min(total, offset + PARALLEL_PAGES * FETCH_SIZE); next += FETCH_SIZE) {
                    int pageOffset = next;
                    batch.add(pages.submit(() -> {
                        checkValid(valid);
                        return source.fetch(pageOffset);
                    }));
                }
                for (int i = 0; i < batch.size(); i++) {
                    checkValid(valid);
                    merge(awaitPage(batch.get(i)), offset + i * FETCH_SIZE, total, revision, albums, artists, seen);
                }
            } finally {
                for (Future<JSONObject> page : batch) if (!page.isDone()) page.cancel(true);
            }
        }
        checkValid(valid);
        return new RemoteCatalog(new ArrayList<>(albums.values()), new ArrayList<>(artists.values()));
    }

    private static JSONObject awaitPage(Future<JSONObject> page) throws Exception {
        try { return page.get(); }
        catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception cause) throw cause;
            throw failed;
        }
    }

    private static void merge(JSONObject page, int offset, int total, String revision, Map<String, Group> albums,
                              Map<String, Group> artists, Set<String> seen) throws Exception {
        JSONArray items = page.optJSONArray("items");
        if (items == null || items.length() > FETCH_SIZE || page.optInt("offset", -1) != offset) throw invalidPage();
        if (!revision.equals(page.optString("revision")) || page.optInt("total", -1) != total
                || items.length() != Math.min(FETCH_SIZE, total - offset)
                || page.optBoolean("hasMore") != (offset + FETCH_SIZE < total)) throw new CatalogChanged();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            Track track = new Track(item.optString("id"), item.optString("title"), item.optString("artist"), item.optString("album"),
                    item.optInt("sampleRate"), item.optInt("bits"), item.optDouble("duration", 0),
                    item.optString("sourceName"), item.optBoolean("libraryAudio"), item.optString("libraryAudioSource"));
            if (track.id().isEmpty()) continue;
            if (!seen.add(track.id())) throw new CatalogChanged();
            if (!track.album().trim().isEmpty()) add(albums, key(track.album()) + '\u0000' + key(track.artist()),
                    track.album(), track.artist(), track);
            if (!track.artist().trim().isEmpty()) add(artists, key(track.artist()), track.artist(), "", track);
        }
    }

    private static void checkValid(BooleanSupplier valid) throws InterruptedException {
        if (!valid.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private static IOException invalidPage() { return new PageFailure(UiStrings.t("电脑返回的曲库页无效")); }

    static class PageFailure extends IOException {
        PageFailure(String message) { super(message); }
    }

    private static final class CatalogChanged extends PageFailure {
        CatalogChanged() { super(UiStrings.t("电脑曲库已更新，请重试")); }
    }

    private static String key(String value) { return value.trim().toLowerCase(Locale.ROOT); }

    private static void add(Map<String, Group> groups, String key, String title, String subtitle, Track track) {
        groups.computeIfAbsent(key, unused -> new Group(title, subtitle, new ArrayList<>())).tracks().add(track);
    }
}
