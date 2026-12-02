package org.rlplayer.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

/** Read the same tracks, selected artwork and credits that the real library presents. */
final class RealLibraryAudit {
    private final Context context;
    private final MusicLibrary library;
    private final MetadataRepository metadata;

    private RealLibraryAudit(Context context) {
        this.context = context;
        library = MusicLibrary.get(context);
        metadata = MetadataRepository.get(context);
    }

    static String run(Context context, Bundle options) throws Exception {
        return new RealLibraryAudit(context).inspect(options);
    }

    private String inspect(Bundle options) throws Exception {
        if ("1".equals(options.getString("portrait_audit"))) return inspectMissingPortraits(options);
        if ("1".equals(options.getString("file_tags"))) {
            JSONArray facts=new JSONArray();
            for (MusicLibrary.Track track : library.tracks()) {
                MetadataProvider.EditionFacts tags=await(cb -> metadata.lookupEditionTags(track,cb));
                JSONObject item=new JSONObject().put("file",track.sourceName);
                if(tags!=null) item.put("year",tags.year()).put("genre",tags.genre()).put("label",tags.label());
                facts.put(item);
            }
            try (FileOutputStream out=new FileOutputStream(new File(context.getCacheDir(),"real-file-tags.json"))) {
                out.write(facts.toString().getBytes(StandardCharsets.UTF_8));
            }
            return "File tags inspected for " + facts.length() + " real tracks";
        }
        if ("1".equals(options.getString("rescan"))) {
            library.rescan();
            long deadline = SystemClock.elapsedRealtime() + 120_000;
            while (library.scanState().running && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(150);
            if (library.scanState().running) throw new AssertionError("Library rescan still running");
        }
        boolean fetch = "1".equals(options.getString("fetch"));
        List<MusicLibrary.Track> tracks = library.tracks();
        JSONArray songs = new JSONArray(), artists = new JSONArray();
        JSONObject result = new JSONObject().put("songs", songs).put("artists", artists)
                .put("scan", library.scanState().message).put("fetch", fetch);
        Map<String,MusicLibrary.Track> credits = new LinkedHashMap<>();
        for (MusicLibrary.Track track : tracks) {
            MetadataRepository.TrackResult hit = metadata.cachedTrack(track);
            boolean timedOut = false;
            if (fetch) {
                try { hit = await(cb -> metadata.lookupTrack(track, true, true, false, cb)); }
                catch (TimeoutException timeout) { timedOut = true; hit = metadata.cachedTrack(track); }
            }
            String coverSource = hit.coverSource;
            if (coverSource.isEmpty() && hit.cover != null) coverSource = "曲库已有封面";
            JSONObject song = new JSONObject().put("id",track.id).put("filename",track.sourceName)
                    .put("title",track.title).put("artist",track.displayArtist()).put("album",track.displayAlbum())
                    .put("rawArtist",track.artist).put("rawAlbum",track.album).put("albumKey",track.albumKey())
                    .put("duration",track.durationMs).put("rate", track.sampleRate)
                    .put("cover", image(hit.cover)).put("coverSource",coverSource)
                    .put("albumCover",image(metadata.albumCover(library.albumTracks(track))))
                    .put("coverStatus", hit.coverStatus).put("lyricsSource",hit.lyricsSource)
                    .put("lyricsLines",hit.lyrics==null ? 0 : hit.lyrics.lines.size())
                    .put("lyricsTimed",hit.lyrics!=null && hit.lyrics.timed)
                    .put("timedOut",timedOut).put("message",hit.message);
            song.put("thumbnail",thumbnail(hit.cover,"track-" + track.id));
            songs.put(song);
            for (String artist : ArtistPortraits.credits(track.displayArtist())) credits.putIfAbsent(artist,track);
            write(result);
        }
        for (Map.Entry<String,MusicLibrary.Track> credit : credits.entrySet()) {
            String artist = credit.getKey();
            MetadataRepository.ArtistResult hit = metadata.cachedArtist(artist,credit.getValue());
            boolean timedOut = false;
            if (fetch) {
                boolean refresh = "1".equals(options.getString("refresh_artists"));
                try { hit = await(cb -> metadata.lookupArtist(artist,refresh,credit.getValue(),cb)); }
                catch (TimeoutException timeout) { timedOut = true; hit = metadata.cachedArtist(artist,credit.getValue()); }
            }
            artists.put(new JSONObject().put("artist",artist).put("sourceTrack",credit.getValue().title)
                    .put("image",image(hit.image)).put("thumbnail",thumbnail(hit.image,"artist-" + artists.length())).put("descriptionChars",hit.description.length())
                    .put("source",hit.source).put("portraitSource",hit.portraitSource).put("portraitUrl",hit.portraitUrl).put("message",hit.message).put("timedOut",timedOut));
            write(result);
        }
        if ("1".equals(options.getString("editions"))) {
            for (int i=0;i<tracks.size();i++) {
                MusicLibrary.Track track=tracks.get(i);
                JSONObject song=songs.getJSONObject(i);
                MetadataProvider.EditionFacts tags;
                try { tags=await(cb -> metadata.lookupEditionTags(track,cb)); }
                catch (TimeoutException timeout) { tags=null; }
                if (tags!=null && tags.available()) song.put("fileTags",new JSONObject().put("year",tags.year()).put("genre",tags.genre()));
                for (boolean album : new boolean[]{false,true}) {
                    MetadataProvider.EditionFacts facts;
                    try { facts=await(cb -> metadata.lookupEdition(track,album,cb)); }
                    catch (TimeoutException timeout) { facts=metadata.cachedEdition(track,album); }
                    if (facts!=null && facts.available()) {
                        song.put(album ? "albumEdition":"songEdition",new JSONObject().put("year",facts.year())
                                .put("genre",facts.genre()).put("label",facts.label())
                                .put("source",facts.source()).put("url",facts.url()));
                    }
                }
                write(result);
            }
        }
        write(result);
        return "Library inspected: " + songs.length() + " tracks, " + artists.length() + " artist credits";
    }

    private String inspectMissingPortraits(Bundle options) throws Exception {
        String target = options.getString("artist", "").trim();
        Map<String, MusicLibrary.Track> credits = new LinkedHashMap<>();
        for (MusicLibrary.Track track : library.tracks()) {
            for (String artist : ArtistPortraits.credits(track.displayArtist())) {
                if (target.isEmpty() || MetadataProvider.same(target, artist)) credits.putIfAbsent(artist, track);
            }
        }
        JSONArray result = new JSONArray();
        for (Map.Entry<String, MusicLibrary.Track> credit : credits.entrySet()) {
            String artist = credit.getKey();
            MusicLibrary.Track track = credit.getValue();
            MetadataRepository.ArtistResult profile = metadata.cachedArtist(artist, track);
            boolean cached = image(profile.image);
            if (cached && target.isEmpty()) continue;
            String status = cached ? "ALREADY_CACHED" : "NO_VERIFIED_PORTRAIT";
            if (!cached) {
                try { profile = await(cb -> metadata.lookupArtist(artist, true, track, cb)); }
                catch (TimeoutException timeout) { status = "TIMEOUT"; }
            }
            JSONObject row = new JSONObject().put("artist", artist).put("track", track.title)
                    .put("lookupRequested", !cached).put("biographySource", profile.source)
                    .put("portraitSource", profile.portraitSource).put("portraitUrl", profile.portraitUrl)
                    .put("diagnostic", profile.message);
            if (profile.image != null) {
                Bitmap picture = CoverBitmap.read(context.getContentResolver(), profile.image, 2048);
                if (picture != null) {
                    try {
                        row.put("width", picture.getWidth()).put("height", picture.getHeight());
                        status = cached ? "ALREADY_CACHED" : "DECODED";
                    } finally { picture.recycle(); }
                } else if (!"TIMEOUT".equals(status)) status = "IMAGE_NOT_DECODABLE";
            }
            result.put(row.put("result", status));
        }
        return "ARTIST_PORTRAIT_AUDIT " + new JSONObject().put("requestedArtist", target)
                .put("matchingCredits", credits.size()).put("artists", result);
    }

    private <T> T await(Function<Consumer<T>,MetadataRepository.Request> lookup) throws Exception {
        CompletableFuture<T> future = new CompletableFuture<>();
        MetadataRepository.Request request = lookup.apply(future::complete);
        try { return future.get(40,TimeUnit.SECONDS); }
        catch (TimeoutException timedOut) { request.cancel(); throw timedOut; }
    }

    private boolean image(Uri uri) {
        if (uri == null) return false;
        Bitmap bitmap = CoverBitmap.read(context.getContentResolver(),uri,128);
        if (bitmap == null) return false;
        bitmap.recycle();
        return true;
    }

    private String thumbnail(Uri uri,String name) throws Exception {
        if (uri == null) return "";
        Bitmap bitmap = CoverBitmap.read(context.getContentResolver(),uri,144);
        if (bitmap == null) return "";
        File dir = new File(context.getCacheDir(),"real-library-thumbs");
        if (!dir.isDirectory() && !dir.mkdir() && !dir.isDirectory()) throw new java.io.IOException("Artwork folder");
        File file = new File(dir,name + ".jpg");
        try (FileOutputStream out = new FileOutputStream(file)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG,85,out)) throw new java.io.IOException("Artwork encoding");
        } finally { bitmap.recycle(); }
        return file.getName();
    }

    private void write(JSONObject result) throws Exception {
        AtomicFile audit = new AtomicFile(new File(context.getCacheDir(),"real-library-audit.json"));
        FileOutputStream out = audit.startWrite();
        try {
            out.write(result.toString().getBytes(StandardCharsets.UTF_8));
            audit.finishWrite(out);
        } catch (Exception error) { audit.failWrite(out); throw error; }
    }
}
