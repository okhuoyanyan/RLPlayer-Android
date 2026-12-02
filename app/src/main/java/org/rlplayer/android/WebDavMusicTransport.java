package org.rlplayer.android;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

final class WebDavMusicTransport implements NetworkMusicTransport {
    private static final String DAV = "DAV:";
    private static final int BUFFER = 256 * 1024;
    private static final int MAX_DIRECTORY_RESPONSE = 24 * 1024 * 1024;
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build();
    private static final RequestBody PROPERTIES = RequestBody.create(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><D:propfind xmlns:D=\"DAV:\"><D:prop>"
                    + "<D:resourcetype/><D:getcontentlength/><D:getlastmodified/></D:prop></D:propfind>",
            MediaType.get("application/xml; charset=utf-8"));
    private static final Pattern RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)", Pattern.CASE_INSENSITIVE);
    private final HttpUrl endpoint;
    private final String authorization;

    WebDavMusicTransport(NetworkMusicSource.Connection connection) {
        endpoint = HttpUrl.get(connection.endpoint().toASCIIString());
        authorization = connection.user().isEmpty() ? null
                : Credentials.basic(connection.user(), connection.password(), StandardCharsets.UTF_8);
    }

    @Override public List<Entry> list(List<String> path) throws IOException {
        Directory resources = properties(url(path, true), true);
        if (!resources.self().directory()) throw new IOException();
        return resources.children();
    }

    @Override public Entry stat(List<String> path) throws IOException {
        return properties(url(path, path.isEmpty()), false).self();
    }

    @Override public Reader open(List<String> path) throws IOException {
        Entry item = stat(path);
        if (item.directory()) throw new IOException();
        HttpUrl target = url(path, false);
        long size = item.size();
        if (size < 0) {
            try (Response response = execute(new Request.Builder().url(target).head().header("Accept-Encoding", "identity"))) {
                if (response.isSuccessful()) size = number(response.header("Content-Length", ""), -1);
            }
        }
        if (size < 0) throw new IOException();
        long length = size;
        return new Reader() {
            private long start = -1;
            private byte[] block = new byte[0];

            @Override public long size() { return length; }

            @Override public int read(long offset, byte[] data, int count) throws IOException {
                if (offset >= length || count == 0) return 0;
                int wanted = (int) Math.min(Math.min(count, data.length), length - offset);
                if (start < 0 || offset < start || offset - start + wanted > block.length) {
                    int amount = (int) Math.min(Math.max(BUFFER, wanted), length - offset);
                    block = readRange(target, offset, amount, length);
                    start = offset;
                }
                System.arraycopy(block, (int) (offset - start), data, 0, wanted);
                return wanted;
            }

            @Override public void close() {}
        };
    }

    @Override public void close() {}

    private byte[] readRange(HttpUrl target, long offset, int size, long length) throws IOException {
        long end = offset + size - 1;
        try (Response response = execute(new Request.Builder().url(target).header("Accept-Encoding", "identity")
                .header("Range", "bytes=" + offset + "-" + end))) {
            Matcher range = RANGE.matcher(response.header("Content-Range", ""));
            boolean partial = response.code() == 206 && range.matches() && number(range.group(1), -1) == offset
                    && number(range.group(2), -1) == end && number(range.group(3), -1) == length;
            boolean whole = response.code() == 200 && offset == 0 && size == length;
            ResponseBody body = response.body();
            if ((!partial && !whole) || body == null) throw new IOException();
            return readExact(body.byteStream(), size);
        }
    }

    private Directory properties(HttpUrl requested, boolean listing) throws IOException {
        try (Response response = execute(new Request.Builder().url(requested).method("PROPFIND", PROPERTIES)
                .header("Depth", listing ? "1" : "0"))) {
            ResponseBody body = response.body();
            if (response.code() != 207 || body == null) throw new IOException();
            return parse(body.byteStream(), response.request().url(), listing);
        }
    }

    private Response execute(Request.Builder builder) throws IOException {
        if (authorization != null) builder.header("Authorization", authorization);
        Request request = builder.build();
        for (int redirects = 0; redirects <= 3; redirects++) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            Response response = CLIENT.newCall(request).execute();
            if (response.code() != 301 && response.code() != 302 && response.code() != 307 && response.code() != 308) return response;
            HttpUrl next = request.url().resolve(response.header("Location", ""));
            response.close();
            if (!sameOrigin(next) || next.equals(request.url())) throw new IOException();
            request = request.newBuilder().url(next).build();
        }
        throw new IOException();
    }

    private boolean sameOrigin(HttpUrl other) {
        return other != null && other.scheme().equals(endpoint.scheme()) && other.host().equals(endpoint.host())
                && other.port() == endpoint.port() && other.username().isEmpty() && other.password().isEmpty()
                && other.query() == null && other.fragment() == null;
    }

    private HttpUrl url(List<String> path, boolean directory) {
        HttpUrl.Builder url = endpoint.newBuilder();
        for (String segment : path) url.addPathSegment(segment);
        if (directory && !path.isEmpty()) url.addPathSegment("");
        return url.build();
    }

    private record Directory(Entry self, List<Entry> children) {}

    private Directory parse(InputStream body, HttpUrl requested, boolean listing) throws IOException {
        List<String> parent = segments(requested);
        List<Entry> children = new ArrayList<>();
        Entry self = null;
        try {
            XmlPullParser xml = Xml.newPullParser();
            xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            xml.setInput(new DirectoryInput(body), null);
            for (int event; (event = xml.nextToken()) != XmlPullParser.END_DOCUMENT;) {
                checkXmlToken(event);
                if (!tag(xml, event, "response")) continue;
                Resource resource = resource(xml);
                if (resource.properties() == null || resource.properties().directory() == null) continue;
                HttpUrl href = requested.resolve(resource.href());
                if (!sameOrigin(href)) continue;
                List<String> path = segments(href);
                if (path.equals(parent)) {
                    String name = path.isEmpty() ? endpoint.host() : path.get(path.size() - 1);
                    self = resource.properties().entry(name);
                } else if (listing && path.size() == parent.size() + 1 && path.subList(0, parent.size()).equals(parent)) {
                    String name = path.get(path.size() - 1);
                    if (NetworkMusicSource.validName(name)) children.add(resource.properties().entry(name));
                    if (children.size() > 100_000) throw new IOException();
                }
            }
        } catch (XmlPullParserException malformed) {
            throw new IOException();
        }
        if (self == null) throw new IOException();
        return new Directory(self, children);
    }

    private record Resource(String href, Properties properties) {}

    private static Resource resource(XmlPullParser xml) throws XmlPullParserException, IOException {
        int depth = xml.getDepth();
        String href = "";
        Properties properties = null;
        for (int event; !end(xml, event = xml.nextToken(), depth);) {
            if (tag(xml, event, "href")) href = xml.nextText().trim();
            else if (tag(xml, event, "propstat")) {
                Properties candidate = propstat(xml);
                if (candidate != null) properties = properties == null ? candidate : properties.merge(candidate);
            }
        }
        return new Resource(href, href.isEmpty() ? null : properties);
    }

    private record Properties(Boolean directory, long size, long modified) {
        Entry entry(String name) { return new Entry(name, directory, directory ? -1 : size, modified); }
        Properties merge(Properties other) {
            return new Properties(other.directory != null ? other.directory : directory,
                    other.size >= 0 ? other.size : size, other.modified > 0 ? other.modified : modified);
        }
    }

    private static Properties propstat(XmlPullParser xml) throws XmlPullParserException, IOException {
        int depth = xml.getDepth();
        String status = "";
        Boolean directory = null;
        long size = -1, modified = 0;
        for (int event; !end(xml, event = xml.nextToken(), depth);) {
            if (tag(xml, event, "status")) status = xml.nextText().trim();
            else if (tag(xml, event, "resourcetype")) directory = false;
            else if (tag(xml, event, "collection")) directory = true;
            else if (tag(xml, event, "getcontentlength")) size = number(xml.nextText().trim(), -1);
            else if (tag(xml, event, "getlastmodified")) modified = modified(xml.nextText().trim());
        }
        return status.matches("HTTP/[^ ]+ 2[0-9][0-9]( .*)?") ? new Properties(directory, size, modified) : null;
    }

    private static boolean end(XmlPullParser xml, int event, int depth) throws IOException {
        checkXmlToken(event);
        if (event == XmlPullParser.END_DOCUMENT) throw new EOFException();
        return event == XmlPullParser.END_TAG && xml.getDepth() == depth;
    }

    private static void checkXmlToken(int event) throws IOException {
        if (event == XmlPullParser.DOCDECL) throw new IOException();
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
    }

    private static boolean tag(XmlPullParser xml, int event, String name) {
        return event == XmlPullParser.START_TAG && name.equals(xml.getName()) && DAV.equals(xml.getNamespace());
    }

    private static List<String> segments(HttpUrl url) {
        List<String> path = url.pathSegments();
        return path.get(path.size() - 1).isEmpty() ? path.subList(0, path.size() - 1) : path;
    }

    private static long modified(String value) {
        try { return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli(); }
        catch (DateTimeParseException invalid) { return 0; }
    }

    private static long number(String value, long fallback) {
        try { return Long.parseLong(value); }
        catch (NumberFormatException invalid) { return fallback; }
    }

    private static byte[] readExact(InputStream input, int length) throws IOException {
        byte[] data = new byte[length];
        int count = 0;
        while (count < length) {
            int got = input.read(data, count, length - count);
            if (got < 0) throw new EOFException();
            count += got;
        }
        return data;
    }

    private static final class DirectoryInput extends FilterInputStream {
        private int remaining = MAX_DIRECTORY_RESPONSE;

        DirectoryInput(InputStream input) { super(input); }

        @Override public int read() throws IOException {
            if (remaining == 0) throw new IOException();
            int value = in.read();
            if (value >= 0) remaining--;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) throw new IOException();
            int count = in.read(buffer, offset, Math.min(remaining, length));
            if (count >= 0) remaining -= count;
            return count;
        }
    }
}
