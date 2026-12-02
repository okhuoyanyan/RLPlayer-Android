package org.rlplayer.android;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class BatchAudioExport {
    static final int LIMIT = 20;
    private volatile boolean cancelled;
    private Thread runner;

    synchronized boolean begin() {
        if (cancelled) return false;
        runner = Thread.currentThread();
        return true;
    }

    synchronized void cancel() {
        if (cancelled) return;
        cancelled = true;
        if (runner != null) runner.interrupt();
    }

    boolean cancelled() { return cancelled; }

    synchronized void checkCancelled() throws InterruptedIOException {
        if (cancelled) throw new InterruptedIOException();
    }

    synchronized void end() {
        runner = null;
        Thread.interrupted();
    }

    interface Directory {
        Target create(String stem, String extension, String mime) throws IOException;
    }

    interface Target {
        String name();
        OutputStream open() throws IOException;
        boolean delete() throws IOException;
    }

    static final class IncompleteFile extends IOException {
        IncompleteFile(String name, Exception cause) {
            super(UiStrings.f("请在导出目录检查未完成文件 · %1$s", name), cause);
        }
    }

    String save(File file, Directory directory, String title, int dsdMultiple) throws IOException {
        checkCancelled();
        String stem = safeStem(title) + (dsdMultiple == 0 ? "-RLPlayer" : "-DSD" + dsdMultiple);
        return write(file,directory,stem,dsdMultiple==0?".wav":".dsf");
    }

    String saveExperiment(File file,Directory directory,String title,MultilevelExport spec)throws IOException{
        return write(file,directory,safeStem(title)+"-"+spec.name(),".rlmultilevel");
    }

    private String write(File file,Directory directory,String stem,String extension)throws IOException{
        checkCancelled();
        Target target=directory.create(stem,extension,extension.equals(".wav")?"audio/wav":"application/octet-stream");
        try {
            checkCancelled();
            try (FileInputStream input = new FileInputStream(file); OutputStream output = target.open()) {
                PcRemote.copy(input, output, file.length());
            }
            checkCancelled();
            return target.name();
        } catch (IOException | RuntimeException failure) {
            Thread.interrupted();
            try {
                if (!target.delete()) throw new IOException();
            } catch (IOException | RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
                throw new IncompleteFile(target.name(), failure);
            }
            throw failure;
        }
    }

    static String safeStem(String title) {
        String sanitized = title.replaceAll("[\\\\/:*?\"<>|\\p{Cc}\\p{Cf}]", "_")
                .replaceAll("^[ .]+|[ .]+$", "");
        int count = sanitized.codePointCount(0, sanitized.length());
        if (count > 48) sanitized = sanitized.substring(0, sanitized.offsetByCodePoints(0, 48));
        if (sanitized.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])\\s*(\\..*)?"))
            sanitized = "_" + sanitized;
        return sanitized.isEmpty() ? "RLPlayer" : sanitized;
    }

    static String availableName(Set<String> names, String stem, String extension) throws IOException {
        for (int index = 1; index <= 1000; index++) {
            String name = stem + (index == 1 ? "" : " (" + index + ")") + extension;
            if (!names.contains(nameKey(name))) return name;
        }
        throw new IOException(UiStrings.t("目标目录中的同名文件过多"));
    }

    static String nameKey(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    static Directory documentTree(ContentResolver resolver, Uri tree) {
        String parentId = DocumentsContract.getTreeDocumentId(tree);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        return (stem, extension, mime) -> {
            Set<String> names = new HashSet<>();
            Set<String> ids = new HashSet<>();
            String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME};
            try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
                if (cursor == null) throw new IOException(UiStrings.t("无法读取目标目录"));
                while (cursor.moveToNext()) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    ids.add(cursor.getString(0));
                    String name = cursor.getString(1);
                    if (name != null) names.add(nameKey(name));
                }
            }
            String requested = availableName(names, stem, extension);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            Uri document = DocumentsContract.createDocument(resolver, parent, mime, requested);
            if (document == null) throw new IOException(UiStrings.t("无法在目标目录新建文件"));
            String documentId = DocumentsContract.getDocumentId(document);
            if (parentId.equals(documentId) || ids.contains(documentId))
                throw new IOException(UiStrings.t("无法在目标目录新建文件"));
            return new Target() {
                @Override public String name() {
                    String[] field = {DocumentsContract.Document.COLUMN_DISPLAY_NAME};
                    try (Cursor cursor = resolver.query(document, field, null, null, null)) {
                        if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
                    } catch (RuntimeException ignored) {
                        // The chosen provider may allow creation without supporting this metadata query.
                    }
                    return requested;
                }

                @Override public OutputStream open() throws IOException {
                    OutputStream output = resolver.openOutputStream(document, "w");
                    if (output == null) throw new IOException(UiStrings.t("目标位置无法写入"));
                    return output;
                }

                @Override public boolean delete() throws IOException {
                    return DocumentsContract.deleteDocument(resolver, document);
                }
            };
        };
    }
}
