package org.rlplayer.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

final class WaveMetadata {
    private static final int TAG_LIMIT = 13 * 1024 * 1024;
    private static final int IMAGE_LIMIT = 12 * 1024 * 1024;
    private static final int TEXT_LIMIT = 16 * 1024;
    private static final int MAX_CHUNKS = 16384;
    final Map<String, String> id3 = new HashMap<>(), info = new HashMap<>();
    int sampleRate, bits;
    long duration;
    boolean complete;
    String lyrics = "";
    byte[] front, other;

    static WaveMetadata read(FileChannel channel, long start, long length) throws IOException {
        long size = channel.size();
        if (start < 0 || start > size) return null;
        long available = length < 0 ? size - start : Math.min(size - start, length);
        if (available < 12) return null;
        byte[] header = bytes(channel, start, 12);
        if (!four(header, 0).equals("RIFF") || !four(header, 8).equals("WAVE")) return null;
        long riff = little(header, 4);
        if (riff < 4) return null;
        long end = Math.min(available, 8 + riff);
        WaveMetadata result = new WaveMetadata();
        long dataBytes = -1;
        int alignment = 0;
        long tagBudget = 2L * TAG_LIMIT;
        long at = 12;
        for (int count = 0; at + 8 <= end && count < MAX_CHUNKS; ++count) {
            if (Thread.currentThread().isInterrupted()) break;
            byte[] chunk = bytes(channel, start + at, 8);
            String name = four(chunk, 0);
            long body = at + 8, n = little(chunk, 4);
            if (n + (n & 1) > end - body) break;
            if (name.equals("fmt ") && n >= 16 && result.sampleRate == 0) {
                byte[] fmt = bytes(channel, start + body, 16);
                long rate = little(fmt, 4);
                int kind = shortLe(fmt, 0);
                int channels = shortLe(fmt, 2);
                if (rate > 0 && rate <= 10_000_000 && channels > 0) {
                    result.sampleRate = (int) rate;
                    result.bits = shortLe(fmt, 14);
                    if (kind == 1 || kind == 3 || kind == 0xfffe) alignment = shortLe(fmt, 12);
                }
            } else if (name.equals("data") && dataBytes < 0) {
                dataBytes = n;
            } else if (name.equalsIgnoreCase("id3 ") && n >= 10 && n <= TAG_LIMIT && n <= tagBudget) {
                byte[] tagHeader = bytes(channel, start + body, 10);
                int tagSize = syncSafe(tagHeader, 6);
                if (tagSize > 0 && tagSize <= n - 10 && four(tagHeader, 0).startsWith("ID3")) {
                    tagBudget -= tagSize + 10L;
                    result.parseId3(tagHeader, bytes(channel, start + body + 10, tagSize));
                }
            } else if (name.equals("LIST") && n >= 4 && n <= 128 * 1024 && n <= tagBudget) {
                tagBudget -= n;
                result.parseInfo(bytes(channel, start + body, (int)n));
            }
            at = body + n + (n & 1);
        }
        if (dataBytes >= 0 && alignment > 0 && result.sampleRate > 0)
            result.duration = (dataBytes / alignment) * 1000 / result.sampleRate;
        result.complete = at == 8 + riff && dataBytes >= 0 && result.sampleRate > 0;
        return result;
    }

    private void parseId3(byte[] header, byte[] tag) {
        int version = header[3] & 255, flags = header[5] & 255;
        if ((version != 3 && version != 4) || (flags & (version == 3 ? 0x1f : 0x0f)) != 0) return;
        if (version == 3 && (flags & 0x80) != 0) tag = unsynchronize(tag, 0, tag.length);
        int at = 0;
        if ((flags & 0x40) != 0) {
            if (tag.length < 4) return;
            long extended = version == 3 ? big(tag, 0) + 4 : syncSafe(tag, 0);
            if (extended < (version == 3 ? 10 : 6) || extended > tag.length) return;
            at = (int)extended;
        }
        for (int frames = 0; at + 10 <= tag.length && frames < MAX_CHUNKS; ++frames) {
            if (Thread.currentThread().isInterrupted()) return;
            String frame = four(tag, at);
            if (!frameId(tag, at)) break;
            long count = version == 3 ? big(tag, at + 4) : syncSafe(tag, at + 4);
            int formatFlags = tag[at + 9] & 255;
            at += 10;
            if (count < 0 || count > tag.length - at) break;
            int end = at + (int)count;
            if (count != 0 && (version == 3 ? (formatFlags & ~0x20) == 0 : (formatFlags & ~0x43) == 0)) {
                boolean grouped = (formatFlags & (version == 3 ? 0x20 : 0x40)) != 0;
                int prefixes = (grouped ? 1 : 0) + (version == 4 && (formatFlags & 1) != 0 ? 4 : 0);
                boolean image = frame.equals("APIC");
                boolean lyric = MetadataLyricsTags.lyricFrame(frame);
                if (at + prefixes < end && (image || lyric || textFrame(frame)) && (image || lyric || end - at <= TEXT_LIMIT)) {
                    if (version == 4 && ((flags & 0x80) != 0 || (formatFlags & 2) != 0)) {
                        byte[] decoded = unsynchronize(tag, at, end);
                        parseFrame(frame, decoded, prefixes, decoded.length);
                    } else parseFrame(frame, tag, at + prefixes, end);
                }
            }
            at = end;
        }
    }

    private void parseFrame(String frame, byte[] data, int start, int end) {
        if (start >= end) return;
        int encoding = data[start] & 255;
        if (encoding > 3) return;
        if (MetadataLyricsTags.lyricFrame(frame)) {
            String candidate = MetadataLyricsTags.lyricFrame(frame, data, start, end - start);
            LocalLyrics parsed = LocalLyrics.parse(candidate);
            if (parsed.hasBody() && (lyrics.isEmpty() || parsed.timed && !LocalLyrics.parse(lyrics).timed)) lyrics = candidate;
            return;
        }
        if (!frame.equals("APIC")) {
            if (id3.containsKey(frame)) return;
            int textEnd = terminator(data, start + 1, end, encoding);
            String value = text(data, start + 1, textEnd < 0 ? end : textEnd, encoding);
            if (!value.isEmpty()) id3.put(frame, value);
            return;
        }
        int mimeEnd = terminator(data, start + 1, end, 0);
        if (mimeEnd < 0 || mimeEnd + 2 >= end || mimeEnd - start > 120) return;
        int kind = data[mimeEnd + 1] & 255;
        if (kind == 3 ? front != null : other != null) return;
        int descEnd = terminator(data, mimeEnd + 2, end, encoding);
        if (descEnd < 0) return;
        int first = descEnd + (encoding == 1 || encoding == 2 ? 2 : 1);
        if (end - first > IMAGE_LIMIT || !imageHeader(data, first, end)) return;
        if (kind == 3) front = Arrays.copyOfRange(data, first, end);
        else other = Arrays.copyOfRange(data, first, end);
    }

    private static boolean imageHeader(byte[] data, int at, int end) {
        if (end - at < 12) return false;
        String magic = four(data, at);
        return ((data[at] & 255) == 0xff && (data[at + 1] & 255) == 0xd8 && (data[at + 2] & 255) == 0xff)
                || ((data[at] & 255) == 0x89 && magic.substring(1).equals("PNG"))
                || magic.equals("GIF8") || (magic.equals("RIFF") && four(data, at + 8).equals("WEBP"))
                || magic.startsWith("BM");
    }

    private void parseInfo(byte[] list) {
        if (!four(list, 0).equals("INFO")) return;
        for (int at = 4; at + 8 <= list.length;) {
            String chunk = four(list, at);
            long length = little(list, at + 4);
            at += 8;
            if (length > list.length - at) break;
            String frame;
            switch (chunk) {
                case "INAM": frame = "TIT2"; break;
                case "IART": frame = "TPE1"; break;
                case "IPRD": frame = "TALB"; break;
                case "ITRK": frame = "TRCK"; break;
                case "ICRD": frame = "TDRC"; break;
                case "IGNR": frame = "TCON"; break;
                default: frame = "";
            }
            if (!frame.isEmpty() && length <= TEXT_LIMIT && !info.containsKey(frame)) {
                int end = at + (int)length;
                int zero = terminator(list, at, end, 0);
                // INFO has no encoding marker. Accept ASCII or strict UTF-8,
                // leaving ambiguous legacy bytes to platform metadata.
                String value = text(list, at, zero < 0 ? end : zero, 3);
                if (!value.isEmpty()) info.put(frame, value);
            }
            at += (int)(length + (length & 1));
        }
    }

    private static boolean textFrame(String frame) {
        return frame.equals("TIT2") || frame.equals("TPE1") || frame.equals("TALB") || frame.equals("TPE2")
                || frame.equals("TRCK") || frame.equals("TPOS") || frame.equals("TCMP")
                || frame.equals("TDRC") || frame.equals("TYER") || frame.equals("TCON");
    }

    private static String text(byte[] data, int from, int end, int encoding) {
        if (end <= from) return "";
        Charset charset;
        switch (encoding) {
            case 0: charset = StandardCharsets.ISO_8859_1; break;
            case 1:
                if (end - from < 2 || !(((data[from] & 255) == 0xfe && (data[from + 1] & 255) == 0xff)
                        || ((data[from] & 255) == 0xff && (data[from + 1] & 255) == 0xfe))) return "";
                charset = StandardCharsets.UTF_16;
                break;
            case 2: charset = StandardCharsets.UTF_16BE; break;
            case 3: charset = StandardCharsets.UTF_8; break;
            default: return "";
        }
        if (encoding == 0) {
            String utf8 = text(data, from, end, 3);
            if (!utf8.isEmpty()) return utf8;
        }
        try {
            String text = charset.newDecoder().decode(ByteBuffer.wrap(data, from, end - from)).toString().trim();
            if (text.startsWith("\uFEFF")) text = text.substring(1).trim();
            if (text.codePoints().anyMatch(p -> p == 0xfffd || Character.isISOControl(p))) return "";
            return text;
        } catch (CharacterCodingException malformed) {
            return "";
        }
    }

    private static int terminator(byte[] data, int from, int end, int encoding) {
        int width = encoding == 1 || encoding == 2 ? 2 : 1;
        for (int at = from; at + width <= end; at += width)
            if (data[at] == 0 && (width == 1 || data[at + 1] == 0)) return at;
        return -1;
    }

    private static byte[] unsynchronize(byte[] data, int from, int end) {
        byte[] decoded = new byte[end - from];
        int count = 0;
        for (int at = from; at < end; ++at) {
            decoded[count++] = data[at];
            if ((data[at] & 255) == 0xff && at + 1 < end && data[at + 1] == 0) ++at;
        }
        return Arrays.copyOf(decoded, count);
    }

    private static boolean frameId(byte[] data, int from) {
        for (int i = from; i < from + 4; ++i) {
            int value = data[i];
            if (!(value >= 'A' && value <= 'Z') && !(value >= '0' && value <= '9')) return false;
        }
        return true;
    }

    private static long big(byte[] data, int at) {
        return Integer.toUnsignedLong(ByteBuffer.wrap(data, at, 4).getInt());
    }

    private static long little(byte[] data, int at) {
        return Integer.toUnsignedLong(Integer.reverseBytes((int)big(data, at)));
    }

    private static int shortLe(byte[] data, int at) {
        return (data[at] & 255) | ((data[at + 1] & 255) << 8);
    }

    private static int syncSafe(byte[] data, int at) {
        int value = 0;
        for (int i = at; i < at + 4; ++i) {
            if (data[i] < 0) return -1;
            value = (value << 7) | data[i];
        }
        return value;
    }

    private static String four(byte[] data, int at) {
        return new String(data, at, 4, StandardCharsets.US_ASCII);
    }

    private static byte[] bytes(FileChannel channel, long offset, int size) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(size);
        while (data.hasRemaining())
            if (channel.read(data, offset + data.position()) <= 0) throw new IOException("WAV 元数据读取不完整");
        return data.array();
    }
}
