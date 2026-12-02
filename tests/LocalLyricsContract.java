package org.rlplayer.android;

public final class LocalLyricsContract {
    public static void main(String[] args) {
        LocalLyrics timed = LocalLyrics.parse("\uFEFF[ti:验证]\r\n[00:04.00][00:01.2]第一句\r\n"
                + "[00:01:200]翻译\n[00:06.001]末句\n[offset:+250]\n");
        require(timed.timed && timed.lines.size() == 3, "BOM, CRLF, multiple tags, sorted times");
        require(timed.lines.get(0).timeMs == 950 && timed.lines.get(0).text.equals("第一句\n翻译"), "fraction and simultaneous lines");
        require(timed.lines.get(1).timeMs == 3750 && timed.lines.get(2).timeMs == 5751, "centiseconds and milliseconds");
        require(timed.active(949) == -1 && timed.active(950) == 0 && timed.active(5749) == 1 && timed.active(5751) == 2,
                "lookups follow reported media position");
        require(timed.active(1130) == 0 && timed.active(100) == -1, "seek backward uses new position");

        LocalLyrics delayed = LocalLyrics.parse("[offset:-600]\r[00:01]一\r[00:02.01]二");
        require(delayed.lines.get(0).timeMs == 1600 && delayed.lines.get(1).timeMs == 2610, "negative offset");
        LocalLyrics clamped = LocalLyrics.parse("[offset:+400]\n[00:00.1]接近起点");
        require(clamped.lines.get(0).timeMs == 0 && clamped.active(0) == 0, "nonnegative timeline");
        LocalLyrics plain = LocalLyrics.parse("\uFEFF[ar:某人]\n  歌词 [合唱]  \n\n下一句");
        require(!plain.timed && plain.lines.size() == 2 && plain.active(100000) == -1, "plain text never highlights");
        require(plain.lines.get(0).text.equals("歌词 [合唱]"), "plain text punctuation preserved");
        LocalLyrics enhanced = LocalLyrics.parse("[00:01.00]<00:01.00>你<00:01.50>好\n[00:03.00]再见");
        require(enhanced.lines.get(0).text.equals("你好"), "Enhanced LRC timing tags are not printed in lyrics");
        require(enhanced.lines.get(0).wordAt(1499).start == 0 && enhanced.lines.get(0).wordAt(1500).start == 1
                && enhanced.lines.get(1).wordAt(3250) == null, "Word highlighting only on explicit, currently active ranges");
        LocalLyrics bounded = LocalLyrics.parse("[00:01.0][00:10.0]<00:01.2>Hi <00:01.4>there<00:01.7>\n[offset:+200]");
        require(bounded.lines.get(0).wordAt(999) == null && bounded.lines.get(0).wordAt(1000).end == 3
                && bounded.lines.get(0).wordAt(1500) == null, "Per-word delay and explicit end marker");
        require(bounded.lines.get(1).timeMs == 9800 && bounded.lines.get(1).wordAt(10200).start == 3,
                "Repeated line stamp shifts the contained words consistently");
        require(LocalLyrics.parse("[ti:空]\n").lines.isEmpty(), "metadata-only document");
        require(!LocalLyrics.parse("[00:01]作曲：某人\n[00:02]编曲：另一位\n[00:03]纯音乐，请欣赏").hasBody(),
                "timestamped Chinese credits and notices are not sung text");
        require(!LocalLyrics.parse("[00:01]Composed by: Example\n[00:02]This track is instrumental (no lyrics available)").hasBody(),
                "timestamped English credits and notices are not sung text");
        require(!LocalLyrics.parse("[00:01]編曲：某人\n[00:02]此歌曲為沒有填詞的純音樂，請您欣賞").hasBody(),
                "Traditional Chinese notices are recognised");
        require(LocalLyrics.parse("[00:01]我想一直聽這首純音樂").hasBody()
                        && LocalLyrics.parse("[00:01]Wait for me\n[00:02]I'll be there").hasBody(),
                "keep genuine one- and two-line lyrics");
        System.out.println("Local lyrics contract passed (BOM, time stamps, offset, sorting, seek, plain text)");
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
