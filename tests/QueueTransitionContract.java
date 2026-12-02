package org.rlplayer.android;

public final class QueueTransitionContract {
    public static void main(String[] args) {
        for (String placeholder : new String[]{"", "  ", "未知专辑", "Unknown Album", "  UNKNOWN   ALBUM ",
                "Ｕｎｋｎｏｗｎ　Ａｌｂｕｍ", "未知", "unknown", "-"}) {
            if (QueueTransitionPolicy.hasAlbumTag(placeholder))
                throw new AssertionError("placeholder must have no album identity: " + placeholder);
            if (!QueueTransitionPolicy.allow(QueueTransitionPolicy.Mode.ORDERED_QUEUE, "", "", true, true,
                    false, false, false, false, false)
                    || QueueTransitionPolicy.allow(QueueTransitionPolicy.Mode.SAME_ALBUM, "", "", true, true,
                    false, false, false, false, false))
                throw new AssertionError("placeholder must follow the user's ordered-queue setting");
        }
        if (!QueueTransitionPolicy.hasAlbumTag("Unknown Album Stories"))
            throw new AssertionError("an actual album name must not match a placeholder substring");
        for (QueueTransitionPolicy.Mode mode : QueueTransitionPolicy.Mode.values()) {
            for (String first : new String[]{"", "album-a", "album-b"})
                for (String next : new String[]{"", "album-a", "album-b"}) {
                    boolean identity = !first.isEmpty() && first.equals(next);
                    for (int flags = 0; flags < 128; flags++) {
                        boolean adjacent = (flags & 1) == 0, shared = (flags & 2) == 0;
                        boolean alternative = (flags & 4) != 0, dsp = (flags & 8) != 0;
                        boolean random = (flags & 16) != 0, single = (flags & 32) != 0, seeking = (flags & 64) != 0;
                        boolean allowed = QueueTransitionPolicy.allow(mode, first, next, adjacent, shared, alternative, dsp, random, single, seeking);
                        boolean expected = flags == 0 && (identity || mode == QueueTransitionPolicy.Mode.ORDERED_QUEUE);
                        if (allowed != expected) throw new AssertionError(mode + " flags=" + flags + " " + first + "/" + next);
                    }
                }
        }
        System.out.println("PASS QueueTransitionPolicy 2304 eligibility combinations");
    }
}
