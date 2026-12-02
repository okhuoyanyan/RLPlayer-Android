package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class MetadataRepository {
    private static final long WEEK = TimeUnit.DAYS.toMillis(7);
    private static final long MISS = TimeUnit.HOURS.toMillis(12);
    private static final int RECORD_LIMIT = 160, COVER_RECORD_LIMIT = 512;
    private static final long COVER_STORAGE_LIMIT = 96L * 1024 * 1024;
    private static final long MAX_CHOSEN_IMAGE = 8L * 1024 * 1024;
    private static MetadataRepository instance;
    private final Context context;
    private final SharedPreferences cache;
    private final SharedPreferences choices;
    private final SharedPreferences automaticCovers;
    private final File images;
    private final File selectedImages;
    private final File downloadedCovers;
    private final MetadataProvider provider;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor work = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
    private final ThreadPoolExecutor covers = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
    private final ThreadPoolExecutor coverOptions = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));
    private final ThreadPoolExecutor coverEdits = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));
    private final ThreadPoolExecutor artists = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(12));
    private final Set<String> visibleCoverRequests = new HashSet<>();
    private final android.util.LruCache<String, Long> visibleCoverAttempt = new android.util.LruCache<>(512);
    private final List<BiConsumer<String, Uri>> albumCoverListeners = new CopyOnWriteArrayList<>();

    static synchronized MetadataRepository get(Context context) {
        if (instance == null) instance = new MetadataRepository(context.getApplicationContext(),
                new MetadataProvider(MetadataProvider.publicTransport()), "online-metadata");
        return instance;
    }

    MetadataRepository(Context context, MetadataProvider provider, String storageName) {
        this.context = context;
        this.provider = provider;
        cache = context.getSharedPreferences(storageName, Context.MODE_PRIVATE);
        choices = context.getSharedPreferences(storageName + "-choices", Context.MODE_PRIVATE);
        automaticCovers = context.getSharedPreferences(storageName + "-covers", Context.MODE_PRIVATE);
        downloadedCovers = new File(context.getFilesDir(), storageName + "-covers");
        images = new File(context.getCacheDir(), storageName);
        selectedImages = new File(context.getFilesDir(), storageName + "-choices");
        work.allowCoreThreadTimeOut(true);
        covers.allowCoreThreadTimeOut(true);
        coverOptions.allowCoreThreadTimeOut(true);
        coverEdits.allowCoreThreadTimeOut(true);
        artists.allowCoreThreadTimeOut(true);
    }

    static final class Request {
        private volatile boolean canceled;
        private Future<?> future;
        private Runnable cancelHook;
        void cancel() {
            Future<?> pending;
            Runnable hook;
            synchronized (this) {
                if (canceled) return;
                canceled = true;
                pending = future;
                hook = cancelHook;
            }
            if (pending != null) pending.cancel(true);
            if (hook != null) hook.run();
        }
        private synchronized void attach(Future<?> pending) {
            future = pending;
            if (canceled) pending.cancel(true);
        }
        private synchronized void onCancel(Runnable hook) {
            cancelHook = hook;
            if (canceled) hook.run();
        }
    }

    static final class TrackResult {
        final String trackId, coverSource, coverSourceUrl, coverStatus, lyricsSource, lyricsSourceUrl, message;
        final Uri cover;
        final LocalLyrics lyrics;
        final String lyricFingerprint;
        final boolean manualLyric;
        TrackResult(String trackId, Uri cover, JSONObject artwork, JSONObject lyric, boolean local, String coverStatus,
                    String message, boolean manualLyric) {
            this.trackId = trackId; this.cover = cover; this.message = message;
            this.coverStatus = coverStatus;
            coverSource = local ? "内嵌封面" : cover == null ? "" : artwork.optString("source");
            coverSourceUrl = local || cover == null ? "" : artwork.optString("url");
            String raw = lyric.optString("text");
            LocalLyrics content = raw.isEmpty() ? null : LocalLyrics.parse(raw);
            lyrics = content == null || !content.hasBody() ? null : content;
            lyricsSource = lyrics == null ? "" : lyric.optString("source");
            lyricsSourceUrl = lyrics == null ? "" : lyric.optString("url");
            lyricFingerprint = lyrics == null ? "" : key("lyric-display", raw);
            this.manualLyric = manualLyric;
        }
    }

    static final class ArtistResult {
        final String requestedName, name, description, source, sourceUrl, portraitSource, portraitUrl, message;
        final Uri image;
        ArtistResult(String name, JSONObject data, Uri image, String message) {
            this.requestedName = name; this.name = name; this.image = image; this.message = message;
            description = data.optString("text"); source = data.optString("source"); sourceUrl = data.optString("url");
            portraitSource = image == null ? "" : data.optString("portraitSource", source);
            portraitUrl = image == null ? "" : data.optString("portraitUrl", sourceUrl);
        }
    }

    Uri cover(MusicLibrary.Track track) {
        return artwork(track).uri;
    }

    private record Artwork(Uri uri, JSONObject data, boolean embedded) {}

    private Artwork artwork(MusicLibrary.Track track) {
        Uri selected = selectedCover(track, false);
        if (selected != null) return new Artwork(selected, coverSource("已选封面"), false);
        Uri embedded = embeddedCover(track);
        if (embedded != null) {
            if (sidecarCover(embedded)) return new Artwork(embedded, coverSource("同目录封面"), false);
            return new Artwork(embedded, new JSONObject(), true);
        }
        String singleKey = singleCoverKey(track);
        JSONObject single = read(singleKey);
        Uri singlePicture = cachedCover(singleKey, single);
        if (singlePicture != null) return new Artwork(singlePicture, single, false);
        return albumArtwork(track);
    }

    private Artwork albumArtwork(MusicLibrary.Track track) {
        Uri choice = selectedCover(track, true);
        if (choice != null) return new Artwork(choice, coverSource("已选专辑封面"), false);
        Uri local = commonDiscCover(track);
        if (local != null) return new Artwork(local, coverSource("曲库本地封面"), false);
        String key = coverKey(track);
        JSONObject cached = read(key);
        return new Artwork(cachedCover(key, cached), cached, false);
    }

    Uri albumCover(List<MusicLibrary.Track> tracks) {
        List<MusicLibrary.Track> ordered = new ArrayList<>(tracks);
        ordered.sort(MusicLibrary.ALBUM_ORDER);
        if (!ordered.isEmpty()) {
            Uri manual = selectedCover(ordered.get(0), true);
            if (manual != null) return manual;
        }
        Map<String, List<MusicLibrary.Track>> discs = new HashMap<>();
        for (MusicLibrary.Track track : ordered)
            discs.computeIfAbsent(discIdentity(track), disc -> new ArrayList<>()).add(track);
        Set<String> checkedDiscs = new HashSet<>();
        for (MusicLibrary.Track track : ordered) {
            String disc = discIdentity(track);
            if (checkedDiscs.add(disc)) {
                Uri local = embeddedDiscCover(discs.get(disc), disc);
                if (local != null) return local;
            }
        }
        Set<String> checkedCovers = new HashSet<>();
        for (MusicLibrary.Track track : ordered) {
            String key = coverKey(track);
            if (checkedCovers.add(key)) {
                Uri online = cachedCover(key, read(key));
                if (online != null) return online;
            }
        }
        return null;
    }

    void addAlbumCoverListener(BiConsumer<String, Uri> listener) { albumCoverListeners.add(listener); }
    void removeAlbumCoverListener(BiConsumer<String, Uri> listener) { albumCoverListeners.remove(listener); }

    private long discCoverRevision = -1;
    private final Map<String, Uri> discCovers = new HashMap<>();

    private synchronized Uri commonDiscCover(MusicLibrary.Track track) {
        if (!hasAlbum(track) && !track.isCueTrack()) return null;
        MusicLibrary library = MusicLibrary.get(context);
        long revision = library.metadataRevision();
        if (revision != discCoverRevision) {
            discCovers.clear();
            discCoverRevision = revision;
        }
        String disc = discIdentity(track);
        if (!discCovers.containsKey(disc)) discCovers.put(disc, embeddedDiscCover(library.albumTracks(track), disc));
        Uri cover = discCovers.get(disc);
        return usableFile(cover) ? cover : null;
    }

    private Uri embeddedDiscCover(List<MusicLibrary.Track> tracks, String disc) {
        Uri chosen = null;
        String digest = null;
        for (MusicLibrary.Track member : tracks) {
            if (!disc.equals(discIdentity(member))) continue;
            Uri cover = embeddedCover(member);
            if (cover == null || cover.equals(chosen)) continue;
            if (chosen == null) { chosen = cover; continue; }
            if (digest == null) digest = imageDigest(chosen);
            if (digest.isEmpty() || !digest.equals(imageDigest(cover))) return null;
        }
        return chosen;
    }

    private static String discIdentity(MusicLibrary.Track track) {
        return track.albumKey() + '\u0000' + track.discNumber + '\u0000'
                + (track.isCueTrack() ? "" : track.coverFolder());
    }

    private static boolean hasAlbum(MusicLibrary.Track track) {
        return !PublisherCoverCatalog.missingTag(track.displayAlbum(), "未知专辑", "unknown album");
    }

    static String coverIdentityIssue(MusicLibrary.Track track) {
        return publisherCover(track) != null ? "" : providerCoverIssue(track);
    }

    private static String providerCoverIssue(MusicLibrary.Track track) {
        return MetadataProvider.coverIdentityIssue(track.title, track.displayArtist(), track.displayAlbum(), track.albumArtist);
    }

    private static MetadataProvider.Hit publisherCover(MusicLibrary.Track track) {
        return track.publisherIdentity == null ? null : track.publisherIdentity.cover;
    }

    static boolean canLookupCover(MusicLibrary.Track track) {
        return coverIdentityIssue(track).isEmpty()
                || MetadataProvider.hasLyricsIdentity(track.title, track.displayArtist(), track.durationMs);
    }

    boolean needsCoverLookup(MusicLibrary.Track track) {
        return selectedCover(track, false) == null && selectedCover(track, true) == null
                && embeddedCover(track) == null && canLookupCover(track);
    }

    void requestVisibleCover(MusicLibrary.Track track, boolean album, Uri displayed) {
        if (displayed != null && !new File(images, coverKey(track) + ".img").getPath().equals(displayed.getPath())
                && !new File(images, singleCoverKey(track) + ".img").getPath().equals(displayed.getPath())) return;
        if (!canLookupCover(track)) return;
        String scope = album || coverIdentityIssue(track).isEmpty() ? coverKey(track) : singleCoverKey(track);
        synchronized (visibleCoverRequests) {
            long now = android.os.SystemClock.elapsedRealtime();
            Long tried = visibleCoverAttempt.get(scope);
            if (visibleCoverRequests.size() >= 8 || tried != null && now - tried < 60_000
                    || !visibleCoverRequests.add(scope)) return;
        }
        try {
            covers.execute(() -> {
                try {
                    migrateCover(coverKey(track));
                    if (!album) migrateCover(singleCoverKey(track));
                    Uri before = album ? albumArtwork(track).uri : artwork(track).uri;
                    if (before == null) {
                        if (album || coverIdentityIssue(track).isEmpty()) fetchAlbumCover(track, false);
                        if (!album && artwork(track).uri == null) {
                            fetchCover(track, false);
                            publishCover(track, artwork(track).uri);
                        }
                    }
                } catch (InterruptedException canceled) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                    // A later visible request can retry an unavailable download.
                } finally {
                    synchronized (visibleCoverRequests) {
                        visibleCoverAttempt.put(scope, android.os.SystemClock.elapsedRealtime());
                        visibleCoverRequests.remove(scope);
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            synchronized (visibleCoverRequests) { visibleCoverRequests.remove(scope); }
        }
    }

    private void publishCover(MusicLibrary.Track track, Uri image) {
        if (image == null) return;
        String album = track.albumKey();
        main.post(() -> {
            for (BiConsumer<String, Uri> listener : albumCoverListeners) listener.accept(album, image);
        });
    }

    Request lookupCover(MusicLibrary.Track track, boolean refresh, Consumer<TrackResult> callback) {
        return lookupTrack(track, true, false, refresh, callback);
    }

    private Uri embeddedCover(MusicLibrary.Track track) {
        Uri artwork = track.artwork;
        if (!usableFile(artwork)) return null;
        return !"file".equals(artwork.getScheme()) || validImageFile(new File(artwork.getPath())) ? artwork : null;
    }

    private static boolean sidecarCover(Uri image) {
        String name = image == null ? null : image.getLastPathSegment();
        return name != null && name.endsWith("-sidecar.jpg");
    }

    private static boolean usableFile(Uri artwork) {
        if (artwork == null) return false;
        if (!"file".equals(artwork.getScheme())) return true;
        String path = artwork.getPath();
        File image = path == null ? null : new File(path);
        return image != null && image.isFile() && image.length() > 0;
    }

    record MediaChoice(String id, String labelKey, Uri image, String lyrics, String sourceUrl) {
        MediaChoice(String id, String labelKey, Uri image, String lyrics) { this(id, labelKey, image, lyrics, ""); }
    }
    record MediaChoices(String selected, List<MediaChoice> items, List<MetadataProvider.LyricAvailability> lyricSources) {
        MediaChoices(String selected, List<MediaChoice> items) { this(selected, items, java.util.Collections.emptyList()); }
    }

    Request coverChoices(MusicLibrary.Track track, boolean album, Consumer<MediaChoices> callback) {
        return schedule(coverOptions, () -> {
            List<MediaChoice> rows = new ArrayList<>();
            Set<String> fingerprints = new HashSet<>();
            Uri chosen = selectedCover(track, album);
            String selected = chosen == null ? "" : selectedCoverId(track, album);
            addCoverChoice(rows, fingerprints, chosen,
                    choices.getString(chosenCoverKey(track, album) + "-source", "已选封面"));
            if (!album) {
                Uri local = embeddedCover(track);
                addCoverChoice(rows, fingerprints, local, sidecarCover(local) ? "同目录封面" : "曲库本地封面");
                String single = singleCoverKey(track);
                JSONObject stored = read(single);
                addCoverChoice(rows, fingerprints, cachedCover(single, stored), stored.optString("source"));
            }
            List<MusicLibrary.Track> members = MusicLibrary.get(context).albumTracks(track);
            Set<Uri> reviewed = new HashSet<>();
            for (MusicLibrary.Track member : members) {
                if (rows.size() >= 4 || Thread.currentThread().isInterrupted()) break;
                Uri local = embeddedCover(member);
                if (local != null && reviewed.add(local))
                    addCoverChoice(rows, fingerprints, local, sidecarCover(local) ? "同目录封面" : "曲库本地封面");
            }
            String albumKey = coverKey(track);
            JSONObject storedAlbum = read(albumKey);
            addCoverChoice(rows, fingerprints, cachedCover(albumKey, storedAlbum), storedAlbum.optString("source"));

            StringBuilder ignored = new StringBuilder();
            MetadataProvider.Hit publisher = publisherCover(track);
            if (publisher != null) runSection(ignored, publisher.source,
                    () -> addRemoteCover(rows, fingerprints, track, publisher));
            if (!album) runSection(ignored, UiStrings.t("单曲封面"), () -> {
                for (MetadataProvider.Hit hit : provider.singleCovers(track.title, track.displayArtist(),
                        track.displayAlbum(), track.durationMs)) addRemoteCover(rows, fingerprints, track, hit);
            });
            runSection(ignored, UiStrings.t("专辑封面"), () -> {
                if (!providerCoverIssue(track).isEmpty() || rows.size() >= 10) return;
                Set<String> editions = new HashSet<>();
                provider.cover(track.title, track.displayArtist(), track.displayAlbum(), track.albumArtist, hit -> {
                    if ((hit.url.isEmpty() || !editions.contains(hit.source + " " + hit.url))
                            && addRemoteCover(rows, fingerprints, track, hit)) {
                        editions.add(hit.source + " " + hit.url);
                    }
                    return rows.size() >= 10;
                });
            });
            return new MediaChoices(selected, rows);
        }, callback, () -> new MediaChoices("", java.util.Collections.emptyList()));
    }

    private boolean addRemoteCover(List<MediaChoice> rows, Set<String> fingerprints, MusicLibrary.Track track,
                                   MetadataProvider.Hit hit) throws InterruptedException {
        if (rows.size() >= 10) return false;
        try {
            String key = key("cover-option", choiceScope(track), hit.image);
            Uri image = candidateImage(key, hit);
            if (image == null) return false;
            addCoverChoice(rows, fingerprints, image, hit.source);
            return true;
        } catch (InterruptedException canceled) {
            throw canceled;
        } catch (Exception unavailable) {
            return false;
        }
    }

    Request lyricsChoices(MusicLibrary.Track track, Consumer<MediaChoices> partial, Consumer<MediaChoices> complete) {
        return schedule(work, emit -> {
            List<MediaChoice> rows = new ArrayList<>();
            JSONObject picked = chosenLyric(track);
            String selected = addLyricChoice(rows, picked);
            StringBuilder ignored = new StringBuilder();
            runSection(ignored, UiStrings.t("本地歌词"), () -> {
                MetadataProvider.Hit bound = MetadataLocalLyrics.readBound(context, track);
                if (bound != null) addLyricChoice(rows, lyricData(bound.text, bound.source));
                MetadataProvider.Hit sidecar = MetadataLocalLyrics.readSidecar(context, track);
                if (sidecar != null) addLyricChoice(rows, lyricData(sidecar.text, sidecar.source));
            });
            if (!track.isCueTrack()) runSection(ignored, UiStrings.t("内嵌歌词"),
                    () -> addLyricChoice(rows, lyricData(AudioMetadata.embeddedLyrics(context, track.uri), "内嵌歌词")));
            addLyricChoice(rows, read(lyricKey(track)));
            emit.accept(lyricChoicesSnapshot(selected, rows, null));
            try {
                MetadataProvider.LyricReport report = provider.lyricCandidates(track.title, track.displayArtist(),
                        track.displayAlbum(), track.durationMs, source -> {},
                        found -> emit.accept(lyricChoicesSnapshot(selected, rows, found)));
                return lyricChoicesSnapshot(selected, rows, report);
            } catch (InterruptedException canceled) {
                Thread.currentThread().interrupt();
                return lyricChoicesSnapshot(selected, rows, null);
            } catch (Exception unavailable) {
                return lyricChoicesSnapshot(selected, rows, null);
            }
        }, partial, complete, () -> new MediaChoices("", java.util.Collections.emptyList()));
    }

    private static MediaChoices lyricChoicesSnapshot(String selected, List<MediaChoice> local,
                                                     MetadataProvider.LyricReport online) {
        List<MediaChoice> rows = new ArrayList<>(local);
        if (online != null) {
            for (MetadataProvider.Hit hit : online.candidates()) addLyricChoice(rows, lyricData(hit.text, hit.source, hit.url));
        }
        rows.sort(java.util.Comparator.comparing((MediaChoice item) -> !LocalLyrics.parse(item.lyrics()).timed));
        return new MediaChoices(selected, rows, online == null ? java.util.Collections.emptyList() : online.sources());
    }

    private Uri candidateImage(String key, MetadataProvider.Hit hit) throws Exception {
        Uri cached = cachedImage(key, read(key));
        if (cached != null) return cached;
        if (!saveCoverImage(key, hit)) return null;
        save(key, hit);
        return cachedImage(key, read(key));
    }

    private void addCoverChoice(List<MediaChoice> rows, Set<String> fingerprints, Uri image, String label) {
        if (rows.size() >= 10) return;
        String id = imageDigest(image);
        if (id.isEmpty()) return;
        android.graphics.Bitmap bitmap = CoverBitmap.read(context.getContentResolver(), image, 96);
        if (bitmap == null) return;
        try {
            String fingerprint = CoverBitmap.fingerprint(bitmap);
            if (!fingerprints.add(fingerprint)) return;
            rows.add(new MediaChoice(id, label.isEmpty() ? "专辑封面" : label, image, ""));
        } finally { bitmap.recycle(); }
    }

    private static String addLyricChoice(List<MediaChoice> rows, JSONObject data) {
        String lyric = data.optString("text");
        if (lyric.isEmpty()) return "";
        LocalLyrics parsed = LocalLyrics.parse(lyric);
        if (!parsed.hasBody()) return "";
        String source = data.optString("source");
        if (source.isEmpty()) source = "本地歌词";
        String id = key("lyric-choice", source, lyric);
        for (MediaChoice row : rows) if (id.equals(row.id)) return id;
        rows.add(new MediaChoice(id, source, null, lyric, data.optString("url")));
        return id;
    }

    Request changeCover(MusicLibrary.Track track, boolean album, MediaChoice option, Consumer<String> callback) {
        return storeCoverChoice(track, album, option == null ? null : option.image,
                option == null ? null : option.id, option == null ? "" : option.labelKey, callback);
    }

    Request importCover(MusicLibrary.Track track, boolean album, Uri image, Consumer<String> callback) {
        return storeCoverChoice(track, album, image, null, "曲库本地封面", callback);
    }

    private Request storeCoverChoice(MusicLibrary.Track track, boolean album, Uri image, String expected,
                                     String source, Consumer<String> callback) {
        return schedule(coverEdits, () -> {
            try {
                synchronized (choices) {
                    String previous = selectedCoverId(track, album);
                    String key = chosenCoverKey(track, album);
                    SharedPreferences.Editor edit = choices.edit();
                    if (!album) edit.remove(legacyChosenCoverKey(track));
                    if (image == null) edit.remove(key).remove(key + "-source");
                    else edit.putString(key, saveChoiceImage(image, expected)).putString(key + "-source", source);
                    if (!edit.commit()) return UiStrings.t("无法保存封面选择");
                    releaseManualImages(java.util.Collections.singleton(previous));
                    return "";
                }
            } catch (InterruptedException canceled) {
                Thread.currentThread().interrupt();
                return "";
            } catch (Exception failed) { return UiStrings.t("无法保存封面，候选图片可能已失效"); }
        }, callback, () -> UiStrings.t("封面操作较多，请稍后重试"));
    }

    Request inheritAlbumCover(List<MusicLibrary.Track> tracks, Consumer<String> callback) {
        return schedule(covers, () -> {
            if (tracks.isEmpty()) return UiStrings.t("专辑中没有曲目");
            MusicLibrary.Track anchor = tracks.get(0);
            for (MusicLibrary.Track track : tracks)
                if (!anchor.albumKey().equals(track.albumKey())) return UiStrings.t("专辑曲目已变化，请重新打开");
            Uri picture = albumCover(tracks);
            if (picture == null) {
                fetchAlbumCover(anchor, false);
                picture = albumCover(tracks);
            }
            if (picture == null) return UiStrings.t("没有可用的专辑封面");
            try {
                synchronized (choices) {
                    String id = saveChoiceImage(picture, imageDigest(picture));
                    SharedPreferences.Editor edit = choices.edit();
                    Set<String> replaced = new HashSet<>();
                    for (MusicLibrary.Track track : tracks) {
                        replaced.add(selectedCoverId(track, false));
                        String key = chosenCoverKey(track, false);
                        edit.putString(key, id).putString(key + "-source", "专辑封面")
                                .remove(legacyChosenCoverKey(track));
                    }
                    if (!edit.commit()) return UiStrings.t("无法保存专辑封面");
                    releaseManualImages(replaced);
                    return "";
                }
            } catch (Exception failed) { return UiStrings.t("无法保存专辑封面"); }
        }, callback, () -> UiStrings.t("封面操作较多，请稍后重试"));
    }

    private void releaseManualImages(Set<String> replaced) {
        Set<?> retained = new HashSet<>(choices.getAll().values());
        for (String id : replaced)
            if (id.matches("[a-f0-9]{64}") && !retained.contains(id))
                new AtomicFile(new File(selectedImages, id + ".img")).delete();
    }

    Request changeLyrics(MusicLibrary.Track track, MediaChoice option, Consumer<String> callback) {
        return schedule(() -> {
            SharedPreferences.Editor edit = choices.edit();
            if (option == null) edit.remove(chosenLyricKey(track));
            else edit.putString(chosenLyricKey(track), lyricData(option.lyrics, option.labelKey, option.sourceUrl).toString());
            return edit.commit() ? "" : UiStrings.t("无法保存歌词选择");
        }, callback, () -> UiStrings.t("歌词操作较多，请稍后重试"));
    }

    private String saveChoiceImage(Uri uri, String expected) throws Exception {
        byte[] bytes = imageBytes(uri);
        if (expected != null && !digestImage(bytes).equals(expected))
            throw new IOException(UiStrings.t("候选图片失效"));
        bytes = CoverBitmap.fit(bytes);
        if (bytes == null || !validImage(bytes)) throw new IOException(UiStrings.t("候选图片失效"));
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        String id = digestImage(bytes);
        if (!selectedImages.isDirectory() && !selectedImages.mkdirs() && !selectedImages.isDirectory())
            throw new IOException(UiStrings.t("无法创建封面选择目录"));
        writeImageFile(new File(selectedImages, id + ".img"), bytes);
        return id;
    }

    private byte[] imageBytes(Uri uri) throws IOException {
        if (!usableFile(uri)) throw new IOException(UiStrings.t("图片不存在"));
        try (java.io.InputStream stream = context.getContentResolver().openInputStream(uri)) {
            if (stream == null) throw new IOException(UiStrings.t("图片不可读"));
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            for (int n; (n = stream.read(chunk)) != -1;) {
                if (bytes.size() + n > MAX_CHOSEN_IMAGE) throw new IOException(UiStrings.t("图片超过大小限制"));
                bytes.write(chunk, 0, n);
            }
            return bytes.toByteArray();
        }
    }

    private String imageDigest(Uri uri) {
        try { return digestImage(imageBytes(uri)); }
        catch (IOException | SecurityException unavailable) { return ""; }
    }

    private static String digestImage(byte[] bytes) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private String selectedCoverId(MusicLibrary.Track track, boolean album) {
        String legacy = album ? "" : choices.getString(legacyChosenCoverKey(track), "");
        return choices.getString(chosenCoverKey(track, album), legacy);
    }

    private Uri selectedCover(MusicLibrary.Track track, boolean album) {
        String name = selectedCoverId(track, album);
        if (!name.matches("[a-f0-9]{64}")) return null;
        File file = new File(selectedImages, name + ".img");
        return validImageFile(file) ? Uri.fromFile(file) : null;
    }

    private JSONObject chosenLyric(MusicLibrary.Track track) {
        String stored = choices.getString(chosenLyricKey(track), "");
        JSONObject picked;
        if (stored.startsWith("{")) {
            try { picked = new JSONObject(stored); }
            catch (org.json.JSONException invalid) { picked = lyricData(stored, "本地歌词"); }
        } else picked = lyricData(stored, "本地歌词");
        return LocalLyrics.parse(picked.optString("text")).hasBody() ? picked : new JSONObject();
    }

    private static JSONObject lyricData(String text, String source) {
        return lyricData(text, source, "");
    }

    private static JSONObject lyricData(String text, String source, String url) {
        try { return new JSONObject().put("text", text).put("source", source).put("url", url); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    TrackResult cachedTrack(MusicLibrary.Track track) { return trackResult(track, ""); }

    ArtistResult cachedArtist(String name) { return artistResult(name, ""); }
    ArtistResult cachedArtist(String name, MusicLibrary.Track current) { return artistResult(name, "", artistKey(name, current)); }

    MetadataProvider.EditionFacts cachedEdition(MusicLibrary.Track track, boolean album) {
        if (track.publisherIdentity != null && track.publisherIdentity.edition.available()) return track.publisherIdentity.edition;
        return editionResult(read(editionKey(track, album)));
    }

    Request lookupEditionTags(MusicLibrary.Track track, Consumer<MetadataProvider.EditionFacts> done) {
        return schedule(artists, () -> AudioMetadata.editionTags(context, track), done, () -> null);
    }

    Request lookupEdition(MusicLibrary.Track track, boolean album, Consumer<MetadataProvider.EditionFacts> done) {
        String key = editionKey(track, album);
        return schedule(artists, () -> {
            if (track.publisherIdentity != null && track.publisherIdentity.edition.available()) return track.publisherIdentity.edition;
            JSONObject saved = read(key);
            if (fresh(saved)) return editionResult(saved);
            try {
                MetadataProvider.EditionFacts result = provider.editionFacts(track.title, track.displayArtist(), track.displayAlbum(),
                        track.albumArtist, track.durationMs, album);
                if (!Thread.currentThread().isInterrupted()) {
                    JSONObject data = new JSONObject().put("cached", System.currentTimeMillis());
                    if (result != null) data.put("year", result.year()).put("genre", result.genre()).put("label", result.label())
                            .put("source", result.source()).put("url", result.url());
                    store(key, data);
                }
                return result;
            } catch (InterruptedException canceled) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception unavailable) {
                return editionResult(saved);
            }
        }, done, () -> cachedEdition(track, album));
    }

    private static String editionKey(MusicLibrary.Track track, boolean album) {
        String name = track.displayAlbum();
        return album ? key("edition-album", track.albumKey(), name, track.albumArtist)
                : key("edition-track", track.id, track.title, track.displayArtist(), name, track.albumArtist, Long.toString(track.durationMs));
    }

    private static MetadataProvider.EditionFacts editionResult(JSONObject data) {
        MetadataProvider.EditionFacts result = new MetadataProvider.EditionFacts(data.optString("year"), data.optString("genre"),
                data.optString("label"), data.optString("source"), data.optString("url"));
        return result.available() ? result : null;
    }

    Request lookupLocalLyrics(MusicLibrary.Track track, Consumer<TrackResult> callback) {
        return schedule(() -> {
            StringBuilder message = new StringBuilder();
            JSONObject local = localLyric(track, message);
            return trackResult(track, "", message.toString(), local);
        }, callback, () -> trackResult(track, ""));
    }

    Request lookupTrack(MusicLibrary.Track track, boolean cover, boolean lyrics, boolean refresh, Consumer<TrackResult> callback) {
        return schedule(cover && !lyrics ? covers : work, () -> {
            StringBuilder message = new StringBuilder();
            String coverStatus = cover ? fetchCover(track, refresh) : "";
            JSONObject local = null;
            if (lyrics) {
                local = localLyric(track, message);
            }
            if (lyrics && chosenLyric(track).optString("text").isEmpty() && !preferredLocalLyric(local)) {
                String key = lyricKey(track);
                JSONObject old = read(key);
                boolean hasIdentity = MetadataProvider.hasLyricsIdentity(track.title, track.displayArtist(), track.durationMs);
                if (hasIdentity) {
                    try {
                        boolean upgrade = old.optInt("lyricSearch") < 3 && !timedLyric(old);
                        if (refresh || !freshLyric(old) || upgrade) {
                            MetadataProvider.Hit hit = provider.lyrics(track.title, track.displayArtist(), track.displayAlbum(), track.durationMs);
                            if (hit != null && (LocalLyrics.parse(hit.text).timed
                                    || !timedLyric(old) && (!hit.instrumental || old.optString("text").isEmpty()))) {
                                save(key, hit);
                            } else {
                                store(key, old.put("cached", System.currentTimeMillis()).put("lyricSearch", 3));
                            }
                        }
                    } catch (InterruptedException canceled) {
                        Thread.currentThread().interrupt();
                        return trackResult(track, coverStatus, message.toString(), local);
                    } catch (Exception unavailable) {
                        add(message, UiStrings.t("歌词来源暂不可用"));
                    }
                }
                JSONObject latest = read(key);
                if (local == null && latest.optString("text").isEmpty() && message.length() == 0) {
                    if (!hasIdentity) add(message, UiStrings.t("缺少可靠的曲名、艺人或时长，无法确认联网歌词"));
                    else if (latest.optBoolean("instrumental")) add(message, UiStrings.t("此版本被标记为纯器乐"));
                    else add(message, UiStrings.t("未找到与这首曲目匹配的歌词"));
                }
            }
            return trackResult(track, coverStatus, message.toString(), local);
        }, callback, () -> trackResult(track, "查询较多，请稍后重试"));
    }

    private JSONObject localLyric(MusicLibrary.Track track, StringBuilder message) {
        JSONObject[] result = new JSONObject[1];
        runSection(message, UiStrings.t("本地歌词"), () -> {
            MetadataProvider.Hit matched = MetadataLocalLyrics.readBound(context, track);
            if (matched == null) matched = MetadataLocalLyrics.readSidecar(context, track);
            if (matched != null && LocalLyrics.parse(matched.text).hasBody()) result[0] = lyricData(matched.text, matched.source);
        });
        if (!preferredLocalLyric(result[0]) && !track.isCueTrack()) runSection(message, UiStrings.t("内嵌歌词"), () -> {
            String embedded = AudioMetadata.embeddedLyrics(context, track.uri);
            LocalLyrics parsed = LocalLyrics.parse(embedded);
            if (parsed.hasBody() && (parsed.timed || result[0] == null)) result[0] = lyricData(embedded, "内嵌歌词");
        });
        return result[0];
    }

    private static boolean timedLyric(JSONObject lyric) {
        return lyric != null && LocalLyrics.parse(lyric.optString("text")).timed;
    }

    private static boolean preferredLocalLyric(JSONObject lyric) {
        return lyric != null && (MetadataLocalLyrics.BOUND.equals(lyric.optString("source")) || timedLyric(lyric));
    }

    private static boolean freshLyric(JSONObject lyric) {
        long age = System.currentTimeMillis() - lyric.optLong("cached", 0);
        long max = lyric.optString("text").isEmpty() ? MISS
                : timedLyric(lyric) ? WEEK : java.util.concurrent.TimeUnit.MINUTES.toMillis(15);
        return age >= 0 && age < max;
    }

    private String fetchCover(MusicLibrary.Track track, boolean refresh) {
        if (selectedCover(track, false) != null || selectedCover(track, true) != null || embeddedCover(track) != null) return "";
        if (!refresh && artwork(track).uri != null) return "";
        String singleKey = singleCoverKey(track);
        JSONObject single = read(singleKey);
        if (!refresh && cachedCover(singleKey, single) != null) return "";
        if (refresh || !fresh(single) || cachedCover(singleKey, single) == null && !single.optString("source").isEmpty()) {
            StringBuilder ignored = new StringBuilder();
            runSection(ignored, UiStrings.t("单曲封面"), () -> {
                List<MetadataProvider.Hit> hits = provider.singleCovers(track.title, track.displayArtist(),
                        track.displayAlbum(), track.durationMs);
                for (MetadataProvider.Hit hit : hits) {
                    if (!trySaveCover(singleKey, hit)) continue;
                    save(singleKey, hit);
                    return;
                }
                if (hits.isEmpty() && cachedCover(singleKey, single) == null)
                    store(singleKey, new JSONObject().put("cached", System.currentTimeMillis()));
            });
            if (cachedCover(singleKey, read(singleKey)) != null) return "";
        }
        return fetchAlbumCover(track, refresh);
    }

    private boolean trySaveCover(String key, MetadataProvider.Hit hit) throws InterruptedException {
        try { return saveCoverImage(key, hit); }
        catch (InterruptedException canceled) { throw canceled; }
        catch (Exception unavailable) { return false; }
    }

    private String fetchAlbumCover(MusicLibrary.Track track, boolean refresh) {
        String missing = coverIdentityIssue(track);
        if (!missing.isEmpty()) return missing;
        String key = coverKey(track);
        JSONObject old = read(key);
        if (!refresh && fresh(old) && (cachedCover(key, old) != null || old.optInt("coverSearch") == 2)) return "";
        try {
            MetadataProvider.Hit publisher = publisherCover(track);
            MetadataProvider.Hit hit = publisher == null || !trySaveCover(key, publisher) ? null : publisher;
            if (hit == null && providerCoverIssue(track).isEmpty()) {
                hit = provider.cover(track.title, track.displayArtist(), track.displayAlbum(), track.albumArtist,
                        candidate -> saveCoverImage(key, candidate));
            }
            if (hit == null && publisher != null) return "已核对到发行商资料，封面下载或解码失败，可以重试";
            if (hit != null) {
                save(key, hit);
                publishCover(track, cachedCover(key, read(key)));
            }
            else if (cachedCover(key, old) == null) store(key, new JSONObject().put("cached", System.currentTimeMillis()).put("coverSearch", 2));
            return "";
        } catch (InterruptedException canceled) {
            Thread.currentThread().interrupt();
            return "";
        } catch (MetadataProvider.CoverUnavailable unavailable) {
            return unavailable.matched ? "已核对到专辑，封面下载或解码失败，可以重试"
                    : "封面来源暂时不可用，可以重试";
        } catch (Exception problem) {
            return "无法保存封面，可以重试";
        }
    }

    private static final class ArtistWaiter {
        final Request view;
        final Consumer<ArtistResult> callback;
        ArtistWaiter(Request view, Consumer<ArtistResult> callback) { this.view = view; this.callback = callback; }
    }
    private static final class ArtistLookup {
        final java.util.List<ArtistWaiter> waiting = new java.util.ArrayList<>();
        Request worker;
    }
    private final java.util.Map<String, ArtistLookup> artistRequests = new java.util.HashMap<>();

    Request lookupArtist(String name, boolean refresh, Consumer<ArtistResult> callback) {
        return lookupArtist(name, refresh, null, callback);
    }

    Request lookupArtist(String name, boolean refresh, MusicLibrary.Track current, Consumer<ArtistResult> callback) {
        Request view = new Request();
        String identity = MetadataProvider.normalize(name) + "\n" + (current == null ? "" : MetadataProvider.normalize(current.title));
        ArtistLookup shared;
        boolean start = false;
        synchronized (artistRequests) {
            ArtistLookup existing = artistRequests.get(identity);
            shared = existing == null ? new ArtistLookup() : existing;
            if (existing == null) {
                artistRequests.put(identity, shared);
                start = true;
            }
            ArtistWaiter waiter = new ArtistWaiter(view, callback);
            shared.waiting.add(waiter);
            view.onCancel(() -> cancelArtistLookup(identity, shared, waiter));
        }
        if (start) {
            Request worker = schedule(artists, () -> {
                String key = artistKey(name, current);
                JSONObject old = read(key);
                StringBuilder message = new StringBuilder();
                runSection(message, UiStrings.t("艺人资料"), () -> {
                    if (MetadataProvider.normalize(name).isEmpty()) return;
                    boolean existingPortrait = cachedImage(key, old) != null;
                    boolean existingBiography = !old.optString("text").isEmpty();
                    boolean recentMiss = !existingPortrait && !existingBiography
                            && old.optInt("artistSearch") == 3 && fresh(old);
                    if ((!existingPortrait || !existingBiography) && (refresh || !recentMiss)) {
                        MetadataProvider.Hit hit = provider.artist(name, () -> existingPortrait ? "" : artistTrackTitle(name, current),
                                candidate -> !existingPortrait && saveImage(key, candidate));
                        if (hit != null) storeArtist(key, old, hit, existingPortrait, existingBiography);
                        else if (!existingBiography && !existingPortrait)
                            store(key, new JSONObject().put("cached", System.currentTimeMillis()).put("artistSearch", 3));
                    }
                    JSONObject latest = read(key);
                    if (latest.optString("text").isEmpty()) add(message, UiStrings.t("没有找到匹配艺人简介"));
                    if (cachedImage(key, latest) == null) add(message, UiStrings.t("暂无可验证的艺人头像"));
                });
                return artistResult(name, message.toString(), key);
            }, result -> finishArtistLookup(identity, shared, result), () -> artistResult(name, "查询较多，请稍后重试", artistKey(name, current)));
            boolean cancel;
            synchronized (artistRequests) {
                shared.worker = worker;
                cancel = artistRequests.get(identity) != shared;
            }
            if (cancel) worker.cancel();
        }
        return view;
    }

    private void cancelArtistLookup(String identity, ArtistLookup shared, ArtistWaiter waiter) {
        Request worker = null;
        synchronized (artistRequests) {
            if (!shared.waiting.remove(waiter) || !shared.waiting.isEmpty() || artistRequests.get(identity) != shared) return;
            artistRequests.remove(identity);
            worker = shared.worker;
        }
        if (worker != null) worker.cancel();
    }

    private void finishArtistLookup(String identity, ArtistLookup shared, ArtistResult result) {
        java.util.List<ArtistWaiter> waiting;
        synchronized (artistRequests) {
            if (artistRequests.get(identity) != shared) return;
            artistRequests.remove(identity);
            waiting = new java.util.ArrayList<>(shared.waiting);
        }
        for (ArtistWaiter waiter : waiting) if (!waiter.view.canceled) waiter.callback.accept(result);
    }

    private long artistAnchorRevision = -1;
    private final java.util.Map<String, String> artistAnchors = new java.util.HashMap<>();

    private String artistTrackTitle(String name, MusicLibrary.Track current) {
        if (portraitAnchor(current, name)) return current.title;
        MusicLibrary library = MusicLibrary.get(context);
        long revision = library.metadataRevision();
        synchronized (artistAnchors) {
            if (revision != artistAnchorRevision) {
                artistAnchors.clear();
                for (MusicLibrary.Track track : library.tracks()) {
                    if (Thread.currentThread().isInterrupted()) return "";
                    for (String artist : MetadataProvider.creditedArtists(track.displayArtist()))
                        if (portraitAnchor(track, artist)) artistAnchors.putIfAbsent(MetadataProvider.normalize(artist), track.title);
                }
                artistAnchorRevision = revision;
            }
            return artistAnchors.getOrDefault(MetadataProvider.normalize(name), "");
        }
    }

    private void storeArtist(String key, JSONObject old, MetadataProvider.Hit hit, boolean existingPortrait,
                             boolean existingBiography) throws Exception {
        JSONObject updated = new JSONObject(old.toString());
        if (existingPortrait && updated.optString("portraitSource").isEmpty()) {
            updated.put("portraitSource", old.optString("source"));
            updated.put("portraitUrl", old.optString("url"));
        }
        if (!existingBiography && (!hit.text.isEmpty() || updated.optString("source").isEmpty())) {
            updated.put("text", hit.text).put("source", hit.source).put("url", hit.url);
        }
        if (!existingPortrait && !hit.image.isEmpty()) {
            updated.put("portraitSource", hit.portraitSource.isEmpty() ? hit.source : hit.portraitSource);
            updated.put("portraitUrl", hit.portraitSource.isEmpty() ? hit.url : hit.portraitUrl);
        }
        updated.put("hasImage", existingPortrait || !hit.image.isEmpty())
                .put("cached", System.currentTimeMillis()).put("artistSearch", 2);
        store(key, updated);
    }

    private static boolean portraitAnchor(MusicLibrary.Track track, String name) {
        if (track == null || track.title.trim().length() < 2 || track.title.length() > 200
                || PublisherCoverCatalog.missingTag(track.title, "未知曲目", "unknown title")
                || MetadataProvider.same(track.title, "未命名音频"))
            return false;
        for (String artist : MetadataProvider.creditedArtists(track.displayArtist()))
            if (MetadataProvider.same(name, artist)) return true;
        return false;
    }

    private interface Value<T> { T result(); }
    private interface Job { void run() throws Exception; }

    private <T> Request schedule(Value<T> job, Consumer<T> callback, Value<T> busy) {
        return schedule(work, job, callback, busy);
    }

    private <T> Request schedule(ThreadPoolExecutor executor, Value<T> job, Consumer<T> callback, Value<T> busy) {
        return schedule(executor, unused -> job.result(), ignored -> {}, callback, busy);
    }

    private <T> Request schedule(ThreadPoolExecutor executor, java.util.function.Function<Consumer<T>, T> job,
                                 Consumer<T> progress, Consumer<T> callback, Value<T> busy) {
        Request request = new Request();
        try {
            executor.purge();
            request.attach(executor.submit(() -> {
                T result = job.apply(value -> main.post(() -> { if (!request.canceled) progress.accept(value); }));
                main.post(() -> { if (!request.canceled) callback.accept(result); });
            }));
        } catch (RejectedExecutionException full) {
            main.post(() -> { if (!request.canceled) callback.accept(busy.result()); });
        }
        return request;
    }

    private static void runSection(StringBuilder message, String section, Job operation) {
        if (Thread.currentThread().isInterrupted()) return;
        try { operation.run(); }
        catch (InterruptedException canceled) { Thread.currentThread().interrupt(); }
        catch (Exception error) { add(message, UiStrings.f("%1$s服务暂时不可用，可稍后重试", section)); }
    }

    private static void add(StringBuilder message, String line) {
        if (message.length() > 0) message.append('\n');
        message.append(line);
    }

    private TrackResult trackResult(MusicLibrary.Track track, String message) { return trackResult(track, "", message); }

    private TrackResult trackResult(MusicLibrary.Track track, String incomingStatus, String message) {
        return trackResult(track, incomingStatus, message, null);
    }

    private TrackResult trackResult(MusicLibrary.Track track, String incomingStatus, String message, JSONObject localLyric) {
        Artwork artwork = artwork(track);
        Uri actual = artwork.uri;
        String status = incomingStatus;
        if (actual == null && status.isEmpty()) {
            status = coverIdentityIssue(track);
            if (status.isEmpty()) status = artwork.data.optInt("coverSearch") == 2 && fresh(artwork.data)
                    ? "没有找到与曲目、艺人和专辑一致的封面" : "无内嵌封面，可联网查询";
        }
        JSONObject picked = chosenLyric(track);
        JSONObject online = read(lyricKey(track));
        boolean manualLyric = !picked.optString("text").isEmpty();
        JSONObject lyric = manualLyric ? picked
                : localLyric == null || !preferredLocalLyric(localLyric) && timedLyric(online) ? online : localLyric;
        return new TrackResult(track.id, actual, artwork.data, lyric, artwork.embedded, status, message, manualLyric);
    }

    private ArtistResult artistResult(String name, String message) { return artistResult(name, message, artistKey(name)); }

    private ArtistResult artistResult(String name, String message, String key) {
        JSONObject data = read(key);
        return new ArtistResult(name, data, cachedImage(key, data), message);
    }

    private boolean saveCoverImage(String key, MetadataProvider.Hit hit) throws Exception {
        byte[] bytes = provider.image(hit.image);
        if (bytes == null) return false;
        bytes = CoverBitmap.fit(bytes);
        if (bytes == null || !validImage(bytes)) throw new IOException(UiStrings.t("元数据图片解码失败"));
        if (!isAutomaticCover(key)) return writeImage(key, bytes);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (!downloadedCovers.isDirectory() && !downloadedCovers.mkdirs() && !downloadedCovers.isDirectory())
            throw new IOException(UiStrings.t("无法创建元数据图片缓存"));
        writeImageFile(new File(downloadedCovers, key + ".img"), bytes);
        return true;
    }

    private static JSONObject coverSource(String source) {
        try { return new JSONObject().put("source", source); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private boolean saveImage(String key, MetadataProvider.Hit hit) throws Exception {
        byte[] bytes = provider.image(hit.image);
        if (bytes == null) return false;
        if (VerifiedArtistSources.allowsImage(hit.image)) bytes = fitVerifiedPortrait(bytes);
        if (!validImage(bytes)) throw new IOException(UiStrings.t("元数据图片解码失败"));
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        return writeImage(key, bytes);
    }

    static byte[] fitVerifiedPortrait(byte[] bytes) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        int edge = Math.max(options.outWidth, options.outHeight);
        if (edge <= 2048 || edge > 2304) return bytes;
        options.inJustDecodeBounds = false;
        options.inSampleSize = 2;
        android.graphics.Bitmap photo = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (photo == null) return bytes;
        try (java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            return photo.compress(android.graphics.Bitmap.CompressFormat.JPEG, 91, output) ? output.toByteArray() : bytes;
        } catch (IOException unavailable) { return bytes; }
        finally { photo.recycle(); }
    }

    private static boolean validImage(byte[] bytes) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 2048 || bounds.outHeight > 2048) {
            return false;
        }
        BitmapFactory.Options sample = new BitmapFactory.Options();
        sample.inSampleSize = Math.max(1, Integer.highestOneBit(Math.max(bounds.outWidth, bounds.outHeight) / 256));
        android.graphics.Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, sample);
        if (decoded == null) return false;
        decoded.recycle();
        return true;
    }

    private synchronized boolean writeImage(String key, byte[] bytes) throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (!images.isDirectory() && !images.mkdirs() && !images.isDirectory()) throw new IOException(UiStrings.t("无法创建元数据图片缓存"));
        writeImageFile(new File(images, key + ".img"), bytes);
        return true;
    }

    private static void writeImageFile(File target, byte[] bytes) throws IOException {
        AtomicFile image = new AtomicFile(target);
        FileOutputStream stream = null;
        try {
            stream = image.startWrite();
            stream.write(bytes);
            image.finishWrite(stream);
        } catch (IOException error) {
            if (stream != null) image.failWrite(stream);
            throw error;
        }
    }

    private static boolean isAutomaticCover(String key) {
        return key.startsWith("cover-album-") || key.startsWith("cover-single-") || key.startsWith("cover-publisher-");
    }

    private Uri cachedCover(String key, JSONObject data) {
        if (data.optString("source").isEmpty() || !data.optBoolean("hasImage", true)) return null;
        File image = new File(downloadedCovers, key + ".img");
        return validImageFile(image) ? Uri.fromFile(image) : cachedImage(key, data);
    }

    private void migrateCover(String key) throws Exception {
        if (automaticCovers.contains(key)) return;
        JSONObject legacy = read(key);
        Uri old = cachedImage(key, legacy);
        if (old == null) return;
        if (!downloadedCovers.isDirectory() && !downloadedCovers.mkdirs() && !downloadedCovers.isDirectory()) return;
        writeImageFile(new File(downloadedCovers, key + ".img"), imageBytes(old));
        store(key, legacy);
    }

    private Uri cachedImage(String key, JSONObject data) {
        File image = new File(images, key + ".img");
        return !data.optString("source").isEmpty() && data.optBoolean("hasImage", true)
                && validImageFile(image) ? Uri.fromFile(image) : null;
    }

    private record ImageStamp(long length, long changed, boolean valid) {}
    private final android.util.LruCache<String, ImageStamp> imageStamps = new android.util.LruCache<>(512);

    private boolean validImageFile(File file) {
        long length = file.length();
        if (!file.isFile() || length <= 0 || length > MAX_CHOSEN_IMAGE) return false;
        long modified = file.lastModified();
        String path = file.getAbsolutePath();
        ImageStamp stamp = imageStamps.get(path);
        if (stamp != null && stamp.length == length && stamp.changed == modified) return stamp.valid;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        boolean valid = bounds.outWidth > 0 && bounds.outHeight > 0
                && bounds.outWidth <= 2048 && bounds.outHeight <= 2048;
        if (valid) {
            bounds.inJustDecodeBounds = false;
            bounds.inSampleSize = Math.max(1, Integer.highestOneBit(Math.max(bounds.outWidth, bounds.outHeight) / 256));
            android.graphics.Bitmap pixels = BitmapFactory.decodeFile(path, bounds);
            valid = pixels != null;
            if (pixels != null) pixels.recycle();
        }
        imageStamps.put(path, new ImageStamp(length, modified, valid));
        return valid;
    }

    private JSONObject read(String key) {
        String picked = isAutomaticCover(key) ? automaticCovers.getString(key, null) : null;
        try { return new JSONObject(picked == null ? cache.getString(key, "{}") : picked); }
        catch (org.json.JSONException error) { return new JSONObject(); }
    }

    private static boolean fresh(JSONObject value) {
        long age = System.currentTimeMillis() - value.optLong("cached", 0);
        return age >= 0 && age < (value.optString("source").isEmpty() ? MISS : WEEK);
    }

    private void save(String key, MetadataProvider.Hit hit) throws Exception {
        save(key, hit, true);
    }

    private void save(String key, MetadataProvider.Hit hit, boolean hasImage) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        JSONObject data = new JSONObject().put("cached", System.currentTimeMillis());
        if (hit != null) data.put("source", hit.source).put("text", hit.text).put("url", hit.url)
                .put("hasImage", hasImage).put("instrumental", hit.instrumental);
        if (key.startsWith("artist-")) data.put("artistSearch", 2);
        if (key.startsWith("lyric-")) data.put("lyricSearch", 3);
        store(key, data);
    }

    private synchronized void store(String key, JSONObject data) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (isAutomaticCover(key)) {
            storeAutomaticCover(key, data);
            return;
        }
        SharedPreferences.Editor editor = cache.edit().putString(key, data.toString());
        Map<String, ?> rows = cache.getAll();
        int excess = rows.size() + (rows.containsKey(key) ? 0 : 1) - RECORD_LIMIT;
        if (excess > 0) {
            ArrayList<Map.Entry<String, ?>> ordered = new ArrayList<>(rows.entrySet());
            ordered.removeIf(row -> row.getKey().equals(key));
            ordered.sort(Comparator.comparingLong(row -> cachedAt(row.getValue())));
            for (int i = 0; i < Math.min(excess, ordered.size()); i++) {
                String expired = ordered.get(i).getKey();
                editor.remove(expired);
                if (expired.matches("(cover(?:-album|-single|-option|-publisher)?|artist|artist-track)-[a-f0-9]{64}"))
                    new AtomicFile(new File(images, expired + ".img")).delete();
            }
        }
        editor.apply();
    }

    private void storeAutomaticCover(String key, JSONObject data) {
        SharedPreferences.Editor editor = automaticCovers.edit().putString(key, data.toString());
        Map<String, ?> records = automaticCovers.getAll();
        int count = records.size() + (records.containsKey(key) ? 0 : 1);
        File[] files = downloadedCovers.listFiles((directory, name) -> name.endsWith(".img"));
        long bytes = 0;
        if (files != null) for (File file : files) bytes += file.length();
        if (count > COVER_RECORD_LIMIT || bytes > COVER_STORAGE_LIMIT) {
            ArrayList<Map.Entry<String, ?>> oldest = new ArrayList<>(records.entrySet());
            oldest.sort(Comparator.comparingLong(row -> cachedAt(row.getValue())));
            for (Map.Entry<String, ?> row : oldest) {
                if (count <= COVER_RECORD_LIMIT && bytes <= COVER_STORAGE_LIMIT) break;
                if (row.getKey().equals(key)) continue;
                File expired = new File(downloadedCovers, row.getKey() + ".img");
                bytes -= expired.length();
                new AtomicFile(expired).delete();
                editor.remove(row.getKey());
                count--;
            }
        }
        if (editor.commit() && cache.contains(key)) {
            cache.edit().remove(key).apply();
        }
    }

    private static long cachedAt(Object data) {
        if (!(data instanceof String)) return 0;
        try { return new JSONObject((String) data).optLong("cached"); }
        catch (org.json.JSONException malformed) { return 0; }
    }

    private static String coverKey(MusicLibrary.Track track) {
        MetadataProvider.Hit publisher = publisherCover(track);
        if (publisher != null) return key("cover-publisher", publisher.url);
        String credit = track.albumArtist.isEmpty() && !track.compilation && !track.isCueTrack()
                ? MetadataProvider.normalize(track.artist) : "";
        return key("cover-album", discIdentity(track) + '\u0000' + credit);
    }

    private static String choiceScope(MusicLibrary.Track track) {
        return key("selection", track.id, track.title, track.displayArtist(), track.displayAlbum(),
                String.valueOf(track.durationMs), String.valueOf(track.cueStart75), String.valueOf(track.cueEnd75));
    }

    private static String singleCoverKey(MusicLibrary.Track track) { return key("cover-single", choiceScope(track)); }
    private static String chosenCoverKey(MusicLibrary.Track track, boolean album) {
        return album ? key("chosen-cover-album", track.albumKey()) : key("chosen-cover-track", track.id);
    }
    private static String legacyChosenCoverKey(MusicLibrary.Track track) { return "cover-" + choiceScope(track); }
    private static String chosenLyricKey(MusicLibrary.Track track) { return "lyrics-" + choiceScope(track); }
    private static String lyricKey(MusicLibrary.Track track) {
        return key("lyric", track.id, track.title, track.displayArtist(), track.displayAlbum(), String.valueOf(track.durationMs));
    }
    private static String artistKey(String name) { return key("artist", MetadataProvider.normalize(name)); }
    private static String artistKey(String name, MusicLibrary.Track current) {
        return portraitAnchor(current, name) ? key("artist-track", MetadataProvider.normalize(name), MetadataProvider.normalize(current.title)) : artistKey(name);
    }

    private static String key(String type, String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                byte[] field = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
                digest.update(Integer.toString(field.length).getBytes(StandardCharsets.US_ASCII));
                digest.update((byte) ':');
                digest.update(field);
            }
            return type + "-" + hex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String hex(byte[] hash) {
        StringBuilder result = new StringBuilder(hash.length * 2);
        for (byte value : hash)
            result.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
        return result.toString();
    }
}
