package org.rlplayer.android;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

final class MetadataLyricsTags {
    private static final int TAG_LIMIT = 8 * 1024 * 1024, TEXT_LIMIT = 256 * 1024;

    static String read(Context context, Uri uri) {
        try (InputStream raw = context.getContentResolver().openInputStream(uri)) {
            if (raw == null) return "";
            BufferedInputStream input = new BufferedInputStream(raw);
            input.mark(4);
            byte[] header = new byte[4];
            new DataInputStream(input).readFully(header);
            input.reset();
            if (!ascii(header, 0, 4).equals("RIFF")) return read(input);
        } catch (IOException | RuntimeException unreadable) { return ""; }
        try (AssetFileDescriptor asset = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            WaveMetadata wave = asset == null ? null : AudioMetadata.readWaveAsset(asset);
            return wave == null ? "" : wave.lyrics;
        } catch (IOException | RuntimeException unreadable) { return ""; }
    }

    static String read(InputStream stream) throws IOException {
        DataInputStream input = new DataInputStream(new BufferedInputStream(stream));
        byte[] header = new byte[4];
        input.readFully(header);
        if (ascii(header, 0, 4).equals("fLaC")) return flac(input);
        if (ascii(header, 0, 3).equals("ID3")) return id3(input, header[3] & 255);
        return "";
    }

    private static String flac(DataInputStream input) throws IOException {
        int traversed = 0;
        while (traversed < TAG_LIMIT && !Thread.currentThread().isInterrupted()) {
            int code = input.readUnsignedByte();
            int size = (input.readUnsignedByte() << 16) | input.readUnsignedShort();
            traversed += size + 4;
            if (traversed > TAG_LIMIT) return "";
            if ((code & 127) == 4) {
                byte[] block = new byte[size];
                input.readFully(block);
                String lyric = comments(ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN));
                if (!lyric.isEmpty()) return lyric;
            } else skip(input, size);
            if ((code & 128) != 0) break;
        }
        return "";
    }

    private static String comments(ByteBuffer block) {
        if (!skipField(block) || block.remaining() < 4) return "";
        int count = block.getInt();
        String plain = "";
        for (int i = 0; i < count && block.remaining() >= 4; i++) {
            int size = block.getInt();
            if (size < 0 || size > block.remaining()) break;
            int next = block.position() + size;
            if (size <= TEXT_LIMIT) {
                byte[] field = new byte[size];
                block.get(field);
                String kv = new String(field, StandardCharsets.UTF_8);
                int separator = kv.indexOf('=');
                if (separator > 0) {
                    String name = kv.substring(0, separator).toUpperCase(Locale.ROOT);
                    String text = kv.substring(separator + 1).trim();
                    if (name.equals("LYRICS") || name.equals("UNSYNCEDLYRICS") || name.equals("SYNCEDLYRICS")) {
                        LocalLyrics parsed = LocalLyrics.parse(text);
                        if (parsed.timed) return text;
                        if (plain.isEmpty() && !parsed.lines.isEmpty()) plain = text;
                    }
                }
            }
            block.position(next);
        }
        return plain;
    }

    private static boolean skipField(ByteBuffer buffer) {
        if (buffer.remaining() < 4) return false;
        int size = buffer.getInt();
        if (size < 0 || size > buffer.remaining()) return false;
        buffer.position(buffer.position() + size);
        return true;
    }

    private static String id3(DataInputStream input, int version) throws IOException {
        if (version != 3 && version != 4) return "";
        input.readUnsignedByte();
        int flags = input.readUnsignedByte();
        byte[] sizeBytes = new byte[4];
        input.readFully(sizeBytes);
        int size = syncSafe(sizeBytes, 0);
        if (size <= 0 || size > TAG_LIMIT || (flags & 192) != 0) return "";
        byte[] tag = new byte[size];
        input.readFully(tag);
        String plain = "";
        for (int offset = 0; offset + 10 <= tag.length;) {
            String id = ascii(tag, offset, 4);
            int payload = version == 4 ? syncSafe(tag, offset + 4) : ByteBuffer.wrap(tag, offset + 4, 4).getInt();
            int frameFlags = tag[offset + 9];
            offset += 10;
            if (payload <= 0 || payload > tag.length - offset) break;
            if (frameFlags == 0 && payload > 5 && payload <= TEXT_LIMIT) {
                if (id.equals("SYLT")) {
                    String text = synced(tag, offset, payload);
                    if (LocalLyrics.parse(text).timed) return text;
                } else if (id.equals("USLT") && plain.isEmpty()) {
                    String text = unsynced(tag, offset, payload);
                    if (!LocalLyrics.parse(text).lines.isEmpty()) plain = text;
                }
            }
            offset += payload;
        }
        return plain;
    }

    private static String unsynced(byte[] tag, int start, int length) {
        int encoding = tag[start] & 255, body = start + 4, end = start + length;
        int terminator = terminator(tag, body, end, encoding);
        Charset charset = charset(encoding, tag, body, end);
        if (terminator < 0 || charset == null) return "";
        int text = terminator + terminatorWidth(encoding);
        return new String(tag, text, end - text, charset).replace("\u0000", "").trim();
    }

    static boolean lyricFrame(String id) { return id.equals("SYLT") || id.equals("USLT"); }

    static String lyricFrame(String id, byte[] data, int start, int length) {
        if (!lyricFrame(id) || length < 6 || length > TEXT_LIMIT) return "";
        return id.equals("SYLT") ? synced(data, start, length) : unsynced(data, start, length);
    }

    private static String synced(byte[] tag, int start, int length) {
        int encoding = tag[start] & 255, end = start + length;
        // ID3 SYLT timestamp format 2 is milliseconds. MPEG frame timestamps
        // require source-frame metadata, so they stay unavailable here.
        if (length < 8 || tag[start + 4] != 2 || tag[start + 5] != 1) return "";
        int body = start + 6;
        Charset charset = charset(encoding, tag, body, end);
        int terminator = terminator(tag, body, end, encoding);
        if (charset == null || terminator < 0) return "";
        int width = terminatorWidth(encoding);
        int cursor = terminator + width;
        StringBuilder lrc = new StringBuilder();
        while (cursor + width + 4 <= end && lrc.length() < TEXT_LIMIT) {
            terminator = terminator(tag, cursor, end, encoding);
            if (terminator < 0 || terminator + width + 4 > end) return "";
            int timeOffset = terminator + width;
            long ms = Integer.toUnsignedLong(ByteBuffer.wrap(tag, timeOffset, 4).getInt());
            Charset lineEncoding = encoding == 1 && terminator - cursor >= 2 && (tag[cursor] & 255) == 255
                    ? StandardCharsets.UTF_16LE : charset;
            String text = new String(tag, cursor, terminator - cursor, lineEncoding)
                    .replace("\uFEFF", "").replace('\r', ' ').replace('\n', ' ').trim();
            if (ms <= 59999999L && !text.isEmpty()) {
                lrc.append('[').append(ms / 60000).append(':');
                long seconds = ms / 1000 % 60, fraction = ms % 1000;
                if (seconds < 10) lrc.append('0');
                lrc.append(seconds).append('.');
                if (fraction < 100) lrc.append('0');
                if (fraction < 10) lrc.append('0');
                lrc.append(fraction).append(']').append(text).append('\n');
            }
            cursor = timeOffset + 4;
        }
        return lrc.length() <= TEXT_LIMIT ? lrc.toString() : "";
    }

    private static Charset charset(int encoding, byte[] tag, int body, int end) {
        switch (encoding) {
            case 0: return StandardCharsets.ISO_8859_1;
            case 1: return end - body >= 2 && (tag[body] & 255) == 255 && (tag[body + 1] & 255) == 254
                    ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16;
            case 2: return StandardCharsets.UTF_16BE;
            case 3: return StandardCharsets.UTF_8;
            default: return null;
        }
    }

    private static int terminator(byte[] tag, int body, int end, int encoding) {
        int width = terminatorWidth(encoding);
        for (int i = body; i + width <= end; i += width) {
            if (tag[i] == 0 && (width == 1 || tag[i + 1] == 0)) return i;
        }
        return -1;
    }

    private static int terminatorWidth(int encoding) { return encoding == 1 || encoding == 2 ? 2 : 1; }

    private static int syncSafe(byte[] data, int at) {
        int result = 0;
        for (int i = 0; i < 4; i++) {
            int value = data[at + i] & 255;
            if (value >= 128) return -1;
            result = (result << 7) | value;
        }
        return result;
    }

    private static void skip(DataInputStream input, int size) throws IOException {
        while (size > 0) {
            int moved = input.skipBytes(size);
            if (moved == 0) { input.readByte(); moved = 1; }
            size -= moved;
        }
    }

    private static String ascii(byte[] bytes, int offset, int size) {
        return new String(bytes, offset, size, StandardCharsets.US_ASCII);
    }
}
