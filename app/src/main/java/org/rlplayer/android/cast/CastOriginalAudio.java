package org.rlplayer.android.cast;

import org.rlplayer.android.UiStrings;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

final class CastOriginalAudio {
    private static final int ID3_LIMIT = 16 * 1024 * 1024;
    private static final int ATOM_LIMIT = 4096;
    private static final int[] MPEG1_BITRATES = {0,32,40,48,56,64,80,96,112,128,160,192,224,256,320};
    private static final int[] MPEG2_BITRATES = {0,8,16,24,32,40,48,56,64,80,96,112,128,144,160};
    private static final int[] MPEG1_RATES = {44100,48000,32000};

    private CastOriginalAudio() {}

    static String detect(ContentResolver resolver, Uri uri, long length, byte[] prefix) throws IOException {
        if (type(prefix, 4).equals("ftyp")
                || type(prefix, 4).equals("free") || type(prefix, 4).equals("wide")
                || type(prefix, 4).equals("mdat") || type(prefix, 4).equals("moov")) {
            return mp4(resolver, uri, length);
        }
        if ((prefix[0] & 0xff) != 0xff && !type(prefix, 0).startsWith("ID3")) return "";
        try (AssetFileDescriptor descriptor = resolver.openAssetFileDescriptor(uri,"r")) {
            if (descriptor == null) return "";
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(descriptor.createInputStream()))) {
                return elementary(in,length);
            }
        } catch (EOFException invalid) { return ""; }
    }

    static String elementary(DataInputStream in, long length) throws IOException {
        long remaining = skipTags(in, length);
        byte[] first = new byte[7];
        in.readFully(first);
        int aac = adts(first);
        int mpeg = mp3(first);
        int bytes = aac > 0 ? aac : mpeg;
        if (bytes < 7 || remaining - bytes < 7) return "";
        skip(in, bytes - first.length);
        byte[] next = new byte[7];
        in.readFully(next);
        if (aac > 0) {
            int last = adts(next);
            return last > 0 && last <= remaining - bytes
                    && (first[2] & 0xfc) == (next[2] & 0xfc)
                    && (first[2] & 1) == (next[2] & 1)
                    && (first[3] & 0xc0) == (next[3] & 0xc0) ? ".aac" : "";
        }
        int last = mp3(next);
        return last > 0 && last <= remaining - bytes && (first[1] & 0xfe) == (next[1] & 0xfe)
                && (first[2] & 12) == (next[2] & 12) ? ".mp3" : "";
    }

    private static long skipTags(DataInputStream in, long length) throws IOException {
        byte[] tag = new byte[10];
        long total = 0;
        for (int i = 0; i < 4; i++) {
            in.mark(tag.length);
            in.readFully(tag);
            if (tag[0] != 'I' || tag[1] != 'D' || tag[2] != '3') {
                in.reset();
                return length - total;
            }
            int version = tag[3] & 0xff;
            if (version < 2 || version > 4) throw new IOException(UiStrings.t("无法验证 ID3 标记"));
            int bytes = 0;
            for (int index = 6; index < 10; index++) {
                if (tag[index] < 0) throw new IOException(UiStrings.t("无效的 ID3 标记长度"));
                bytes = (bytes << 7) | tag[index];
            }
            if (version == 4 && (tag[5] & 0x10) != 0) bytes += 10;
            total += tag.length + bytes;
            if (total > ID3_LIMIT || total + 14 > length) throw new IOException(UiStrings.t("ID3 标记过长或文件不完整"));
            skip(in, bytes);
        }
        throw new IOException(UiStrings.t("ID3 标记层数过多"));
    }

    private static void skip(DataInputStream in, int bytes) throws IOException {
        while (bytes > 0) {
            int skipped = in.skipBytes(bytes);
            if (skipped == 0) { in.readByte(); skipped = 1; }
            bytes -= skipped;
        }
    }

    private static int adts(byte[] h) {
        if ((h[0] & 255) != 255 || (h[1] & 0xf6) != 0xf0 || (h[2] >> 2 & 15) >= 13) return -1;
        int size = ((h[3] & 3) << 11) | ((h[4] & 255) << 3) | ((h[5] & 0xe0) >> 5);
        return size > ((h[1] & 1) == 0 ? 9 : 7) ? size : -1;
    }

    private static int mp3(byte[] h) {
        int version = h[1] >> 3 & 3;
        int layer = h[1] >> 1 & 3;
        int index = h[2] >> 4 & 15;
        int rateIndex = h[2] >> 2 & 3;
        if ((h[0] & 255) != 255 || (h[1] & 0xe0) != 0xe0 || layer != 1 || version == 1
                || index == 0 || index == 15 || rateIndex == 3) return -1;
        int hz = MPEG1_RATES[rateIndex] / (version == 3 ? 1 : version == 2 ? 2 : 4);
        return ((version == 3 ? 144000 * MPEG1_BITRATES[index] : 72000 * MPEG2_BITRATES[index]) / hz)
                + (h[2] >> 1 & 1);
    }

    private static String type(byte[] bytes, int offset) {
        return new String(bytes, offset, 4, StandardCharsets.US_ASCII);
    }

    private static String mp4(ContentResolver resolver, Uri uri, long length) throws IOException {
        try (AssetFileDescriptor asset = resolver.openAssetFileDescriptor(uri,"r")) {
            if (asset == null) return "";
            try (FileInputStream source = asset.createInputStream()) {
                int formats = mp4AudioTracks(source.getChannel(), asset.getStartOffset(), length);
                return formats == 0 ? "" : ".m4a";
            }
        }
    }

    // The container structure rules can be checked without loading Android codecs.
    static int mp4AudioTracks(FileChannel channel, long base, long length) throws IOException {
        Atoms atoms = new Atoms(channel, base);
        Atom movie = atoms.find(0,length,"moov");
        Atom payload = atoms.find(0,length,"mdat");
        if (movie == null || payload == null || payload.end == payload.data) return 0;
        boolean aac = false, alac = false;
        for (long cursor = movie.data; cursor < movie.end;) {
            Atom track = atoms.at(cursor,movie.end);
            cursor = track.end;
            if (!track.type.equals("trak")) continue;
            Atom media = atoms.find(track.data,track.end,"mdia");
            if (media == null) continue;
            Atom handler = atoms.find(media.data,media.end,"hdlr");
            if (handler == null || handler.end - handler.data < 12) continue;
            String kind = type(atoms.read(handler.data + 8,4).array(),0);
            if (kind.equals("vide")) throw new IOException(UiStrings.t("所选 MP4 含有视频轨道，不能作为音频投放"));
            if (!kind.equals("soun")) continue;
            Atom info = atoms.find(media.data,media.end,"minf");
            Atom table = info == null ? null : atoms.find(info.data,info.end,"stbl");
            if (table == null || !firstSampleInData(atoms, table, length)) continue;
            Atom map = atoms.find(table.data,table.end,"stsc");
            if (map == null || map.end-map.data < 20 || atoms.read(map.data+4,4).getInt() == 0
                    || atoms.read(map.data+8,4).getInt() != 1 || atoms.read(map.data+12,4).getInt() == 0)
                continue;
            long entryInUse = Integer.toUnsignedLong(atoms.read(map.data+16,4).getInt());
            Atom description = atoms.find(table.data,table.end,"stsd");
            if (description == null || description.end - description.data < 16) continue;
            long count = Integer.toUnsignedLong(atoms.read(description.data+4,4).getInt());
            long item = description.data + 8;
            if (count == 0 || count > 64 || entryInUse == 0 || entryInUse > count) continue;
            for (long n = 0; n < count; n++) {
                Atom entry = atoms.at(item,description.end);
                item = entry.end;
                if (n + 1 != entryInUse || entry.end - entry.data < 28) continue;
                if (entry.type.equals("alac")) {
                    Atom config = atoms.find(entry.data+28,entry.end,"alac");
                    if (config != null && config.end - config.data >= 24) alac = true;
                }
                if (entry.type.equals("mp4a") && hasAacConfig(atoms,entry)) aac = true;
            }
        }
        return (aac ? 1 : 0) | (alac ? 2 : 0);
    }

    private static boolean firstSampleInData(Atoms atoms, Atom table, long length) throws IOException {
        Atom sizes = atoms.find(table.data,table.end,"stsz");
        if (sizes == null) sizes = atoms.find(table.data,table.end,"stz2");
        if (sizes == null || sizes.end - sizes.data < 12 || atoms.read(sizes.data+8,4).getInt() == 0)
            return false;
        long bytes;
        if (sizes.type.equals("stsz")) {
            bytes = Integer.toUnsignedLong(atoms.read(sizes.data+4,4).getInt());
            if (bytes == 0 && sizes.end - sizes.data >= 16)
                bytes = Integer.toUnsignedLong(atoms.read(sizes.data+12,4).getInt());
        } else {
            int field = atoms.read(sizes.data+7,1).get() & 255;
            if (sizes.end - sizes.data <= 12) return false;
            if (field == 4) bytes = (atoms.read(sizes.data+12,1).get() & 255) >>> 4;
            else if (field == 8) bytes = atoms.read(sizes.data+12,1).get() & 255;
            else if (field == 16 && sizes.end - sizes.data >= 14)
                bytes = Short.toUnsignedInt(atoms.read(sizes.data+12,2).getShort());
            else return false;
        }
        if (bytes <= 0) return false;
        Atom chunks = atoms.find(table.data,table.end,"stco");
        if (chunks == null) chunks = atoms.find(table.data,table.end,"co64");
        if (chunks == null) return false;
        int width = chunks.type.equals("stco") ? 4 : 8;
        if (chunks.end-chunks.data < 8 + width || atoms.read(chunks.data+4,4).getInt() == 0) return false;
        ByteBuffer first = atoms.read(chunks.data+8,width);
        long offset = width == 4 ? Integer.toUnsignedLong(first.getInt()) : first.getLong();
        if (offset < 0 || offset > length || bytes > length-offset) return false;
        for (long pos=0; pos<length;) {
            Atom box = atoms.at(pos,length);
            if (box.type.equals("mdat") && offset >= box.data && offset+bytes <= box.end) return true;
            pos = box.end;
        }
        return false;
    }

    private static boolean hasAacConfig(Atoms atoms, Atom entry) throws IOException {
        int version = Short.toUnsignedInt(atoms.read(entry.data + 8, 2).getShort());
        int descriptionBytes = version == 0 ? 28 : version == 1 ? 44 : version == 2 ? 64 : -1;
        if (descriptionBytes < 0 || entry.end - entry.data < descriptionBytes + 8) return false;
        long children = entry.data + descriptionBytes;
        Atom config = atoms.find(children, entry.end, "esds");
        if (config == null) {
            Atom wave = atoms.find(children, entry.end, "wave");
            if (wave != null) config = atoms.find(wave.data, wave.end, "esds");
        }
        if (config == null || config.end - config.data <= 4 || config.end - config.data > 1024) return false;
        ByteBuffer bytes = atoms.read(config.data+4, (int)(config.end-config.data-4));
        ByteBuffer stream = descriptor(bytes, 3);
        if (stream == null || stream.remaining() < 3) return false;
        stream.getShort();
        int flags = stream.get() & 255;
        if ((flags & 128) != 0 && !advance(stream, 2)) return false;
        if ((flags & 64) != 0 && (!stream.hasRemaining() || !advance(stream, stream.get() & 255))) return false;
        if ((flags & 32) != 0 && !advance(stream, 2)) return false;
        ByteBuffer decoder = descriptor(stream, 4);
        if (decoder == null || decoder.remaining() < 13) return false;
        int object = decoder.get() & 255;
        if (object != 0x40 && object != 0x66 && object != 0x67 && object != 0x68) return false;
        int streamType = decoder.get() & 255;
        if ((streamType >> 2) != 5 || !advance(decoder, 11)) return false;
        ByteBuffer specific = descriptor(decoder, 5);
        if (specific == null || specific.remaining() < 2) return false;
        int first = specific.get() & 255;
        int second = specific.get() & 255;
        int profile = first >> 3;
        if (profile == 31) profile = 32 + ((first & 7) << 3) + (second >> 5);
        switch (profile) {
            case 1: case 2: case 3: case 4: case 5: case 6: case 17:
            case 19: case 20: case 23: case 29: case 39: return true;
            default: return false;
        }
    }

    // ISO MPEG-4 descriptors store length in one to four 7-bit groups.
    private static ByteBuffer descriptor(ByteBuffer source, int tag) {
        if (source.remaining() < 2 || (source.get() & 255) != tag) return null;
        int length = 0;
        for (int i = 0; i < 4 && source.hasRemaining(); i++) {
            int part = source.get() & 255;
            length = (length << 7) | (part & 127);
            if ((part & 128) != 0) continue;
            if (length > source.remaining()) return null;
            ByteBuffer body = source.slice();
            body.limit(length);
            return body;
        }
        return null;
    }

    private static boolean advance(ByteBuffer bytes, int count) {
        if (count > bytes.remaining()) return false;
        bytes.position(bytes.position()+count);
        return true;
    }

    private static final class Atom {
        final long data, end;
        final String type;
        Atom(long data, long end, String type) { this.data = data; this.end = end; this.type = type; }
    }

    private static final class Atoms {
        final FileChannel channel;
        final long base;
        int count;
        Atoms(FileChannel channel, long base) { this.channel = channel; this.base = base; }

        ByteBuffer read(long offset, int length) throws IOException {
            if (offset < 0 || length > Long.MAX_VALUE - base - offset) throw new IOException(UiStrings.t("MP4 音频偏移无效"));
            ByteBuffer bytes = ByteBuffer.allocate(length);
            while (bytes.hasRemaining()) {
                if (channel.read(bytes,base+offset+bytes.position()) <= 0) throw new EOFException(UiStrings.t("MP4 文件不完整"));
            }
            return (ByteBuffer) bytes.flip();
        }

        Atom at(long offset, long end) throws IOException {
            if (++count > ATOM_LIMIT || end - offset < 8) throw new IOException(UiStrings.t("MP4 容器结构无效"));
            ByteBuffer header = read(offset,8);
            long size = Integer.toUnsignedLong(header.getInt());
            String kind = type(header.array(),4);
            int head = size == 1 ? 16 : 8;
            if (size == 1) {
                if (end - offset < head) throw new EOFException(UiStrings.t("MP4 扩展长度不完整"));
                size = read(offset+8,8).getLong();
            } else if (size == 0) size = end - offset;
            if (size < head || size > end-offset) throw new IOException(UiStrings.t("MP4 容器长度超出文件"));
            return new Atom(offset+head,offset+size,kind);
        }

        Atom find(long start, long end, String type) throws IOException {
            for (long offset = start; offset < end;) {
                Atom atom = at(offset,end);
                if (type.equals(atom.type)) return atom;
                offset = atom.end;
            }
            return null;
        }
    }
}
