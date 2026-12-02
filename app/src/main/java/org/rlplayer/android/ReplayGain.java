package org.rlplayer.android;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

final class ReplayGain {
    static final String KEY = "replayGain";
    static final String OFF = "off", TRACK = "track", ALBUM = "album";
    private static final int MAX_TAG_BYTES = 8 * 1024 * 1024;

    static String mode(JSONObject effects) {
        String mode = effects.optString(KEY);
        return TRACK.equals(mode) || ALBUM.equals(mode) ? mode : OFF;
    }

    static final class Adjustment {
        final double db;
        final String peak;
        Adjustment(double db, String peak) { this.db = db; this.peak = peak; }
    }

    static Adjustment read(Context context, Uri source, String mode, double additionalGain) {
        if (OFF.equals(mode)) return null;
        try (AssetFileDescriptor file = context.getContentResolver().openAssetFileDescriptor(source, "r")) {
            if (file == null) return null;
            try (InputStream stream = file.createInputStream()) {
                return calculate(tags(stream), mode, additionalGain);
            }
        } catch (IOException | RuntimeException unreadable) { return null; }
    }

    static JSONObject playback(Context context, MusicLibrary.Track track, JSONObject effects, int dsd) throws org.json.JSONException {
        String mode = mode(effects);
        if (OFF.equals(mode) || dsd != 0 || track.sourceDsdRate > 0
                || "bit_perfect".equals(effects.optString("playbackMode"))) return effects;
        double preamp = effects.optDouble("eqPreampDb", 0);
        JSONObject headphone = effects.optJSONObject("headphoneEq");
        double hp = headphone != null && headphone.optBoolean("enabled")
                ? headphone.optDouble("eqPreampDb", 0) : 0;
        double volume = effects.optDouble("volumeDb", 0), headroom = effects.optDouble("headroomDb", 0);
        Adjustment adjustment = read(context, track.uri, mode, preamp + hp + volume - headroom);
        if (adjustment == null) return effects;
        double correctedPreamp = Math.min(24, Math.max(-60 - volume + headroom - 24, preamp + adjustment.db));
        correctedPreamp = Math.max(-60, correctedPreamp);
        return new JSONObject(effects.toString()).put("eqPreampDb", correctedPreamp)
                .put("replayGainAppliedDb", correctedPreamp - preamp).put("replayGainPeak", adjustment.peak);
    }

    static Adjustment calculate(Map<String, String> metadata, String mode, double additionalGain) {
        if (!(TRACK.equals(mode) || ALBUM.equals(mode)) || !Double.isFinite(additionalGain)) return null;
        String prefix = "REPLAYGAIN_" + mode.toUpperCase(Locale.ROOT) + "_";
        double gain = number(metadata.get(prefix + "GAIN"));
        if (!Double.isFinite(gain) || gain < -60 || gain > 24) return null;
        double peak = number(metadata.get(prefix + "TRUE_PEAK"));
        String peakType = "true_peak";
        if (!(peak > 0 && peak <= 64)) {
            peak = number(metadata.get(prefix + "PEAK"));
            peakType = "tagged_peak";
        }
        if (!(peak > 0 && peak <= 64)) return gain <= 0 ? new Adjustment(gain, "missing") : null;
        // Keep one dB of margin below the tagged peak. Album mode uses the same ceiling for every track.
        double ceiling = -1.0 - 20 * Math.log10(peak) - Math.max(0, additionalGain);
        return new Adjustment(Math.max(-60, Math.min(gain, ceiling)), peakType);
    }

    static Map<String, String> tags(InputStream file) throws IOException {
        DataInputStream input = new DataInputStream(new java.io.BufferedInputStream(file));
        Map<String, String> data = new HashMap<>();
        byte[] magic = new byte[4];
        input.readFully(magic);
        String type = ascii(magic, 0, 4);
        if ("fLaC".equals(type)) parseFlac(input, data);
        else if (type.startsWith("ID3")) parseId3(input, magic[3] & 255, data);
        else if ("RIFF".equals(type)) parseWav(input, data);
        return data;
    }

    private static void parseFlac(DataInputStream input, Map<String, String> data) throws IOException {
        int scanned = 0;
        while (!Thread.currentThread().isInterrupted()) {
            int header = input.readUnsignedByte();
            int size = (input.readUnsignedByte() << 16) | input.readUnsignedShort();
            scanned += 4 + size;
            if (scanned > MAX_TAG_BYTES) return;
            if ((header & 127) == 4) {
                byte[] bytes = new byte[size];
                input.readFully(bytes);
                parseComments(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), data);
                return;
            }
            skip(input, size);
            if ((header & 128) != 0) return;
        }
    }

    private static void parseComments(ByteBuffer comments, Map<String, String> data) {
        if (comments.remaining() < 4) return;
        int vendor = comments.getInt();
        if (vendor < 0 || vendor > comments.remaining() - 4) return;
        comments.position(comments.position() + vendor);
        int count = comments.getInt();
        for (int i = 0; i < count && comments.remaining() >= 4; ++i) {
            int size = comments.getInt();
            if (size < 0 || size > comments.remaining()) return;
            int next = comments.position() + size;
            if (size <= 320) {
                byte[] text = new byte[size];
                comments.get(text);
                String value = new String(text, StandardCharsets.UTF_8);
                int split = value.indexOf('=');
                if (split > 0) store(data, value.substring(0, split), value.substring(split + 1));
            }
            comments.position(next);
        }
    }

    private static void parseWav(DataInputStream input, Map<String, String> data) throws IOException {
        long remaining = Integer.toUnsignedLong(Integer.reverseBytes(input.readInt())) - 4;
        byte[] name = new byte[4];
        input.readFully(name);
        if (!"WAVE".equals(ascii(name, 0, 4))) return;
        for (int chunk = 0; chunk < 128 && remaining >= 8 && !Thread.currentThread().isInterrupted(); ++chunk) {
            input.readFully(name);
            long size = Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()));
            long aligned = size + (size & 1);
            remaining -= 8;
            if (aligned > remaining) return;
            String kind = ascii(name, 0, 4);
            if ("id3 ".equalsIgnoreCase(kind) && size >= 10 && size <= MAX_TAG_BYTES) {
                byte[] block = new byte[(int) size];
                input.readFully(block);
                try (DataInputStream body = new DataInputStream(new java.io.ByteArrayInputStream(block))) {
                    body.readFully(name);
                    if (ascii(name, 0, 3).equals("ID3")) parseId3(body, name[3] & 255, data);
                }
                return;
            }
            skip(input, aligned);
            remaining -= aligned;
        }
    }

    private static void parseId3(DataInputStream input, int version, Map<String, String> data) throws IOException {
        if (version != 3 && version != 4) return;
        input.readUnsignedByte();
        int flags = input.readUnsignedByte();
        int size = syncSafe(input.readInt());
        if ((flags & 192) != 0 || size <= 0 || size > MAX_TAG_BYTES) return;
        byte[] tag = new byte[size];
        input.readFully(tag);
        ByteBuffer bytes = ByteBuffer.wrap(tag);
        for (int at = 0; at + 10 <= tag.length;) {
            String name = ascii(tag, at, 4);
            int frame = version == 4 ? syncSafe(bytes.getInt(at + 4)) : bytes.getInt(at + 4);
            int frameFlags = Byte.toUnsignedInt(tag[at + 9]);
            at += 10;
            if (frame <= 0 || frame > size - at) return;
            if ("TXXX".equals(name) && frameFlags == 0 && frame > 1 && frame <= 512) {
                int encoding = Byte.toUnsignedInt(tag[at]);
                Charset charset = encoding == 0 ? StandardCharsets.ISO_8859_1 : encoding == 1 ? StandardCharsets.UTF_16
                        : encoding == 2 ? StandardCharsets.UTF_16BE : encoding == 3 ? StandardCharsets.UTF_8 : null;
                if (charset != null) {
                    String field = new String(tag, at + 1, frame - 1, charset);
                    int split = field.indexOf(0);
                    if (split > 0) store(data, field.substring(0, split), field.substring(split + 1).replace("\uFEFF", ""));
                }
            }
            at += frame;
        }
    }

    private static void store(Map<String, String> data, String key, String value) {
        String canonical = key.trim().toUpperCase(Locale.ROOT);
        if (canonical.matches("REPLAYGAIN_(TRACK|ALBUM)_(GAIN|PEAK|TRUE_PEAK)")) data.putIfAbsent(canonical, value.trim());
    }

    private static int syncSafe(int packed) {
        if ((packed & 0x80808080) != 0) return -1;
        return ((packed >>> 24) << 21) | (((packed >>> 16) & 127) << 14)
                | (((packed >>> 8) & 127) << 7) | (packed & 127);
    }

    private static double number(String field) {
        if (field == null) return Double.NaN;
        String value = field.trim().replaceFirst("(?i)\\s*dB$", "");
        if (!value.matches("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)")) return Double.NaN;
        try { return Double.parseDouble(value); }
        catch (NumberFormatException invalid) { return Double.NaN; }
    }

    private static void skip(DataInputStream input, long bytes) throws IOException {
        while (bytes > 0) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            long count = input.skip(bytes);
            if (count == 0) {
                input.readByte();
                count = 1;
            }
            bytes -= count;
        }
    }

    private static String ascii(byte[] value, int offset, int length) {
        return new String(value, offset, length, StandardCharsets.US_ASCII);
    }
}
