package org.rlplayer.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses bounded, local CUE sheets. Positions remain in CD frames (75 Hz). */
final class CueSheet {
    static final int MAX_BYTES = 512 * 1024;
    private static final Pattern FILE = Pattern.compile("^(?:\"([^\"]+)\"|(.+?))\\s+(\\S+)$");
    private static final Pattern TRACK = Pattern.compile("^(\\d{1,2})\\s+(\\S+)$");
    private static final Pattern INDEX = Pattern.compile("^01\\s+(\\d{1,5}):(\\d{2}):(\\d{2})$");
    private static final Pattern CODEPAGE = Pattern.compile("(?im)^\\s*REM\\s+CODEPAGE\\s+(\"?)(950|936|54936|BIG5|GBK)\\1\\s*$");

    String title = "", performer = "", albumArtist = "";
    int discNumber;
    final List<Source> sources = new ArrayList<>();

    static final class Source {
        final String file;
        final List<Track> tracks = new ArrayList<>();
        boolean malformed;

        Source(String file) { this.file = file; }

        boolean valid(long physicalMs) {
            if (malformed || tracks.isEmpty() || physicalMs <= 0) return false;
            Set<Integer> numbers = new HashSet<>();
            long previous = -1;
            for (Track track : tracks) {
                if (track.start75 <= previous || !numbers.add(track.number)
                        || millis(track.start75) >= physicalMs) return false;
                previous = track.start75;
            }
            return true;
        }
    }

    static final class Track {
        final int number;
        long start75 = -1;
        String title = "", performer = "";

        Track(int number) { this.number = number; }
    }

    static long millis(long cdFrames) { return cdFrames * 1000 / 75; }

    static CueSheet decode(byte[] bytes, Predicate<String> siblingMatches) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException(UiStrings.t("CUE 文件超过 512 KiB"));
        if (prefix(bytes, 0xef, 0xbb, 0xbf)) return parse(decode(bytes, 3, StandardCharsets.UTF_8));
        if (prefix(bytes, 0xff, 0xfe)) return parse(decode(bytes, 2, StandardCharsets.UTF_16LE));
        if (prefix(bytes, 0xfe, 0xff)) return parse(decode(bytes, 2, StandardCharsets.UTF_16BE));
        try { return parse(decode(bytes, 0, StandardCharsets.UTF_8)); }
        catch (CharacterCodingException legacy) {
            Matcher page = CODEPAGE.matcher(new String(bytes, StandardCharsets.ISO_8859_1));
            String[] encodings = page.find()
                    && ("950".equals(page.group(2)) || "BIG5".equalsIgnoreCase(page.group(2)))
                    ? new String[]{"Big5", "GB18030"} : new String[]{"GB18030", "Big5"};
            CueSheet best = null;
            long score = -1;
            for (String encoding : encodings) {
                try {
                    CueSheet decoded = parse(decode(bytes, 0, Charset.forName(encoding)));
                    long matched = decoded.sources.stream().filter(file -> !file.malformed
                            && siblingMatches.test(file.file)).count();
                    if (matched > score) { best = decoded; score = matched; }
                } catch (CharacterCodingException incompatible) { /* Try the other legacy encoding. */ }
            }
            if (best != null) return best;
            throw new IOException(UiStrings.t("无法识别 CUE 文本编码"), legacy);
        }
    }

    private static boolean prefix(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if ((bytes[i] & 255) != prefix[i]) return false;
        return true;
    }

    private static String decode(byte[] bytes, int offset, Charset encoding) throws CharacterCodingException {
        return encoding.newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
    }

    static CueSheet parse(String text) {
        CueSheet sheet = new CueSheet();
        Source source = null;
        Track track = null;
        boolean seenFile = false;
        Set<String> repeated = new HashSet<>();
        for (String raw : text.split("\\r\\n|\\r|\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            int commandEnd = 0;
            while (commandEnd < line.length() && !Character.isWhitespace(line.charAt(commandEnd))) commandEnd++;
            String command = line.substring(0, commandEnd).toUpperCase(Locale.ROOT);
            String argument = line.substring(commandEnd).trim();
            switch (command) {
                case "FILE": {
                    seenFile = true;
                    track = null;
                    source = null;
                    Matcher declared = FILE.matcher(argument);
                    if (!declared.matches()) break;
                    String file = declared.group(1) == null ? declared.group(2).trim() : declared.group(1);
                    if (!siblingAudio(file)) break;
                    source = new Source(file);
                    if (!repeated.add(file)) source.malformed = true;
                    sheet.sources.add(source);
                    break;
                }
                case "TRACK": {
                    track = null;
                    if (source == null) break;
                    Matcher declared = TRACK.matcher(argument);
                    if (!declared.matches() || !"AUDIO".equalsIgnoreCase(declared.group(2))
                            || Integer.parseInt(declared.group(1)) == 0 || source.tracks.size() >= 99) {
                        source.malformed = true;
                        break;
                    }
                    track = new Track(Integer.parseInt(declared.group(1)));
                    source.tracks.add(track);
                    break;
                }
                case "INDEX": {
                    if (track == null || !argument.matches("^01(?:\\s+.*)?$")) break;
                    Matcher index = INDEX.matcher(argument);
                    if (track.start75 >= 0 || !index.matches()) { source.malformed = true; break; }
                    int seconds = Integer.parseInt(index.group(2)), frame = Integer.parseInt(index.group(3));
                    if (seconds >= 60 || frame >= 75) { source.malformed = true; break; }
                    track.start75 = (Long.parseLong(index.group(1)) * 60 + seconds) * 75 + frame;
                    break;
                }
                case "TITLE":
                    if (track != null) track.title = value(argument);
                    else if (!seenFile || (source != null && source.tracks.isEmpty())) sheet.title = value(argument);
                    break;
                case "PERFORMER":
                    if (track != null) track.performer = value(argument);
                    else if (!seenFile || (source != null && source.tracks.isEmpty())) sheet.performer = value(argument);
                    break;
                case "REM":
                    String[] remark = argument.split("\\s+", 2);
                    if (track != null || remark.length != 2) break;
                    if ("ALBUMARTIST".equalsIgnoreCase(remark[0])) sheet.albumArtist = value(remark[1]);
                    if ("DISCNUMBER".equalsIgnoreCase(remark[0])) {
                        String number = value(remark[1]);
                        if (number.matches("[0-9]{1,3}")) sheet.discNumber = Integer.parseInt(number);
                    }
                    break;
                default: break;
            }
        }
        return sheet;
    }

    static boolean siblingAudio(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return !name.contains("/") && !name.contains("\\") && !name.contains(":") && name.indexOf('\0') < 0
                && (lower.endsWith(".wav") || lower.endsWith(".wave") || lower.endsWith(".flac")
                || lower.matches(".*\\.(ape|wv|alac|m4a|aiff|aif|tta)"));
    }

    private static String value(String text) {
        if (text.startsWith("\"") && text.endsWith("\"") && text.length() >= 2)
            return text.substring(1, text.length() - 1).trim();
        return text.trim();
    }
}
