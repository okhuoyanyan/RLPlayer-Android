package org.rlplayer.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.AtomicFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

final class MetadataLocalLyrics {
    static final String BOUND = "本地歌词", SIDECAR = "同目录歌词";
    private static final int MAX_BYTES = 1024 * 1024;

    static AtomicFile boundFile(Context context, MusicLibrary.Track track) {
        File dir = new File(context.getFilesDir(), "local-lyrics");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(track.id.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder(64);
            for (byte item : digest) name.append(String.format(Locale.ROOT, "%02x", item & 255));
            return new AtomicFile(new File(dir, name + ".lrc"));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static MetadataProvider.Hit read(Context context, MusicLibrary.Track track) throws InterruptedException {
        MetadataProvider.Hit bound = readBound(context, track);
        return bound == null ? readSidecar(context, track) : bound;
    }

    static MetadataProvider.Hit readBound(Context context, MusicLibrary.Track track) throws InterruptedException {
        AtomicFile bound = boundFile(context, track);
        if (bound.getBaseFile().isFile() || new File(bound.getBaseFile().getPath() + ".bak").isFile()) {
            try (InputStream input = bound.openRead()) {
                String raw = text(input);
                if (!raw.isEmpty()) return new MetadataProvider.Hit(BOUND, raw, "", "");
            } catch (IOException | SecurityException unavailable) { /* Other local sources can still be read. */ }
        }
        return null;
    }

    static MetadataProvider.Hit readSidecar(Context context, MusicLibrary.Track track) throws InterruptedException {
        checkCanceled();
        try {
            Uri sibling = sibling(context, track);
            if (sibling != null) try (InputStream input = context.getContentResolver().openInputStream(sibling)) {
                String raw = text(input);
                if (!raw.isEmpty()) return new MetadataProvider.Hit(SIDECAR, raw, "", "");
            }
        } catch (IOException | RuntimeException unavailable) { /* Scope stays inside the persisted SAF read grant. */ }
        return null;
    }

    static String text(InputStream input) throws IOException, InterruptedException {
        if (input == null) return "";
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        for (int n; (n = input.read(chunk)) != -1;) {
            checkCanceled();
            if (data.size() + n > MAX_BYTES) return "";
            data.write(chunk, 0, n);
        }
        String value = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data.toByteArray())).toString();
        return value.indexOf(0) >= 0 || LocalLyrics.parse(value).lines.isEmpty() ? "" : value;
    }

    private static Uri sibling(Context context, MusicLibrary.Track track) throws InterruptedException {
        Uri media = track.uri;
        boolean network = NetworkMusicSource.owns(context, media);
        if (!network && !DocumentsContract.isDocumentUri(context, media)) return null;
        String doc = DocumentsContract.getDocumentId(media);
        int slash = doc.lastIndexOf('/');
        int colon = doc.indexOf(':');
        String pathParent = slash >= 0 ? doc.substring(0, slash) : colon >= 0 ? doc.substring(0, colon + 1) : "";
        ContentResolver resolver = context.getContentResolver();
        Uri grant = network ? NetworkMusicSource.tree(context, NetworkMusicSource.location(media).id()) : null;
        String parent = network ? pathParent : null;
        if (!network) for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            Uri tree = permission.getUri();
            if (!permission.isReadPermission() || !media.getAuthority().equals(tree.getAuthority())
                    || !DocumentsContract.isTreeUri(tree)) continue;
            String root = DocumentsContract.getTreeDocumentId(tree);
            String resolved = null;
            if ("com.android.externalstorage.documents".equals(tree.getAuthority()) && !pathParent.isEmpty()
                    && (pathParent.equals(root) || pathParent.startsWith(root.endsWith(":") ? root : root + "/"))) {
                resolved = pathParent;
            } else if (DocumentsContract.isTreeUri(media) && root.equals(DocumentsContract.getTreeDocumentId(media))) {
                // Opaque IDs are never parsed as paths. Ask the granting
                // provider, which may choose not to expose a document path.
                try {
                    DocumentsContract.Path found = DocumentsContract.findDocumentPath(resolver, media);
                    java.util.List<String> ids = found == null ? java.util.Collections.emptyList() : found.getPath();
                    if (ids.size() >= 2 && root.equals(ids.get(0)) && doc.equals(ids.get(ids.size() - 1))) resolved = ids.get(ids.size() - 2);
                } catch (IOException | RuntimeException unsupported) { /* Manual binding remains available. */ }
            }
            if (resolved != null) {
                grant = tree;
                parent = resolved;
                break;
            }
        }
        if (grant == null) return null;
        final String label = MetadataProvider.normalize(track.title);
        final String file = track.isCueTrack() ? label : stem(track.sourceName);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(grant, parent);
        String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME};
        String chosen = null;
        int priority = 0;
        boolean tie = false;
        boolean containsTrack = false;
        try (Cursor rows = resolver.query(children, columns, null, null, null)) {
            for (int i = 0; rows != null && i < 4096 && rows.moveToNext(); i++) {
                checkCanceled();
                String id = rows.getString(0), display = rows.getString(1);
                if (id == null || display == null) continue;
                if (doc.equals(id)) containsTrack = true;
                int rank = rank(file, label, display);
                if (rank > priority) { chosen = id; priority = rank; tie = false; }
                else if (rank > 0 && rank == priority && !id.equals(chosen)) tie = true;
            }
        }
        return !containsTrack || chosen == null || tie ? null : DocumentsContract.buildDocumentUriUsingTree(grant, chosen);
    }

    static int rank(String filenameStem, String songTitle, String candidate) {
        String name = MetadataProvider.normalize(candidate);
        int point = name.lastIndexOf('.');
        if (point <= 0) return 0;
        String extension = name.substring(point), sibling = name.substring(0, point).trim();
        int type = extension.equals(".lrc") ? 2 : extension.equals(".txt") ? 1 : 0;
        if (type == 0) return 0;
        if (sibling.equals(filenameStem)) return 4 + type;
        return sibling.equals(songTitle) ? 2 + type : 0;
    }

    static String stem(String name) {
        String result = MetadataProvider.normalize(name);
        int dot = result.lastIndexOf('.');
        return dot < 0 ? result : result.substring(0, dot).trim();
    }

    private static void checkCanceled() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
}
