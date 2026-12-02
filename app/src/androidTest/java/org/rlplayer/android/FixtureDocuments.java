package org.rlplayer.android;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

public final class FixtureDocuments extends DocumentsProvider {
    static final String AUTHORITY = BuildConfig.APPLICATION_ID + ".test.fixtures";
    static final String FIRST = "kernel-silent.mp3";
    static final String SECOND = "kernel-silent.m4a";
    static final String CAST_WAV = "cast-format-original.wav";
    static final String[] CAST_ORIGINAL_IDS = {
            "cast-raw-1", "cast-raw-2", "cast-raw-3", "cast-raw-4", "cast-raw-bad-video", "cast-raw-bad-id3",
            "cast-raw-bad-oti", "cast-raw-bad-descriptor" };
    private static final String[] CAST_ORIGINAL_FILES = {
            FIRST, "cast-original-silent.aac", SECOND, "cast-original-silent-alac.m4a",
            "cast-original-invalid-video.mp4", "", "", "" };
    private static final String[] CAST_ORIGINAL_NAMES = {
            "Unknown clip", "Field recording", "Recording.data", "Archive.wav", "Misnamed audio.m4a", "Bad.mp3",
            "Codec mismatch.m4a", "Truncated descriptor.m4a" };

    private static int castOriginalIndex(String id) {
        return java.util.Arrays.asList(CAST_ORIGINAL_IDS).indexOf(id);
    }
    static final String TAGGED_WAV = "wav-library-upgrade-tagged.wav";
    private static final String ROOT = "quiet";
    private static final String CUE_ROOT = "cue-proof", CUE_DISC = "cue-directory";
    private static final String CUE_SHEET = "cue-sheet-opaque", CUE_BAD = "cue-bad-opaque";
    static final String CUE_WAV = "cue-wav-opaque", CUE_FLAC = "cue-flac-opaque";
    private static final String LYRICS_ROOT = "lyrics-proof", LYRICS_PARENT = "lyrics-disc";
    static final String LYRICS_AUDIO = "lyrics-audio-opaque";
    private static final String LRC_BY_FILENAME = "lyrics-filename-opaque", LRC_BY_TAG = "lyrics-tag-opaque";
    private static final String SIDECAR = "cover-sidecar-proof";
    private static final String[] SIDECAR_DIRS = {
            SIDECAR + "/cover-named", SIDECAR + "/folder-named", SIDECAR + "/embedded"
    };
    private static final String SIDECAR_MARKER = SIDECAR + "-images-visible";
    private static final String[] COLUMNS = new String[]{Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS};

    @Override public boolean onCreate() { return true; }

    static Uri tree() { return DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT); }
    static Uri cueTree() { return DocumentsContract.buildTreeDocumentUri(AUTHORITY, CUE_ROOT); }
    static Uri lyricTree() { return DocumentsContract.buildTreeDocumentUri(AUTHORITY, LYRICS_ROOT); }

    static Uri sidecarTree() { return DocumentsContract.buildTreeDocumentUri(AUTHORITY, SIDECAR); }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor roots = new MatrixCursor(projection == null ? new String[]{Root.COLUMN_ROOT_ID,
                Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS} : projection);
        MatrixCursor.RowBuilder root = roots.newRow();
        root.add(Root.COLUMN_ROOT_ID, ROOT).add(Root.COLUMN_DOCUMENT_ID, ROOT).add(Root.COLUMN_TITLE, "RLPlayer 静音验收素材")
                .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY).add(Root.COLUMN_MIME_TYPES, "audio/*");
        return roots;
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor rows = new MatrixCursor(projection == null ? COLUMNS : projection);
        add(rows, id);
        return rows;
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sortOrder) throws FileNotFoundException {
        MatrixCursor rows = new MatrixCursor(projection == null ? COLUMNS : projection);
        if (SIDECAR.equals(parent)) {
            for (String directory : SIDECAR_DIRS) add(rows, directory);
        } else if (sidecarDirectory(parent)) {
            add(rows, parent + "/silent.wav");
            if (new File(getContext().getCacheDir(), SIDECAR_MARKER).isFile())
                add(rows, parent + (SIDECAR_DIRS[1].equals(parent) ? "/folder.jpg" : "/cover.jpg"));
        } else if (ROOT.equals(parent)) {
            add(rows, "disc1");
            add(rows, "disc2");
        } else if ("disc1".equals(parent)) add(rows, FIRST);
        else if ("disc2".equals(parent)) add(rows, SECOND);
        else if (CUE_ROOT.equals(parent)) add(rows, CUE_DISC);
        else if (CUE_DISC.equals(parent)) {
            add(rows, CUE_SHEET);
            add(rows, CUE_BAD);
            add(rows, CUE_WAV);
            add(rows, CUE_FLAC);
        }
        else if (LYRICS_ROOT.equals(parent)) add(rows, LYRICS_PARENT);
        else if (LYRICS_PARENT.equals(parent)) {
            add(rows, LYRICS_AUDIO);
            add(rows, LRC_BY_FILENAME);
            add(rows, LRC_BY_TAG);
        }
        return rows;
    }

    private void add(MatrixCursor rows, String id) throws FileNotFoundException {
        if (SIDECAR.equals(id) || sidecarDirectory(id) || sidecarDocument(id)) {
            String name = id.substring(id.lastIndexOf('/') + 1);
            boolean directory = SIDECAR.equals(id) || sidecarDirectory(id);
            String mime = directory ? Document.MIME_TYPE_DIR : id.endsWith(".wav") ? "audio/wav" : "image/jpeg";
            rows.newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, name)
                    .add(Document.COLUMN_MIME_TYPE, mime).add(Document.COLUMN_SIZE, directory ? 0 : fixture(id).length())
                    .add(Document.COLUMN_LAST_MODIFIED, 29L).add(Document.COLUMN_FLAGS, 0);
            return;
        }
        boolean folder = ROOT.equals(id) || "disc1".equals(id) || "disc2".equals(id)
                || LYRICS_ROOT.equals(id) || LYRICS_PARENT.equals(id)
                || CUE_ROOT.equals(id) || CUE_DISC.equals(id);
        if (cueChild(id)) {
            String name = CUE_WAV.equals(id) ? "音乐一.wav" : CUE_FLAC.equals(id) ? "音乐二.flac"
                    : CUE_SHEET.equals(id) ? "专辑.CUE" : "invalid.cue";
            String mime = CUE_WAV.equals(id) ? "audio/wav" : CUE_FLAC.equals(id) ? "audio/flac" : "text/plain";
            rows.newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, name)
                    .add(Document.COLUMN_MIME_TYPE, mime).add(Document.COLUMN_SIZE, fixture(id).length())
                    .add(Document.COLUMN_LAST_MODIFIED, 21L).add(Document.COLUMN_FLAGS, 0);
            return;
        }
        if (LYRICS_AUDIO.equals(id) || LRC_BY_FILENAME.equals(id) || LRC_BY_TAG.equals(id)) {
            String display = LYRICS_AUDIO.equals(id) ? "Imported Filename.mp3" : LRC_BY_FILENAME.equals(id) ? "Imported Filename.lrc" : "Alternate Tag.lrc";
            rows.newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, display)
                    .add(Document.COLUMN_MIME_TYPE, LYRICS_AUDIO.equals(id) ? "audio/mpeg" : "text/plain")
                    .add(Document.COLUMN_SIZE, fixture(id).length()).add(Document.COLUMN_LAST_MODIFIED, 19L).add(Document.COLUMN_FLAGS, 0);
            return;
        }
        int cast = castOriginalIndex(id);
        if (cast >= 0) {
            rows.newRow().add(Document.COLUMN_DOCUMENT_ID, id)
                    .add(Document.COLUMN_DISPLAY_NAME, CAST_ORIGINAL_NAMES[cast])
                    .add(Document.COLUMN_MIME_TYPE, "application/octet-stream")
                    .add(Document.COLUMN_SIZE, fixture(id).length())
                    .add(Document.COLUMN_LAST_MODIFIED, 22L).add(Document.COLUMN_FLAGS, 0);
            return;
        }
        if (!folder && !FIRST.equals(id) && !SECOND.equals(id) && !CAST_WAV.equals(id) && !TAGGED_WAV.equals(id)) throw new FileNotFoundException(id);
        String mime = folder ? Document.MIME_TYPE_DIR : FIRST.equals(id) ? "audio/mpeg" : (CAST_WAV.equals(id) || TAGGED_WAV.equals(id)) ? "audio/wav" : "audio/mp4";
        rows.newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, id)
                .add(Document.COLUMN_MIME_TYPE, mime).add(Document.COLUMN_SIZE, folder ? 0 : fixture(id).length())
                .add(Document.COLUMN_LAST_MODIFIED, 17L).add(Document.COLUMN_FLAGS, 0);
    }

    @Override public boolean isChildDocument(String parent, String child) {
        if (SIDECAR.equals(parent)) return sidecarDirectory(child) || sidecarDocument(child);
        if (sidecarDirectory(parent)) return sidecarDocument(child) && child.startsWith(parent + "/");
        if (CUE_ROOT.equals(parent)) return CUE_DISC.equals(child) || cueChild(child);
        if (CUE_DISC.equals(parent)) return cueChild(child);
        if (LYRICS_ROOT.equals(parent)) return LYRICS_PARENT.equals(child) || isLyricChild(child);
        if (LYRICS_PARENT.equals(parent)) return isLyricChild(child);
        if (ROOT.equals(parent)) return "disc1".equals(child) || "disc2".equals(child) || FIRST.equals(child) || SECOND.equals(child);
        return ("disc1".equals(parent) && FIRST.equals(child)) || ("disc2".equals(parent) && SECOND.equals(child));
    }

    @Override public DocumentsContract.Path findDocumentPath(String parent, String child) throws FileNotFoundException {
        if (LYRICS_ROOT.equals(parent) && isLyricChild(child))
            return new DocumentsContract.Path(null, java.util.Arrays.asList(LYRICS_ROOT, LYRICS_PARENT, child));
        return super.findDocumentPath(parent, child);
    }

    private static boolean cueChild(String id) {
        return CUE_SHEET.equals(id) || CUE_BAD.equals(id) || CUE_WAV.equals(id) || CUE_FLAC.equals(id);
    }

    static void setCueRevision(android.content.Context context, int revision) throws IOException {
        String cut = revision == 0 ? "00:01:01" : "00:01:10";
        String title = revision == 0 ? "乐章甲" : "修改的乐章";
        String text = "TITLE \"整张专辑\"\nPERFORMER \"合奏团\"\nREM DISCNUMBER 2\n"
                + "FILE \"音乐一.wav\" WAVE\n TRACK 01 AUDIO\n TITLE \"" + title + "\"\n INDEX 01 00:00:00\n"
                + " TRACK 02 AUDIO\n TITLE \"下半段\"\n PERFORMER \"独奏者\"\n INDEX 00 00:00:70\n INDEX 01 " + cut
                + "\nFILE \"音乐二.flac\" WAVE\n TRACK 03 AUDIO\n TITLE \"第二个源文件\"\n INDEX 01 00:00:15\n";
        java.nio.file.Files.write(new File(context.getCacheDir(), CUE_SHEET).toPath(),
                text.getBytes(java.nio.charset.Charset.forName("GB18030")));
    }

    private static boolean isLyricChild(String id) {
        return LYRICS_AUDIO.equals(id) || LRC_BY_FILENAME.equals(id) || LRC_BY_TAG.equals(id);
    }

    private static boolean sidecarDirectory(String id) {
        return java.util.Arrays.asList(SIDECAR_DIRS).contains(id);
    }

    private static boolean sidecarDocument(String id) {
        for (String directory : SIDECAR_DIRS) {
            if ((directory + "/silent.wav").equals(id)) return true;
            String image = SIDECAR_DIRS[1].equals(directory) ? "/folder.jpg" : "/cover.jpg";
            if ((directory + image).equals(id)) return true;
        }
        return false;
    }

    static void showSidecarImages(android.content.Context context, boolean show) throws IOException {
        File marker = new File(context.getCacheDir(), SIDECAR_MARKER);
        if (show) java.nio.file.Files.write(marker.toPath(), new byte[0]);
        else java.nio.file.Files.deleteIfExists(marker.toPath());
    }

    static void clearSidecarFiles(android.content.Context context) throws IOException {
        showSidecarImages(context, false);
        for (String directory : SIDECAR_DIRS) {
            for (String file : new String[]{"silent.wav", "cover.jpg", "folder.jpg"}) {
                new File(context.getCacheDir(), (directory + "/" + file).replace('/', '-')).delete();
            }
        }
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal cancel)
            throws FileNotFoundException {
        if (!"r".equals(mode) || (!FIRST.equals(id) && !SECOND.equals(id) && !CAST_WAV.equals(id) && !TAGGED_WAV.equals(id)
                && !isLyricChild(id) && !cueChild(id) && !sidecarDocument(id) && castOriginalIndex(id) < 0)) throw new FileNotFoundException(id);
        if (cancel != null) cancel.throwIfCanceled();
        return ParcelFileDescriptor.open(fixture(id), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private synchronized File fixture(String id) throws FileNotFoundException {
        File file = new File(getContext().getCacheDir(), sidecarDocument(id) ? id.replace('/', '-') : id);
        if (file.isFile()) return file;
        if ((SIDECAR_DIRS[2] + "/silent.wav").equals(id)) {
            try {
                WavLibraryUpgradeChecks.writeTaggedFixture(file);
                return file;
            } catch (IOException failure) {
                file.delete();
                throw new FileNotFoundException(failure.getMessage());
            }
        }
        if (sidecarDocument(id) && id.endsWith(".jpg")) {
            android.graphics.Bitmap picture = android.graphics.Bitmap.createBitmap(64, 48,
                    android.graphics.Bitmap.Config.ARGB_8888);
            picture.eraseColor(id.endsWith("/cover.jpg") ? 0xffd02020 : 0xff2040d0);
            try (FileOutputStream output = new FileOutputStream(file)) {
                if (!picture.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, output)) throw new IOException(id);
                return file;
            } catch (IOException problem) {
                file.delete();
                throw new FileNotFoundException(problem.getMessage());
            } finally { picture.recycle(); }
        }
        if (CUE_SHEET.equals(id) || CUE_BAD.equals(id)) {
            try {
                if (CUE_SHEET.equals(id)) setCueRevision(getContext(), 0);
                else java.nio.file.Files.write(file.toPath(), ("TITLE \"越界 CUE\"\nFILE \"音乐一.wav\" WAVE\n"
                        + " TRACK 01 AUDIO\n INDEX 01 00:03:00\nFILE \"../音乐二.flac\" WAVE\n"
                        + " TRACK 02 AUDIO\n INDEX 01 00:00:00\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return file;
            } catch (IOException failure) { throw new FileNotFoundException(failure.getMessage()); }
        }
        if (LRC_BY_FILENAME.equals(id) || LRC_BY_TAG.equals(id)) {
            String text = LRC_BY_FILENAME.equals(id) ? "[00:01.00]原始文件名匹配\n[00:03.00]另一句" : "[00:00.00]标签名备选";
            try {
                java.nio.file.Files.write(file.toPath(), text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return file;
            } catch (IOException failure) { throw new FileNotFoundException(failure.getMessage()); }
        }
        if (CAST_WAV.equals(id) || TAGGED_WAV.equals(id)) {
            try {
                if (CAST_WAV.equals(id)) CastFormatChecks.writeSource(file);
                else WavLibraryUpgradeChecks.writeTaggedFixture(file);
                return file;
            } catch (IOException error) {
                file.delete();
                throw new FileNotFoundException(error.getMessage());
            }
        }
        int cast = castOriginalIndex(id);
        if (cast == 5) {
            try {
                java.nio.file.Files.write(file.toPath(), new byte[]{'I','D','3',4,0,0,0,0,0,1,0,
                        'b','a','d',' ','a','u','d','i','o',' ','f','i','l','e'});
                return file;
            } catch (IOException error) { throw new FileNotFoundException(error.getMessage()); }
        }
        if (cast == 6 || cast == 7) {
            try (InputStream source = getContext().getAssets().open(SECOND)) {
                java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[2048];
                for (int count; (count = source.read(chunk)) > 0;) data.write(chunk, 0, count);
                byte[] bytes = data.toByteArray();
                // Deliberately corrupt known fixture ESDS without changing media, filename, or MIME.
                for (int i = 0; i + 25 < bytes.length; i++) {
                    if (bytes[i] != 'e' || bytes[i+1] != 's' || bytes[i+2] != 'd' || bytes[i+3] != 's') continue;
                    if (cast == 6) {
                        // In this fixture the decoder-config object type is 0x40 (MPEG-4 audio).
                        if (bytes[i+21] != 0x40) throw new IOException("Unexpected AAC codec fixture");
                        bytes[i+21] = 0x6b;
                    } else {
                        bytes[i+9] = (byte) 0xff; // First group of the declared ES descriptor length.
                    }
                    java.nio.file.Files.write(file.toPath(), bytes);
                    return file;
                }
                throw new IOException("AAC fixture does not contain ESDS");
            } catch (IOException failure) { throw new FileNotFoundException(failure.getMessage()); }
        }
        try (InputStream source = getContext().getAssets().open(cast >= 0 ? CAST_ORIGINAL_FILES[cast] : LYRICS_AUDIO.equals(id) ? FIRST
                : CUE_WAV.equals(id) ? "kernel-silent-24.wav" : CUE_FLAC.equals(id) ? "kernel-silent-24.flac" : sidecarDocument(id) ? "kernel-silent-24.wav" : id); FileOutputStream output = new FileOutputStream(file)) {
            byte[] bytes = new byte[8192];
            for (int read; (read = source.read(bytes)) >= 0; ) output.write(bytes, 0, read);
            return file;
        } catch (IOException problem) {
            file.delete();
            FileNotFoundException failure = new FileNotFoundException(id);
            failure.initCause(problem);
            throw failure;
        }
    }
}
