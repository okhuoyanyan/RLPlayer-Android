package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class MetadataCoverChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        AtomicInteger calls = new AtomicInteger(), imageFailures = new AtomicInteger();
        AtomicInteger publisherLyrics = new AtomicInteger();
        String storage = "metadata-cover-check-" + UUID.randomUUID();
        byte[] jpeg = jpeg();
        MetadataProvider mock = new MetadataProvider((url, maximum) -> {
            calls.incrementAndGet();
            if (url.contains("country=US")) return apple("https://is1-ssl.mzstatic.com/unusable.jpg");
            if (url.contains("country=TW")) return apple("https://is1-ssl.mzstatic.com/valid.jpg");
            if (url.endsWith("/unusable.jpg")) { imageFailures.incrementAndGet(); return bytes("not an image"); }
            if (url.endsWith("/valid.jpg")) return jpeg;
            if (url.equals("https://www.team-e.co.jp/team-e/wp-content/uploads/2016/07/KDSD-00747-748.jpg")) return jpeg;
            if (url.contains("lrclib.net/api/get")) {
                if (url.contains("artist_name=Duca") && url.contains("album_name=Duca+LiveAlive+ever+after"))
                    publisherLyrics.incrementAndGet();
                return bytes(new JSONObject().put("trackName", "たいせつなきみのために、ぼくにできるいちばんのこと")
                        .put("artistName", "Duca").put("albumName", "Duca LiveAlive ever after")
                        .put("duration", 476).put("syncedLyrics", "[00:01.00]studio mismatch"));
            }
            if (url.contains("lrclib.net/api/search")) return bytes("[]");
            if (url.contains("/api/search/get?")) return bytes("{\"code\":200,\"result\":{\"songs\":[]}}");
            throw new IOException("mock unexpected: " + url);
        });
        try {
            MetadataRepository repo = new MetadataRepository(context, mock, storage);
            File absent = new File(context.getCacheDir(), storage + ".jpg");
            MusicLibrary.Track eagles = track(context, "Hotel California", "Eagles", "The Very Best of Eagles", Uri.fromFile(absent));
            require(repo.cover(eagles) == null && !repo.cachedTrack(eagles).coverSource.equals("内嵌封面"), "missing local artwork URI never hides the online path");
            require(MetadataRepository.canLookupCover(eagles), "full tags identify this record");
            MetadataRepository.TrackResult found = query(repo, eagles, false);
            require(found.cover != null && found.coverSource.equals("iTunes") && imageFailures.get() == 1, "invalid primary image fell back to verified second store");
            int fetched = calls.get();
            require(query(repo, eagles, false).cover.equals(found.cover) && calls.get() == fetched, "successful result is read offline");
            require(found.cover.getPath().startsWith(context.getFilesDir().getPath() + File.separator),
                    "downloaded cover is independent of the Android cache directory");
            MetadataRepository reopened = new MetadataRepository(context, mock, storage);
            require(found.cover.equals(reopened.cover(eagles)) && calls.get() == fetched,
                    "downloaded cover survives a repository restart without network");
            Files.delete(new File(found.cover.getPath()).toPath());
            require(repo.cover(eagles) == null, "a missing cached image is detected");
            CountDownLatch visible = new CountDownLatch(1);
            java.util.function.BiConsumer<String, Uri> listener = (albumKey, uri) -> {
                if (albumKey.equals(eagles.albumKey())) visible.countDown();
            };
            repo.addAlbumCoverListener(listener);
            try {
                repo.requestVisibleCover(eagles, false, null);
                require(visible.await(10, TimeUnit.SECONDS) && repo.cover(eagles) != null && calls.get() > fetched,
                        "browsing alone repairs a missing cached image");
            } finally { repo.removeAlbumCoverListener(listener); }
            coverScopes(context, mock, storage, repo, eagles, jpeg);

            MusicLibrary.Track weak = track(context, "Hotel California", "", "未知专辑", null);
            fetched = calls.get();
            require(!MetadataRepository.canLookupCover(weak) && !MetadataRepository.coverIdentityIssue(weak).isEmpty()
                    && query(repo, weak, true).coverStatus.contains("缺少专辑") && calls.get() == fetched, "missing identity is explained without sending a title-only query");
            MusicLibrary.Track impersonator = track(context, "Hotel California", "Other Artist", "The Very Best of Eagles", null);
            require(repo.cover(impersonator) == null, "same folder and album string cannot pick up another artist's cover");
            String liveTitle = "たいせつなきみのために、ぼくにできるいちばんのこと (Live)";
            MusicLibrary.Track duca = new MusicLibrary.Track("duca-live", weak.uri, liveTitle, "", "", 476453,
                    44100, 16, "audio/wav", null, "", 1, 0, false, 0, 0);
            MetadataRepository.TrackResult publisher = query(repo, duca, true);
            require(publisher.cover != null && publisher.coverSource.equals("TEAM Entertainment")
                    && MetadataRepository.canLookupCover(duca), "publisher verifies the incompletely tagged live track");
            require(duca.artist.isEmpty() && duca.album.isEmpty() && duca.displayArtist().equals("Duca")
                    && duca.displayAlbum().equals("Duca LiveAlive ever after") && duca.id.equals("duca-live"),
                    "Publisher identity supplements display while preserving original fields");
            MetadataProvider.EditionFacts edition = repo.cachedEdition(duca, false);
            require(edition != null && "2015".equals(edition.year()) && "TEAM Entertainment".equals(edition.label())
                    && edition.equals(repo.cachedEdition(duca, true)) && edition.url().endsWith("/kdsd-00747-00748/"),
                    "Publisher-verified missing album tags expose the same supported release facts offline for track and album");
            CountDownLatch lyricsDone = new CountDownLatch(1);
            AtomicReference<MetadataRepository.TrackResult> lyric = new AtomicReference<>();
            var lyricRequest = repo.lookupTrack(duca, false, true, true, value -> {
                lyric.set(value); lyricsDone.countDown();
            });
            if (!lyricsDone.await(10, TimeUnit.SECONDS)) { lyricRequest.cancel(); throw new AssertionError("Lyrics lookup timed out"); }
            require(publisherLyrics.get() == 1 && lyric.get().lyrics == null, "Publisher credit queries the live recording and rejects studio lyrics");
            require(MetadataProvider.publisherCover(liveTitle.replace(" (Live)", ""), "", "", "", 476453, 1, 0) == null
                    && MetadataProvider.publisherCover(liveTitle, "", "", "", 476453, 2, 0) == null
                    && MetadataProvider.publisherCover(liveTitle, "", "", "", 449000, 1, 0) == null
                    && MetadataProvider.publisherCover(liveTitle, "Other Artist", "", "", 476453, 1, 0) == null
                    && repo.cover(weak) == null, "publisher image does not leak to other recordings or unknown tracks");
        } finally { clean(context, storage); }

        String chinaStorage = storage + "-cn";
        AtomicInteger appleDown = new AtomicInteger();
        MetadataProvider regional = new MetadataProvider((url, maximum) -> {
            if (url.contains("itunes.apple.com")) { appleDown.incrementAndGet(); throw new IOException("HTTP 503"); }
            if (url.contains("/api/search/get?")) return bytes(new JSONObject().put("code", 200).put("result", new JSONObject().put("songs",
                    new JSONArray().put(netease("假版本")).put(netease("原名专辑")))));
            if (url.contains("p1.music.126.net")) return jpeg;
            throw new IOException(url);
        });
        try {
            MetadataRepository repo = new MetadataRepository(context, regional, chinaStorage);
            MetadataRepository.TrackResult found = query(repo, track(context, "测试歌", "真实艺人", "原名专辑", null), true);
            require(found.cover != null && found.coverSource.equals(MetadataChina.SOURCE) && appleDown.get() == 1,
                    "primary API failure proceeds to exact NetEase album and valid image");
            if (Build.VERSION.SDK_INT >= 29) {
                require(MetadataProvider.coverSame("简单爱", "簡單愛") && MetadataProvider.coverSame("周杰伦", "周杰倫")
                        && !MetadataProvider.coverSame("简单爱 现场", "簡單愛"), "Chinese script matching keeps release disambiguation");
            }
        } finally { clean(context, chinaStorage); }
        return "METADATA_COVER_PASS invalid image and HTTP fallbacks; missing file recovery, verified cache, missing identity, artist separation and Chinese tags";
    }

    private static void coverScopes(Context context, MetadataProvider mock, String storage, MetadataRepository repo,
                                    MusicLibrary.Track eagles, byte[] jpeg) throws Exception {
        File file = File.createTempFile("cover-choice-input-", ".jpg", context.getCacheDir());
        try {
            Files.write(file.toPath(), jpeg);
            Uri source = Uri.fromFile(file);
            Uri automatic = repo.cover(eagles);
            complete(done -> repo.importCover(eagles, true, source, done));
            Uri album = repo.albumCover(java.util.List.of(eagles));
            require(album != null && !album.equals(automatic) && album.equals(repo.cover(eagles)),
                    "album selection persists and a track with no own picture inherits it");
            MusicLibrary.Track owned = track(context, eagles.title, eagles.artist, eagles.album, source);
            require(source.equals(repo.cover(owned)), "album selection does not replace a song-owned local picture");
            complete(done -> repo.importCover(owned, false, source, done));
            MusicLibrary.Track renamed = new MusicLibrary.Track(owned.id, owned.uri, "Corrected title", owned.artist,
                    owned.album, owned.durationMs, owned.sampleRate, owned.bitsPerSample, owned.mimeType, null);
            MetadataRepository reopened = new MetadataRepository(context, mock, storage);
            require(reopened.cover(renamed) != null && reopened.cover(renamed).equals(album),
                    "track selection survives reopening and a metadata edit");
            complete(done -> reopened.changeCover(owned, false, null, done));
            require(source.equals(reopened.cover(owned)), "restoring this song uses its original picture");
            complete(done -> reopened.changeCover(eagles, true, null, done));
            require(automatic.equals(reopened.cover(eagles)), "restoring album uses the previously verified automatic picture");
        } finally { Files.deleteIfExists(file.toPath()); }
    }

    private static void complete(java.util.function.Function<java.util.function.Consumer<String>, MetadataRepository.Request> start)
            throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        MetadataRepository.Request request = start.apply(value -> { error.set(value); done.countDown(); });
        if (!done.await(8, TimeUnit.SECONDS)) { request.cancel(); throw new AssertionError("cover selection timed out"); }
        require(error.get().isEmpty(), error.get());
    }

    static String live(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        String storage = "metadata-cover-live-" + UUID.randomUUID();
        AtomicInteger calls = new AtomicInteger();
        MetadataRepository repo = new MetadataRepository(context, new MetadataProvider((url, maximum) -> {
            calls.incrementAndGet(); return MetadataProvider.fetch(url, maximum);
        }), storage);
        MusicLibrary.Track song = null;
        for (MusicLibrary.Track candidate : MusicLibrary.get(context).tracks()) {
            if (MetadataProvider.same(candidate.title, "Hotel California") && MetadataProvider.same(candidate.artist, "Eagles")
                    && MetadataProvider.same(candidate.album, "The Very Best of Eagles") && repo.cover(candidate) == null) {
                song = candidate; break;
            }
        }
        boolean library = song != null;
        if (!library) song = track(context, "Hotel California", "Eagles", "The Very Best of Eagles", null);
        try {
            MetadataRepository.TrackResult result = query(repo, song, true);
            int downloaded = calls.get();
            boolean cacheOnly = result.cover != null && query(repo, song, false).cover.equals(result.cover) && calls.get() == downloaded;
            boolean fromRemoteCache = result.cover != null && result.cover.getPath().contains(storage);
            Bitmap resolved = result.cover == null ? null : CoverBitmap.read(context.getContentResolver(), result.cover, 2048);
            require(resolved != null && fromRemoteCache && cacheOnly, "Eagles live cover result: image=" + (result.cover != null)
                    + " decoded=" + (resolved != null) + " offlineCache=" + cacheOnly + " status=" + result.coverStatus
                    + " requests=" + downloaded + "/" + calls.get());
            String dimensions = resolved.getWidth() + "x" + resolved.getHeight();
            resolved.recycle();
            return "METADATA_COVER_LIVE_PASS Eagles · Hotel California · The Very Best of Eagles source=" + result.coverSource
                    + " size=" + dimensions + " libraryTrack=" + library + " requests=" + downloaded + " offlineCache=" + cacheOnly;
        } finally { clean(context, storage); }
    }

    static String source(Instrumentation test, Bundle args) throws Exception {
        Context context = test.getTargetContext();
        String source = args.getString("cover_source", "itunes");
        String title = args.getString("cover_title", "");
        String artist = args.getString("cover_artist", "");
        String album = args.getString("cover_album", "");
        String albumArtist = args.getString("cover_album_artist", artist);
        JSONObject result = new JSONObject().put("requested", source).put("title", title)
                .put("artist", artist).put("album", album);
        JSONArray attempts = new JSONArray();
        result.put("attempts", attempts);
        if ("embedded".equals(source) || "sidecar".equals(source)) {
            localSource(context, args, source, title, artist, album, result);
            return "COVER_SOURCE_EVIDENCE " + result;
        }
        MetadataProvider provider = new MetadataProvider(MetadataProvider::fetch);
        MetadataProvider.CoverAccept decoder = hit -> {
            JSONObject row = new JSONObject().put("source", hit.source).put("sourceUrl", hit.url)
                    .put("cdn", Uri.parse(hit.image).getHost());
            attempts.put(row);
            try {
                byte[] bytes = provider.image(hit.image);
                if (bytes == null) {
                    row.put("result", "CDN_NO_IMAGE");
                    return false;
                }
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                row.put("width", bounds.outWidth).put("height", bounds.outHeight).put("bytes", bytes.length);
                byte[] fitted = CoverBitmap.fit(bytes);
                boolean decoded = fitted != null && decodeBoundsAndPixels(fitted);
                row.put("result", decoded ? "DECODED" : "DECODE_FAILED");
                return decoded;
            } catch (InterruptedException canceled) { throw canceled; }
            catch (Exception error) {
                row.put("result", "CDN_UNAVAILABLE").put("diagnostic", MainActivity.message(error));
                return false;
            }
        };
        try {
            MetadataProvider.Hit hit = null;
            if ("publisher".equals(source)) {
                hit = MetadataProvider.publisherCover(title, artist, album, albumArtist,
                        Long.parseLong(args.getString("cover_duration", "0")),
                        Integer.parseInt(args.getString("cover_track", "0")), Integer.parseInt(args.getString("cover_disc", "0")));
                if (hit != null && !decoder.accept(hit)) {
                    result.put("result", "MATCHED_NO_DECODABLE_IMAGE");
                    return "COVER_SOURCE_EVIDENCE " + result;
                }
            } else if ("caa_single".equals(source)) {
                long duration = Long.parseLong(args.getString("cover_duration", "0"));
                for (MetadataProvider.Hit candidate : provider.singleCovers(title, artist, album, duration)) {
                    if (decoder.accept(candidate)) { hit = candidate; break; }
                }
            } else hit = provider.coverFromProvider(source, title, artist, album, albumArtist, decoder);
            result.put("result", hit != null ? "DECODED" : attempts.length() > 0
                    ? "MATCHED_NO_DECODABLE_IMAGE" : "NO_VERIFIED_MATCH");
        } catch (MetadataProvider.CoverUnavailable unavailable) {
            result.put("result", unavailable.matched ? "MATCHED_NO_DECODABLE_IMAGE" : "SOURCE_UNAVAILABLE");
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception failure) {
            result.put("result", "SOURCE_UNAVAILABLE").put("diagnostic", MainActivity.message(failure));
        }
        return "COVER_SOURCE_EVIDENCE " + result;
    }

    private static void localSource(Context context, Bundle args, String source, String title, String artist,
                                    String album, JSONObject result) throws Exception {
        MusicLibrary.Track track = null;
        for (MusicLibrary.Track candidate : MusicLibrary.get(context).tracks()) {
            if (!MetadataProvider.same(title, candidate.title)
                    || !artist.isEmpty() && !MetadataProvider.same(artist, candidate.displayArtist())
                    || !album.isEmpty() && !MetadataProvider.same(album, candidate.displayAlbum())) continue;
            if (track != null) {
                result.put("result", "AMBIGUOUS_LOCAL_TRACK");
                return;
            }
            track = candidate;
        }
        if (track == null) {
            result.put("result", "NO_LOCAL_TRACK");
            return;
        }
        File image = File.createTempFile("cover-source-", ".jpg", context.getCacheDir());
        try {
            boolean found;
            if ("embedded".equals(source)) {
                AudioMetadata inspected = AudioMetadata.read(context, track.uri, track.sourceName, track.mimeType, image);
                found = !inspected.artwork.isEmpty();
            } else {
                String explicit = args.getString("cover_uri");
                Uri sibling = explicit == null ? sidecar(context, track) : Uri.parse(explicit);
                found = sibling != null && AudioMetadata.sidecarArtwork(context, sibling, image);
            }
            if (!found) {
                result.put("result", "NO_DECODABLE_LOCAL_IMAGE");
                return;
            }
            Bitmap bitmap = CoverBitmap.read(context.getContentResolver(), Uri.fromFile(image), 2048);
            if (bitmap == null) result.put("result", "DECODE_FAILED");
            else {
                result.put("result", "DECODED").put("width", bitmap.getWidth()).put("height", bitmap.getHeight())
                        .put("bytes", image.length());
                bitmap.recycle();
            }
        } finally {
            Files.deleteIfExists(image.toPath());
        }
    }

    private static Uri sidecar(Context context, MusicLibrary.Track track) {
        String base = track.sourceName.replaceFirst("\\.[^.]*$", "");
        java.util.List<String> names = java.util.List.of(base, "cover", "folder", "front");
        java.util.Map<String, Uri> found = new java.util.HashMap<>();
        try {
            if ("file".equals(track.uri.getScheme())) {
                File dir = new File(track.uri.getPath()).getParentFile();
                File[] rows = dir == null ? null : dir.listFiles();
                if (rows != null) for (File file : rows) if (file.isFile()) addSidecar(found, file.getName(), Uri.fromFile(file));
            } else if (DocumentsContract.isDocumentUri(context, track.uri) && DocumentsContract.isTreeUri(track.uri)) {
                String id = DocumentsContract.getDocumentId(track.uri);
                int last = id.lastIndexOf('/');
                String parent = last >= 0 ? id.substring(0, last) : DocumentsContract.getTreeDocumentId(track.uri);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(track.uri, parent);
                try (android.database.Cursor rows = context.getContentResolver().query(children, new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                        null, null, null)) {
                    while (rows != null && rows.moveToNext())
                        addSidecar(found, rows.getString(1), DocumentsContract.buildDocumentUriUsingTree(track.uri, rows.getString(0)));
                }
            }
        } catch (RuntimeException denied) { return null; }
        for (String name : names) {
            Uri match = found.get(name.toLowerCase(java.util.Locale.ROOT));
            if (match != null) return match;
        }
        return null;
    }

    private static void addSidecar(java.util.Map<String, Uri> found, String name, Uri uri) {
        if (name == null) return;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (lower.matches(".+\\.(jpe?g|png|webp)")) found.putIfAbsent(lower.substring(0, lower.lastIndexOf('.')), uri);
    }

    private static boolean decodeBoundsAndPixels(byte[] bytes) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 4;
        Bitmap result = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (result == null) return false;
        result.recycle();
        return true;
    }

    static String tf(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        String storage = "metadata-cover-tf-" + UUID.randomUUID();
        MetadataRepository repo = new MetadataRepository(context, new MetadataProvider(MetadataProvider::fetch), storage);
        Map<String, Uri> documents = new TreeMap<>();
        for (Uri uri : TfReadChecks.authorizedWaves(context)) documents.put(DocumentsContract.getDocumentId(uri), uri);
        if (documents.isEmpty()) return "METADATA_COVER_TF_SKIP 无已授权的 TF WAV";
        Map<String, MusicLibrary.Track> imported = new HashMap<>();
        for (MusicLibrary.Track track : MusicLibrary.get(context).tracks()) {
            if (DocumentsContract.isDocumentUri(context, track.uri)) {
                String document = DocumentsContract.getDocumentId(track.uri);
                Uri candidate = documents.get(document);
                if (candidate != null && candidate.getAuthority().equals(track.uri.getAuthority())) imported.put(document, track);
            }
        }
        File inspection = new File(context.getCacheDir(), storage + ".jpg");
        StringBuilder report = new StringBuilder();
        int embedded = 0, missing = 0, fetched = 0, readErrors = 0;
        try {
            for (Map.Entry<String, Uri> row : documents.entrySet()) {
                Uri uri = row.getValue();
                String filename = TfReadChecks.documentName(uri);
                MusicLibrary.Track track = imported.get(row.getKey());
                if (track != null && track.artwork != null && (track.artwork.getPath() != null)
                        && new File(track.artwork.getPath()).isFile() && new File(track.artwork.getPath()).length() > 0) {
                    embedded++;
                    continue;
                }
                try {
                    AudioMetadata inspected = AudioMetadata.read(context, uri, filename, "audio/wav", inspection);
                    if (!inspected.artwork.isEmpty()) {
                        embedded++;
                        continue;
                    }
                    if (!inspected.wavMetadataRead) {
                        readErrors++;
                        reportRow(test, report, filename + " | 无法完整读取 WAV 标签，无法确认是否无内嵌图");
                        continue;
                    }
                    missing++;
                    if (track == null) {
                        track = new MusicLibrary.Track("tf-cover-" + row.getKey(), uri, inspected.title, inspected.artist,
                                inspected.album, inspected.duration, inspected.sampleRate, inspected.bits, inspected.mime, null,
                                inspected.albumArtist, inspected.trackNumber, inspected.discNumber, inspected.compilation, 0, 0);
                    }
                    String identity = track.title + " | 艺人=" + track.artist + " | 专辑=" + track.album;
                    MetadataRepository.TrackResult found = query(repo, track, true, 42);
                    if (found == null) {
                        reportRow(test, report, identity + " | 超过 42 秒未返回");
                    } else if (found.cover == null) {
                        reportRow(test, report, identity + " | " + (found.coverStatus.isEmpty() ? found.message : found.coverStatus));
                    } else {
                        try (InputStream input = context.getContentResolver().openInputStream(found.cover)) {
                            Bitmap decoded = input == null ? null : BitmapFactory.decodeStream(input);
                            if (decoded == null) {
                                reportRow(test, report, identity + " | " + found.coverSource + " | 缓存图片无法解码");
                            } else {
                                fetched++;
                                try {
                                    reportRow(test, report, identity + " | 来源=" + found.coverSource + " | 实际解码="
                                            + decoded.getWidth() + "×" + decoded.getHeight());
                                } finally { decoded.recycle(); }
                            }
                        }
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                } catch (Exception failure) {
                    readErrors++;
                    reportRow(test, report, filename + " | 查询或解码时出错：" + failure.getClass().getSimpleName());
                } finally { Files.deleteIfExists(inspection.toPath()); }
            }
            return "METADATA_COVER_TF_SUMMARY authorizedWav=" + documents.size() + " embedded=" + embedded
                    + " missingEmbedded=" + missing + " decodedCovers=" + fetched + " errors=" + readErrors + report;
        } finally { clean(context, storage); }
    }

    private static void reportRow(Instrumentation test, StringBuilder report, String row) {
        String line = "\nMETADATA_COVER_TF " + row.replace('\r', ' ').replace('\n', ' ');
        report.append(line);
        Bundle update = new Bundle();
        update.putString("stream", line + "\n");
        test.sendStatus(0, update);
    }

    private static MetadataRepository.TrackResult query(MetadataRepository repo, MusicLibrary.Track track, boolean refresh) throws Exception {
        MetadataRepository.TrackResult response = query(repo, track, refresh, 75);
        if (response == null) throw new AssertionError("封面查询超时");
        return response;
    }

    private static MetadataRepository.TrackResult query(MetadataRepository repo, MusicLibrary.Track track, boolean refresh,
                                                        long timeoutSeconds) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<MetadataRepository.TrackResult> response = new AtomicReference<>();
        MetadataRepository.Request request = repo.lookupCover(track, refresh, value -> { response.set(value); done.countDown(); });
        if (!done.await(timeoutSeconds, TimeUnit.SECONDS)) { request.cancel(); return null; }
        return response.get();
    }

    private static MusicLibrary.Track track(Context context, String title, String artist, String album, Uri stale) {
        Uri local = Uri.fromFile(new File(context.getCacheDir(), "cover-regression.wav"));
        return new MusicLibrary.Track(UUID.randomUUID().toString(), local, title, artist, album, 392000, 44100, 16, "audio/wav", stale);
    }

    private static byte[] apple(String artwork) throws Exception {
        JSONObject correct = new JSONObject().put("collectionName", "The Very Best of Eagles").put("trackName", "Hotel California")
                .put("artistName", "Eagles").put("artworkUrl100", artwork);
        JSONObject wrong = new JSONObject(correct.toString()).put("collectionName", "Hotel California");
        return bytes(new JSONObject().put("results", new JSONArray().put(wrong).put(correct)));
    }

    private static JSONObject netease(String album) throws Exception {
        return new JSONObject().put("id", 1).put("name", "测试歌").put("artists", new JSONArray().put(new JSONObject().put("name", "真实艺人")))
                .put("album", new JSONObject().put("id", 12).put("name", album).put("picUrl", "https://p1.music.126.net/mock.jpg"));
    }

    private static byte[] jpeg() throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(14, 14, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xffbd8f55);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            require(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out), "JPEG fixture");
            return out.toByteArray();
        } finally { bitmap.recycle(); }
    }

    private static void clean(Context context, String storage) throws Exception {
        for (File folder : java.util.List.of(new File(context.getCacheDir(), storage),
                new File(context.getFilesDir(), storage + "-covers"), new File(context.getFilesDir(), storage + "-choices"))) {
            File[] images = folder.listFiles();
            if (images != null) for (File image : images) Files.deleteIfExists(image.toPath());
            Files.deleteIfExists(folder.toPath());
        }
        context.deleteSharedPreferences(storage);
        context.deleteSharedPreferences(storage + "-covers");
        context.deleteSharedPreferences(storage + "-choices");
    }

    private static byte[] bytes(Object value) { return value.toString().getBytes(StandardCharsets.UTF_8); }
    private static void require(boolean condition, String label) { if (!condition) throw new AssertionError(label); }
}
