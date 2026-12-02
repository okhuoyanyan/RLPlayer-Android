package org.rlplayer.android;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class LocalLyrics {
    private static final Pattern OFFSET = Pattern.compile("^\\s*\\[offset:\\s*([+-]?[0-9]+)\\s*\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern STAMP = Pattern.compile("\\[([0-9]{1,3}):([0-9]{1,2})(?:[.:]([0-9]{1,3}))?\\]");
    private static final Pattern WORD_STAMP = Pattern.compile("<([0-9]{1,3}):([0-9]{1,2})(?:[.:]([0-9]{1,3}))?>");
    private static final Pattern TAG = Pattern.compile("^\\s*\\[[a-zA-Z][a-zA-Z0-9_-]*:[^\\]]*\\]\\s*");
    private static final Pattern CREDIT = Pattern.compile("^(?:(?:作[词詞]作曲|作[词詞]|作曲|[词詞]曲|[词詞]|曲|[编編]曲|歌手|原唱|演唱|[制製]作人?|混音[师師]?|[录錄]音[师師]?|[监監][制製]|版[权權]|版[权權]所有|歌[词詞]|artist|lyrics by|written by|composed by|arranged by|produced by|composer|lyricist|copyright)\\s*:|歌[词詞](?:来源|來源|提供))");
    private static final Pattern NOTICE = Pattern.compile("(?:[此本该該]歌曲[为為]?|[此本]曲[为為]?|thissongis|thistrackis)?"
            + "(?:(?:(?:未|没有|沒有)填[词詞]的)?[纯純]音[乐樂](?:[请請]您?[欣][赏賞])?"
            + "|(?:[无無]|没有|沒有)(?:填[词詞]|歌[词詞])(?:[请請]您?欣[赏賞])?"
            + "|(?:[暂暫]无|暫無|暂时没有|暫時沒有)歌[词詞](?:[请請]您?欣[赏賞])?"
            + "|instrumental(?:version|only|nolyrics(?:available)?)?|nolyrics(?:available)?|lyricsnotavailable"
            + "|インスト(?:曲です)?|オフボーカル)");
    private static final Pattern NON_WORDS = Pattern.compile("[^\\p{L}\\p{N}]+");

    static final class Line {
        final long timeMs;
        final String text;
        final List<Word> words;
        Line(long timeMs, String text) { this(timeMs, text, Collections.emptyList()); }
        Line(long timeMs, String text, List<Word> words) {
            this.timeMs = timeMs;
            this.text = text;
            this.words = Collections.unmodifiableList(words);
        }

        Word wordAt(long positionMs) {
            for (Word word : words) if (positionMs >= word.timeMs && positionMs < word.endMs) return word;
            return null;
        }
    }

    static final class Word {
        final long timeMs, endMs;
        final int start, end;
        Word(long timeMs, long endMs, int start, int end) {
            this.timeMs = timeMs;
            this.endMs = endMs;
            this.start = start;
            this.end = end;
        }
    }

    final List<Line> lines;
    final boolean timed;
    private LocalLyrics(List<Line> lines, boolean timed) {
        this.lines = Collections.unmodifiableList(lines);
        this.timed = timed;
    }

    boolean hasBody() {
        for (Line line : lines) for (String part : line.text.split("\n")) if (isBodyLine(part)) return true;
        return false;
    }

    static boolean isBodyLine(String line) {
        String normalized = Normalizer.normalize(line, Normalizer.Form.NFKC).trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("://") || CREDIT.matcher(normalized).find()) return false;
        String key = NON_WORDS.matcher(normalized).replaceAll("");
        return !key.isEmpty() && !NOTICE.matcher(key).matches();
    }

    static LocalLyrics parse(String source) {
        if (source.startsWith("\uFEFF")) source = source.substring(1);
        String[] rows = source.split("\\r\\n|\\n|\\r", -1);
        long shift = 0;
        for (String row : rows) {
            Matcher matcher = OFFSET.matcher(row);
            if (matcher.find()) {
                try { shift = Math.max(-86400000L, Math.min(86400000L, Long.parseLong(matcher.group(1)))); }
                catch (NumberFormatException ignored) {}
            }
        }
        ArrayList<Line> map = new ArrayList<>(), plain = new ArrayList<>();
        for (String row : rows) {
            String value = stripTags(row).trim();
            if (value.isEmpty()) continue;
            ArrayList<Long> stamps = new ArrayList<>();
            for (;;) {
                Matcher timestamp = STAMP.matcher(value);
                if (!timestamp.lookingAt()) break;
                long ms = milliseconds(timestamp);
                if (ms >= 0) stamps.add(ms);
                value = value.substring(timestamp.end()).trim();
            }
            if (value.isEmpty()) continue;
            if (stamps.isEmpty()) plain.add(new Line(-1, value));
            else for (long stamp : stamps) {
                Line lyric = timedLine(value, stamp, stamp - stamps.get(0) - shift, shift);
                if (!lyric.text.trim().isEmpty()) map.add(lyric);
            }
        }
        if (map.isEmpty()) return new LocalLyrics(plain, false);
        map.sort(Comparator.comparingLong(line -> line.timeMs));
        ArrayList<Line> grouped = new ArrayList<>();
        for (int start = 0; start < map.size();) {
            Line first = map.get(start);
            int end = start + 1;
            StringBuilder text = new StringBuilder(first.text);
            String previous = first.text;
            while (end < map.size() && map.get(end).timeMs == first.timeMs) {
                String translation = map.get(end++).text;
                if (!previous.equals(translation)) text.append('\n').append(translation);
                previous = translation;
            }
            grouped.add(new Line(first.timeMs, text.toString(), first.words));
            start = end;
        }
        return new LocalLyrics(grouped, true);
    }

    private static long milliseconds(Matcher stamp) {
        int seconds = Integer.parseInt(stamp.group(2));
        if (seconds >= 60) return -1;
        String raw = stamp.group(3);
        int fraction = raw == null ? 0
                : Integer.parseInt(raw) * (raw.length() == 1 ? 100 : raw.length() == 2 ? 10 : 1);
        return Integer.parseInt(stamp.group(1)) * 60000L + seconds * 1000L + fraction;
    }

    private static Line timedLine(String value, long stamp, long wordShift, long offset) {
        // Same offset convention as RLPlayer PC. A positive offset advances the lyric.
        long lineStart = Math.max(0, stamp - offset);
        Matcher tags = WORD_STAMP.matcher(value);
        StringBuilder text = new StringBuilder(value.length());
        List<Word> words = new ArrayList<>();
        long current = -1;
        int cursor = 0, start = 0;
        while (tags.find()) {
            long time = milliseconds(tags);
            if (time < 0) continue;
            long next = Math.max(0, time + wordShift);
            text.append(value, cursor, tags.start());
            if (current >= 0 && start < text.length() && next > current) {
                words.add(new Word(current, next, start, text.length()));
            }
            current = next;
            cursor = tags.end();
            start = text.length();
        }
        text.append(value, cursor, value.length());
        if (current >= 0 && start < text.length()) words.add(new Word(current, Long.MAX_VALUE, start, text.length()));
        return new Line(lineStart, text.toString(), words);
    }

    int active(long positionMs) {
        if (!timed) return -1;
        int lo = 0, hi = lines.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (lines.get(mid).timeMs <= positionMs) lo = mid + 1; else hi = mid;
        }
        return lo - 1;
    }

    private static String stripTags(String row) {
        for (;;) {
            Matcher tag = TAG.matcher(row);
            if (!tag.find()) return row;
            row = row.substring(tag.end());
        }
    }
}
