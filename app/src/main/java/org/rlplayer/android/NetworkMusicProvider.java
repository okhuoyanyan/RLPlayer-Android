package org.rlplayer.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.webkit.MimeTypeMap;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/** Read-only files under the app's saved network directory roots. */
public final class NetworkMusicProvider extends ContentProvider {
    private static final String[] COLUMNS = {Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, OpenableColumns.SIZE, Document.COLUMN_LAST_MODIFIED};

    @Override public boolean onCreate() { return true; }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] arguments, String sortOrder) {
        return query(uri, projection, selection, arguments, sortOrder, null);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] arguments,
                                  String sortOrder, CancellationSignal cancellation) {
        verifyActive(cancellation);
        if (RemoteLibraryAudio.owns(uri)) {
            String name = RemoteLibraryAudio.name(uri);
            String[] columns = projection == null ? COLUMNS : projection;
            MatrixCursor result = new MatrixCursor(columns);
            row(result, columns, uri.getPathSegments().get(2), new NetworkMusicTransport.Entry(name, false, -1, 0));
            return result;
        }
        NetworkMusicSource.Location place = NetworkMusicSource.location(uri);
        boolean children = uri.getPathSegments().size() == 5 && "children".equals(uri.getLastPathSegment());
        if (uri.getPathSegments().size() > 4 && !children) throw new IllegalArgumentException();
        String[] columns = projection == null ? COLUMNS : projection;
        MatrixCursor result = new MatrixCursor(columns);
        try {
            NetworkMusicSource.Saved source = NetworkMusicSource.read(getContext(), place.id());
            if (children) {
                try (NetworkMusicTransport transport = source.connection().connect(getContext())) {
                    for (NetworkMusicTransport.Entry entry : transport.list(path(source, place))) {
                        verifyActive(cancellation);
                        if (!NetworkMusicSource.validName(entry.name())) continue;
                        List<String> child = new ArrayList<>(place.path());
                        child.add(entry.name());
                        row(result, columns, NetworkMusicSource.documentId(place.id(), child),
                                visible(source,entry));
                    }
                }
            } else if (place.path().isEmpty()) {
                row(result, columns, place.id(), new NetworkMusicTransport.Entry(source.label(), true, -1, 0));
            } else {
                java.io.File offline=OfflineMusic.saved(getContext(),uri);
                if (offline!=null) {
                    row(result,columns,NetworkMusicSource.documentId(place.id(),place.path()),
                            visible(source,new NetworkMusicTransport.Entry(place.path().get(place.path().size()-1),
                                    false,offline.length(),offline.lastModified())));
                } else try (NetworkMusicTransport transport = source.connection().connect(getContext())) {
                    row(result, columns, NetworkMusicSource.documentId(place.id(), place.path()),
                            visible(source,transport.stat(path(source, place))));
                }
            }
            verifyActive(cancellation);
            return result;
        } catch (IOException failure) {
            verifyActive(cancellation);
            throw new IllegalStateException(UiStrings.t("无法读取网络目录，请检查连接"));
        }
    }

    @Override public String getType(Uri uri) {
        try {
            if (RemoteLibraryAudio.owns(uri)) return fileMime(RemoteLibraryAudio.name(uri));
            List<String> path = NetworkMusicSource.location(uri).path();
            return path.isEmpty() ? Document.MIME_TYPE_DIR : fileMime(path.get(path.size() - 1));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return openFile(uri, mode, null);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal cancellation)
            throws FileNotFoundException {
        verifyActive(cancellation);
        if (!"r".equals(mode) || uri.getPathSegments().size() != 4) throw new FileNotFoundException();
        if (RemoteLibraryAudio.owns(uri)) {
            NetworkMusicTransport.Reader reader = null;
            boolean opened = false;
            try {
                reader = RemoteLibraryAudio.open(getContext(), uri);
                verifyActive(cancellation);
                ParcelFileDescriptor proxy = proxy(reader, null);
                opened = true;
                return proxy;
            } catch (IOException failure) {
                verifyActive(cancellation);
                throw new FileNotFoundException(UiStrings.t("无法读取电脑音频，请检查电脑连接"));
            } finally {
                if (!opened) release(reader);
            }
        }
        NetworkMusicSource.Location place = NetworkMusicSource.location(uri);
        if (place.path().isEmpty()) throw new FileNotFoundException();
        NetworkMusicTransport transport = null;
        NetworkMusicTransport.Reader reader = null;
        boolean opened = false;
        try {
            NetworkMusicSource.Saved source = NetworkMusicSource.read(getContext(), place.id());
            java.io.File offline=OfflineMusic.saved(getContext(),uri);
            if (offline!=null) return ParcelFileDescriptor.open(offline,ParcelFileDescriptor.MODE_READ_ONLY);
            if (OfflineMusic.cacheOnly(getContext(),source.id())) throw new FileNotFoundException();
            transport = source.connection().connect(getContext());
            reader = transport instanceof BaiduMusicTransport cloud
                    ? CloudAudioBuffer.open(source.id(),path(source,place),cloud)
                    : transport.open(path(source, place));
            verifyActive(cancellation);
            if (reader.size() < 0) throw new IOException();
            ParcelFileDescriptor proxy = proxy(reader, transport);
            opened = true;
            return proxy;
        } catch (IOException failure) {
            verifyActive(cancellation);
            throw new FileNotFoundException(UiStrings.t("无法读取网络文件，请检查连接"));
        } finally {
            if (!opened) {
                release(reader);
                release(transport);
            }
        }
    }

    private ParcelFileDescriptor proxy(NetworkMusicTransport.Reader reader, NetworkMusicTransport transport)
            throws IOException {
        StorageManager storage = getContext().getSystemService(StorageManager.class);
        return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY,
                new FileCallback(reader, transport), ReadLanes.next());
    }

    private static NetworkMusicTransport.Entry visible(NetworkMusicSource.Saved source,NetworkMusicTransport.Entry entry) {
        return new NetworkMusicTransport.Entry(source.connection().display(entry.name()),entry.directory(),
                entry.size(),entry.modified());
    }

    static List<String> path(NetworkMusicSource.Saved source, NetworkMusicSource.Location place) {
        List<String> path = new ArrayList<>(source.path());
        path.addAll(place.path());
        return path;
    }

    private static void row(MatrixCursor result, String[] columns, String id, NetworkMusicTransport.Entry file) {
        Object[] values = new Object[columns.length];
        for (int index = 0; index < columns.length; index++) {
            values[index] = switch (columns[index]) {
                case Document.COLUMN_DOCUMENT_ID -> id;
                case OpenableColumns.DISPLAY_NAME -> file.name();
                case Document.COLUMN_MIME_TYPE -> file.directory() ? Document.MIME_TYPE_DIR : fileMime(file.name());
                case OpenableColumns.SIZE -> file.size() >= 0 ? file.size() : null;
                case Document.COLUMN_LAST_MODIFIED -> file.modified() > 0 ? file.modified() : null;
                default -> null;
            };
        }
        result.addRow(values);
    }

    static String fileMime(String name) {
        int dot = name.lastIndexOf('.');
        String suffix = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String known = switch (suffix) {
            case "dsf", "dff" -> "audio/x-" + suffix;
            case "wav", "wave", "rf64" -> "audio/wav";
            case "lrc", "cue" -> "text/plain";
            case "audio" -> "audio/unknown";
            default -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(suffix);
        };
        return known == null ? "application/octet-stream" : known;
    }

    private static void verifyActive(CancellationSignal cancellation) {
        if (cancellation != null) cancellation.throwIfCanceled();
        if (Thread.currentThread().isInterrupted()) throw new android.os.OperationCanceledException();
    }

    private static void release(AutoCloseable handle) {
        if (handle == null) return;
        try { handle.close(); }
        catch (Exception ignored) { /* File ownership has ended. */ }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }

    private static final class FileCallback extends ProxyFileDescriptorCallback {
        private final NetworkMusicTransport.Reader reader;
        private final NetworkMusicTransport transport;

        FileCallback(NetworkMusicTransport.Reader reader, NetworkMusicTransport transport) {
            this.reader = reader;
            this.transport = transport;
        }

        @Override public long onGetSize() { return reader.size(); }

        @Override public int onRead(long offset, int size, byte[] data) throws ErrnoException {
            try {
                return Math.max(0, reader.read(offset, data, size));
            } catch (IOException failed) {
                throw new ErrnoException("read", OsConstants.EIO);
            }
        }

        @Override public void onRelease() {
            release(reader);
            release(transport);
        }
    }

    private static final class ReadLanes {
        private static final Handler[] LANES = new Handler[3];
        private static final AtomicInteger NEXT = new AtomicInteger();

        static synchronized Handler next() {
            int index = Math.floorMod(NEXT.getAndIncrement(), LANES.length);
            if (LANES[index] == null) {
                HandlerThread thread = new HandlerThread("rlplayer-network-reader-" + index);
                thread.start();
                LANES[index] = new Handler(thread.getLooper());
            }
            return LANES[index];
        }
    }
}
