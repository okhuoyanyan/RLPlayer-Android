package org.rlplayer.android;

import java.io.IOException;
import java.util.List;

public final class CueTimelineContract {
    public static void main(String[] args) throws Exception {
        CueTimeline cd = new CueTimeline(List.of(new CueTimeline.Entry(5, 1, 76),
                new CueTimeline.Entry(6, 76, 151), new CueTimeline.Entry(7, 151, -1)), 44100, 132400);
        eq(588, cd.sourceStart);
        eq(132400, cd.sourceEnd);
        eq(5, cd.entryAt(44099));
        eq(6, cd.entryAt(44100));
        eq(0, cd.relativeMs(6, 44100));
        eq(1000, cd.duration(6));
        eq(88199, cd.frameForPosition(6, 1000));
        eq(7, cd.entryAt(cd.totalFrames()));
        CueTimeline fractional = new CueTimeline(List.of(new CueTimeline.Entry(0, 1, 2),
                new CueTimeline.Entry(1, 2, 3)), 32000, 1280);
        eq(426, fractional.sourceStart);
        eq(0, fractional.entryAt(426));
        eq(1, fractional.entryAt(427)); // distribute fractional sectors without overlapping samples
        eq(1280, fractional.sourceEnd);
        eq(853, CueTimeline.frame(2, 32000));
        try {
            new CueTimeline(List.of(new CueTimeline.Entry(0, 0, 2), new CueTimeline.Entry(1, 3, -1)), 44100, 5000);
            throw new AssertionError("gap cannot masquerade as a continuous source span");
        } catch (IOException expected) {}
        try {
            new CueTimeline(List.of(new CueTimeline.Entry(0, 10, -1)), 44100, 10);
            throw new AssertionError("expired cue boundaries must be rejected");
        } catch (IOException expected) {}
        System.out.println("PASS CueTimeline sample boundaries, fractional frames, seek, EOF and gap rejection");
    }

    private static void eq(long expected, long value) {
        if (value != expected) throw new AssertionError(expected + " != " + value);
    }
}
