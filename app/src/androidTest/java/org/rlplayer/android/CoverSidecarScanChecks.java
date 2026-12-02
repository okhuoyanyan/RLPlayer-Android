package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteOpenHelper;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class CoverSidecarScanChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        Uri tree = FixtureDocuments.sidecarTree();
        String database = "cover-sidecar-" + UUID.randomUUID() + ".db";
        MusicLibrary scan = null, reopened = null;
        try {
            grant(test, false, false);
            await(() -> context.checkUriPermission(tree, android.os.Process.myPid(), android.os.Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED,
                    "isolated tree read grant");
            scan = new MusicLibrary(context, database);
            require(scan.tracks().isEmpty(), "dedicated fixture database starts empty");
            scan.importDirectory(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            MusicLibrary running = scan;
            await(() -> !running.scanState().running, "real SAF scan completes");
            List<MusicLibrary.Track> initial = scan.tracks();
            require(initial.size() == 3, "only three silent audio fixtures are imported. " + scan.scanState().message);
            MusicLibrary.Track embedded = null, manual = null;
            for (MusicLibrary.Track track : initial) {
                String doc = DocumentsContract.getDocumentId(track.uri);
                if (doc.endsWith("/embedded/silent.wav")) {
                    require(track.artwork != null && !track.artwork.getLastPathSegment().endsWith("-sidecar.jpg"),
                            "embedded case starts with its own artwork");
                    embedded = track;
                } else {
                    require(track.artwork == null, "first scan indexes the silent file before its image exists");
                    if (doc.endsWith("/cover-named/silent.wav")) manual = track;
                }
            }
            require(embedded != null && manual != null, "fixture rows by source");
            scan.setFavorite(manual.id, true);
            MetadataRepository metadata = new MetadataRepository(context, new MetadataProvider((url, maximum) -> {
                throw new AssertionError("reading imported local covers must not use the network");
            }), database);
            MusicLibrary.Track selected = manual;
            Uri originalEmbedded = embedded.artwork;
            save(done -> metadata.importCover(selected, false, originalEmbedded, done));

            grant(test, true, false);
            scan.rescan();
            await(() -> !running.scanState().running, "rescan unchanged audio after sidecar images appear");
            close(scan);
            scan = null;

            reopened = new MusicLibrary(context, database);
            require(reopened.tracks().size() == 3 && reopened.isFavorite(selected.id),
                    "rescan preserves original IDs and the saved favorite");
            MusicLibrary.Track reopenedManual = reopened.trackById(selected.id);
            require(reopenedManual != null && reopenedManual.artwork != null
                            && "已选封面".equals(metadata.cachedTrack(reopenedManual).coverSource),
                    "rescan writes a fallback without overriding a manual selection");
            save(done -> metadata.changeCover(reopenedManual, false, null, done));
            JSONArray result = new JSONArray();
            for (MusicLibrary.Track track : reopened.tracks()) {
                require(track.artwork != null, "artwork persisted after database reopen");
                String doc = DocumentsContract.getDocumentId(track.uri);
                if (doc.endsWith("/embedded/silent.wav")) {
                    require(originalEmbedded.equals(track.artwork)
                                    && "内嵌封面".equals(metadata.cachedTrack(track).coverSource),
                            "late sidecar never replaces embedded artwork");
                    continue;
                }
                require(doc.endsWith("/cover-named/silent.wav") || doc.endsWith("/folder-named/silent.wav"),
                        "indexed track came from the isolated read-only fixture");
                boolean isCover = doc.endsWith("/cover-named/silent.wav");
                MetadataRepository.TrackResult cover = metadata.cachedTrack(track);
                require(track.artwork.equals(cover.cover) && "同目录封面".equals(cover.coverSource),
                        "reopened cover must retain the same-folder provenance");
                Bitmap bitmap = CoverBitmap.read(context.getContentResolver(), cover.cover, 640);
                require(bitmap != null, "local artwork must decode");
                try {
                    int pixel = bitmap.getPixel(32, 24);
                    require(bitmap.getWidth() == 64 && bitmap.getHeight() == 48
                                    && (isCover ? android.graphics.Color.red(pixel) > 170 && android.graphics.Color.blue(pixel) < 65
                                    : android.graphics.Color.blue(pixel) > 170 && android.graphics.Color.red(pixel) < 65),
                            "decoded pixels identify the image in this track's own folder");
                    result.put(new JSONObject().put("image", isCover ? "cover.jpg" : "folder.jpg")
                            .put("width", bitmap.getWidth()).put("height", bitmap.getHeight())
                            .put("source", cover.coverSource).put("reopened", true).put("addedOnRescan", true));
                } finally { bitmap.recycle(); }
            }
            require(result.length() == 2, "both recognized filenames produce their own cover");
            return "COVER_SIDECAR_SCAN_PASS " + result;
        } finally {
            try {
                if (scan != null) close(scan);
                if (reopened != null) close(reopened);
                context.deleteDatabase(database);
                for (String suffix : List.of("-art", "-choices")) {
                    File folder = new File(context.getFilesDir(), database + suffix);
                    File[] images = folder.listFiles();
                    if (images != null) for (File image : images) Files.deleteIfExists(image.toPath());
                    Files.deleteIfExists(folder.toPath());
                }
                for (String suffix : List.of("", "-covers", "-choices")) context.deleteSharedPreferences(database + suffix);
            } finally {
                try {
                    context.getContentResolver().releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException unavailable) {
                    // The fixture scan may have failed before taking the grant.
                }
                grant(test, false, true);
            }
        }
    }

    private static void close(MusicLibrary library) throws Exception {
        java.lang.reflect.Field worker = MusicLibrary.class.getDeclaredField("worker");
        worker.setAccessible(true);
        ExecutorService executor = (ExecutorService) worker.get(library);
        executor.shutdownNow();
        require(executor.awaitTermination(5, TimeUnit.SECONDS), "isolated scanner stops");
        java.lang.reflect.Field store = MusicLibrary.class.getDeclaredField("store");
        store.setAccessible(true);
        ((SQLiteOpenHelper) store.get(library)).close();
    }

    private static void save(java.util.function.Function<java.util.function.Consumer<String>, MetadataRepository.Request> operation)
            throws InterruptedException {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> error = new java.util.concurrent.atomic.AtomicReference<>();
        MetadataRepository.Request request = operation.apply(result -> { error.set(result); done.countDown(); });
        if (!done.await(8, TimeUnit.SECONDS)) {
            request.cancel();
            throw new AssertionError("manual cover operation timed out");
        }
        require(error.get().isEmpty(), "manual cover: " + error.get());
    }

    private static void grant(Instrumentation test, boolean images, boolean cleanup) throws Exception {
        String command = "am start -W -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity"
                + " --ez cover_sidecar_only true --ez cover_sidecar_images " + images + " --ez cover_sidecar_cleanup " + cleanup;
        try (InputStream output = new ParcelFileDescriptor.AutoCloseInputStream(test.getUiAutomation().executeShellCommand(command))) {
            output.readAllBytes();
        }
    }

    private static void await(BooleanSupplier condition, String label) {
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25);
        require(condition.getAsBoolean(), label);
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
