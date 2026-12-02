package org.rlplayer.android.cast;

final class CastTransportObservation {
    private static final long STOPPED_GRACE_MS = 8000;
    private static final long FETCH_TIMEOUT_MS = 30000;

    enum Result { WAIT, PLAYING, PAUSED, FINISHED, UNCONFIRMED, NO_FETCH, FAILED }

    final long started;
    private long stoppedSince = -1;
    private boolean confirmed;

    CastTransportObservation(long started) { this.started = started; }

    Result observe(String state, boolean fetched, long now) {
        if ("ERROR_OCCURRED".equals(state)) return Result.FAILED;
        if (!fetched && now - started >= FETCH_TIMEOUT_MS) return Result.NO_FETCH;

        if ("STOPPED".equals(state) || "NO_MEDIA_PRESENT".equals(state)) {
            if (!fetched) return Result.WAIT;
            if (confirmed) return Result.FINISHED;
            if (stoppedSince < 0) stoppedSince = now;
            return now - stoppedSince >= STOPPED_GRACE_MS ? Result.UNCONFIRMED : Result.WAIT;
        }

        // An intermediate or unknown observation breaks the run of confirmed STOPPED replies.
        stoppedSince = -1;
        if (fetched && ("PLAYING".equals(state) || "PAUSED_PLAYBACK".equals(state))) {
            confirmed = true;
            return "PLAYING".equals(state) ? Result.PLAYING : Result.PAUSED;
        }
        return Result.WAIT;
    }

    int pollDelayMs() { return confirmed ? 2600 : 900; }
}
