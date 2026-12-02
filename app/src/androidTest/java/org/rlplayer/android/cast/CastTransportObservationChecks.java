package org.rlplayer.android.cast;

import static org.rlplayer.android.cast.CastTransportObservation.Result.*;

public final class CastTransportObservationChecks {
    public static void main(String[] args) { System.out.println(run()); }

    public static String run() {
        CastTransportObservation normal = new CastTransportObservation(0);
        expect(normal, "TRANSITIONING", true, 100, WAIT);
        expect(normal, "PLAYING", true, 900, PLAYING);
        expect(normal, "STOPPED", true, 6400, FINISHED);

        CastTransportObservation slow = new CastTransportObservation(0);
        expect(slow, "STOPPED", true, 2200, WAIT);
        expect(slow, "NO_MEDIA_PRESENT", true, 4700, WAIT);
        expect(slow, "TRANSITIONING", true, 7500, WAIT);
        expect(slow, "TRANSITIONING", true, 48000, WAIT);
        expect(slow, "STOPPED", true, 48500, WAIT);
        expect(slow, "PAUSED_PLAYBACK", true, 50000, PAUSED);
        expect(slow, "STOPPED", true, 51000, FINISHED);

        CastTransportObservation uncertain = new CastTransportObservation(0);
        expect(uncertain, "STOPPED", true, 2000, WAIT);
        expect(uncertain, "", true, 6500, WAIT);
        expect(uncertain, "STOPPED", true, 7200, WAIT);
        expect(uncertain, "STOPPED", true, 13000, WAIT);
        expect(uncertain, "NO_MEDIA_PRESENT", true, 15200, UNCONFIRMED);

        CastTransportObservation noFetch = new CastTransportObservation(0);
        expect(noFetch, "PLAYING", false, 500, WAIT);
        expect(noFetch, "STOPPED", false, 30000, NO_FETCH);
        expect(noFetch, "ERROR_OCCURRED", false, 31000, FAILED);
        return "CAST_TRANSPORT normal=true slowPreparing=true pausedConfirmed=true shortUnconfirmed=true";
    }

    private static void expect(CastTransportObservation observation, String state, boolean fetched, long timestamp,
                               CastTransportObservation.Result expected) {
        CastTransportObservation.Result result = observation.observe(state, fetched, timestamp);
        if (result != expected) throw new AssertionError(state + " at " + timestamp + "ms: " + result + " != " + expected);
    }
}
