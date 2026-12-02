package org.rlplayer.android.cast;

import org.rlplayer.android.UiStrings;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class CastStream implements AutoCloseable {
    interface Observer {
        void received(long transferred);
    }

    static final class Media {
        final ContentResolver resolver;
        final Uri uri;
        final String name;
        final String mime;
        final String extension;
        final long length;
        final File ownedFile;
        final int targetRate;
        final boolean cueSegment;

        private Media(ContentResolver resolver, Uri uri, String name, String mime, String extension, long length,
                      File ownedFile, int targetRate, boolean cueSegment) {
            this.resolver = resolver;
            this.uri = uri;
            this.name = name;
            this.mime = mime;
            this.extension = extension;
            this.length = length;
            this.ownedFile = ownedFile;
            this.targetRate = targetRate;
            this.cueSegment = cueSegment;
        }

        static Media read(ContentResolver resolver, Uri uri) throws IOException {
            if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                throw new IOException(UiStrings.t("请通过系统文件选择器选择本机音频"));
            }
            String name = "";
            long length = -1;
            try (Cursor cursor = resolver.query(uri, new String[]{
                    OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE }, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex);
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) length = cursor.getLong(sizeIndex);
                }
            }
            byte[] header;
            try (AssetFileDescriptor asset = resolver.openAssetFileDescriptor(uri, "r")) {
                if (asset == null) throw new IOException(UiStrings.t("无法读取所选文件"));
                if (asset.getLength() >= 0) length = asset.getLength();
                try (InputStream input = asset.createInputStream()) { header = readHeader(input); }
            }
            return identify(resolver, uri, null, name, length, header, 0, false);
        }

        static Media rendered(File file, String title, boolean dsf, int targetRate) throws IOException {
            return rendered(file, title, dsf, targetRate, false);
        }

        static Media rendered(File file, String title, boolean dsf, int targetRate, boolean cueSegment) throws IOException {
            byte[] header;
            try (InputStream input = new FileInputStream(file)) { header = readHeader(input); }
            Media found = identify(null, null, file, title, file.length(), header, targetRate, cueSegment);
            if (targetRate <= 0 || !(dsf ? ".dsf" : ".wav").equals(found.extension)
                    || (dsf ? dsfRate(file) : waveRate(file)) != targetRate) {
                throw new IOException(UiStrings.t("生成的文件格式或速率与投放选项不一致"));
            }
            return found;
        }

        private static int dsfRate(File file) throws IOException {
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                input.seek(28);
                if (input.readInt() != 0x666d7420 || Long.reverseBytes(input.readLong()) < 52) return 0;
                input.seek(56);
                return Integer.reverseBytes(input.readInt());
            }
        }

        private static int waveRate(File file) throws IOException {
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                boolean bigEndian = input.readInt() == 0x52494658; // RIFX
                input.seek(12);
                for (int chunk = 0; chunk < 64 && input.getFilePointer() <= 1024 * 1024; chunk++) {
                    if (input.length() - input.getFilePointer() < 8) break;
                    int kind = input.readInt();
                    int rawLength = input.readInt();
                    long length = Integer.toUnsignedLong(bigEndian ? rawLength : Integer.reverseBytes(rawLength));
                    if (length > input.length() - input.getFilePointer()) break;
                    if (kind == 0x666d7420 && length >= 16) { // fmt
                        input.skipBytes(4); // encoding and channels
                        int rate = input.readInt();
                        return bigEndian ? rate : Integer.reverseBytes(rate);
                    }
                    input.seek(input.getFilePointer() + length + (length & 1));
                }
                throw new IOException(UiStrings.t("读取不到生成 WAV 的采样率"));
            }
        }

        private static byte[] readHeader(InputStream input) throws IOException {
            byte[] header = new byte[64];
            int filled = 0;
            while (filled < header.length) {
                int count = input.read(header, filled, header.length - filled);
                if (count <= 0) break;
                filled += count;
            }
            if (filled < 12) throw new IOException(UiStrings.t("音频文件头不完整"));
            return header;
        }

        private static Media identify(ContentResolver resolver, Uri uri, File owned, String name, long length,
                                      byte[] header, int targetRate, boolean cueSegment) throws IOException {
            if (length < 12) throw new IOException(UiStrings.t("文件大小未知或文件过短，请选择本机音频文件"));
            String magic = new String(header, 0, 4, StandardCharsets.US_ASCII);
            String container = new String(header, 8, 4, StandardCharsets.US_ASCII);
            String extension;
            String mime;
            if ("fLaC".equals(magic)) {
                mime = "audio/flac"; extension = ".flac";
            } else if ("WAVE".equals(container) && ("RIFF".equals(magic) || "RF64".equals(magic) || "RIFX".equals(magic))) {
                mime = "audio/wav"; extension = ".wav";
            } else if ("DSD ".equals(magic) && length >= 92) {
                ByteBuffer dsf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int rate = dsf.getInt(56);
                if (dsf.getLong(4) != 28 || !"fmt ".equals(new String(header, 28, 4, StandardCharsets.US_ASCII))
                        || dsf.getLong(12) != length || rate < 2_822_400 || (targetRate != 0 && rate != targetRate)) {
                    throw new IOException(UiStrings.t("DSF 文件头与生成位率不一致"));
                }
                mime = "audio/x-dsf"; extension = ".dsf";
            } else {
                extension = resolver == null ? "" : CastOriginalAudio.detect(resolver, uri, length, header);
                switch (extension) {
                    case ".mp3": mime = "audio/mpeg"; break;
                    case ".aac": mime = "audio/aac"; break;
                    case ".m4a": mime = "audio/mp4"; break;
                    default: throw new IOException(UiStrings.t("未识别为受支持的 WAV、FLAC、DSF、MP3、AAC 或音频 M4A"));
                }
            }
            String label = extension.substring(1).toUpperCase(Locale.ROOT);
            return new Media(resolver, uri, name == null || name.trim().isEmpty() ? label : name,
                    mime, extension, length, owned, targetRate, cueSegment);
        }

        InputStream open() throws IOException {
            if (ownedFile != null) return new FileInputStream(ownedFile);
            InputStream input = resolver.openInputStream(uri);
            if (input == null) throw new IOException(UiStrings.t("无法读取所选音频"));
            return input;
        }

        String format() {
            String type = extension.substring(1).toUpperCase(Locale.ROOT);
            String origin = cueSegment ? "CUE 分轨 " : ownedFile == null ? "原文件 " : "已处理 ";
            return origin + type + (targetRate > 0 ? " · " + targetRate + " Hz" : "");
        }

        void release() {
            if (ownedFile != null) ownedFile.delete();
        }
    }

    private static final Pattern BYTE_RANGE = Pattern.compile("bytes=([0-9]*)-([0-9]*)", Pattern.CASE_INSENSITIVE);
    private static final long LIFETIME_NANOS = TimeUnit.HOURS.toNanos(4);
    private final String path;
    private final ServerSocket listener;
    private final Media media;
    private final Observer observer;
    private final String mime;
    private final Set<Socket> clients = new HashSet<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            0, 4, 20, TimeUnit.SECONDS, new SynchronousQueue<>());
    private boolean closed;
    final String url;

    CastStream(Media media, URL receiver, Observer observer) throws IOException {
        this(media, receiver, media.mime, observer);
    }

    CastStream(Media media, URL receiver, String mime, Observer observer) throws IOException {
        this.media = media;
        this.mime = mime;
        this.observer = observer;
        InetAddress route;
        try (DatagramSocket socket = new DatagramSocket()) {
            int port = receiver.getPort() < 0 ? receiver.getDefaultPort() : receiver.getPort();
            socket.connect(InetAddress.getByName(receiver.getHost()), port);
            route = socket.getLocalAddress();
            if (route.isAnyLocalAddress() || route.isLoopbackAddress() || route.isLinkLocalAddress()) {
                throw new IOException(UiStrings.t("无法确定接收端可访问的手机局域网地址"));
            }
        }
        path = "/" + UUID.randomUUID() + "/track" + media.extension;
        listener = new ServerSocket();
        try {
            listener.bind(new InetSocketAddress(route, 0));
            listener.setSoTimeout(30_000);
        } catch (IOException failure) {
            listener.close();
            throw failure;
        }
        String host = route.getHostAddress();
        if (host.indexOf(':') >= 0) host = "[" + host.split("%", 2)[0] + "]";
        url = "http://" + host + ":" + listener.getLocalPort() + path;
        new Thread(this::listen, "rlplayer-cast-listener").start();
    }

    private void listen() {
        long expires = System.nanoTime() + LIFETIME_NANOS;
        try {
            while (System.nanoTime() < expires) {
                Socket client;
                try {
                    client = listener.accept();
                } catch (SocketTimeoutException timeout) {
                    continue;
                }
                synchronized (this) {
                    if (closed) {
                        closeQuietly(client);
                        return;
                    }
                    clients.add(client);
                    try {
                        workers.execute(() -> serve(client));
                    } catch (RejectedExecutionException busy) {
                        clients.remove(client);
                        closeQuietly(client);
                    }
                }
            }
        } catch (IOException stopping) {
            // Closing the listener wakes this thread.
        } finally {
            close();
        }
    }

    private void serve(Socket client) {
        long transferred = 0;
        try (Socket socket = client) {
            socket.setSoTimeout(4000);
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
            BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
            String request = readLine(input);
            if (request == null) return;
            String[] parts = request.split(" +");
            if (parts.length != 3 || (!"HTTP/1.1".equals(parts[2]) && !"HTTP/1.0".equals(parts[2]))) {
                respond(output, "400 Bad Request", "", 0);
                return;
            }
            String range = null;
            for (int i = 0; ; i++) {
                String header = readLine(input);
                if (header == null || i == 32) {
                    respond(output, "400 Bad Request", "", 0);
                    return;
                }
                if (header.isEmpty()) break;
                int colon = header.indexOf(':');
                if (colon < 0) {
                    respond(output, "400 Bad Request", "", 0);
                    return;
                }
                if ("Range".equalsIgnoreCase(header.substring(0, colon).trim())) {
                    range = range == null ? header.substring(colon + 1).trim() : ",";
                }
            }
            if (!path.equals(parts[1])) {
                respond(output, "404 Not Found", "", 0);
                return;
            }
            boolean head = "HEAD".equals(parts[0]);
            if (!head && !"GET".equals(parts[0])) {
                respond(output, "405 Method Not Allowed", "Allow: GET, HEAD\r\n", 0);
                return;
            }

            Range selected = range == null ? new Range(0, media.length - 1) : Range.parse(range, media.length);
            if (selected == null) {
                respond(output, "416 Range Not Satisfiable", "Content-Range: bytes */" + media.length + "\r\n", 0);
                return;
            }
            long remaining = selected.last - selected.first + 1;
            String headers = "Content-Type: " + mime + "\r\nAccept-Ranges: bytes\r\n"
                    + "transferMode.dlna.org: Streaming\r\n";
            String status = "200 OK";
            if (range != null) {
                status = "206 Partial Content";
                headers += "Content-Range: bytes " + selected.first + "-" + selected.last + "/" + media.length + "\r\n";
            }
            if (head) {
                respond(output, status, headers, remaining);
                return;
            }

            try (InputStream content = media.open()) {
                skip(content, selected.first);
                respond(output, status, headers, remaining);
                byte[] buffer = new byte[64 * 1024];
                while (remaining > 0) {
                    int count = content.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    if (count < 0) throw new IOException(UiStrings.t("所选文件在传输中提前结束"));
                    output.write(buffer, 0, count);
                    output.flush();
                    if (transferred == 0) observer.received(count);
                    transferred += count;
                    remaining -= count;
                } 
            }
        } catch (IOException | SecurityException disconnected) {
            // Renderers may cancel one range and immediately begin another.
        } finally {
            synchronized (this) {
                clients.remove(client);
            }
        }
    }

    private static void skip(InputStream input, long offset) throws IOException {
        while (offset > 0) {
            long skipped = input.skip(offset);
            if (skipped == 0) {
                if (input.read() < 0) throw new IOException(UiStrings.t("字节范围已超出文件"));
                skipped = 1;
            }
            offset -= skipped;
        }
    }

    private static String readLine(InputStream input) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < 4096; i++) {
            int value = input.read();
            if (value == -1) return null;
            if (value == '\n') return line.toString();
            if (value != '\r') line.append((char) value);
        }
        throw new IOException(UiStrings.t("HTTP 请求头过长"));
    }

    private static void respond(OutputStream output, String status, String headers, long count) throws IOException {
        String response = "HTTP/1.1 " + status + "\r\nConnection: close\r\nCache-Control: no-store\r\n"
                + headers + "Content-Length: " + count + "\r\n\r\n";
        output.write(response.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            listener.close();
        } catch (IOException ignored) {
            // Listener is being discarded.
        }
        for (Socket client : clients) closeQuietly(client);
        clients.clear();
        workers.shutdownNow();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (SocketException ignored) {
            // Already closed.
        } catch (IOException ignored) {
            // Socket is being discarded.
        }
    }

    static final class Range {
        final long first;
        final long last;

        Range(long first, long last) {
            this.first = first;
            this.last = last;
        }

        static Range parse(String value, long length) {
            Matcher matcher = BYTE_RANGE.matcher(value.toLowerCase(Locale.ROOT));
            if (!matcher.matches() || length <= 0) return null;
            try {
                String start = matcher.group(1);
                String end = matcher.group(2);
                if (start.isEmpty()) {
                    long suffix = Long.parseLong(end);
                    return suffix == 0 ? null : new Range(Math.max(0, length - suffix), length - 1);
                }
                long first = Long.parseLong(start);
                long last = end.isEmpty() ? length - 1 : Math.min(length - 1, Long.parseLong(end));
                return first > last ? null : new Range(first, last);
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
    }
}
