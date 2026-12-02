package org.rlplayer.android;

import org.json.JSONObject;

/** A confirmed pending position on a PC that defers seeking while paused. */
final class RemoteSeekPreview {
    private RemoteSignalFacts.Position media;
    private RemoteSignalFacts.Position prior;
    private JSONObject snapshotAtAcceptance;
    private int session;
    private double baseline;
    private double target;

    void accepted(RemoteSignalFacts.Position expected, int session, JSONObject checked, JSONObject confirmed,
                  JSONObject snapshot, double target) {
        clear();
        double actual = checked.optDouble("pos", Double.NaN);
        if (!checked.optBoolean("paused") || !Double.isFinite(actual) || !Double.isFinite(target)) return;
        RemoteSignalFacts.Position after = RemoteSignalFacts.position(confirmed);
        if (!sameMedia(expected, after) || !sameOrNextRevision(expected, after) || !confirmed.optBoolean("paused")) return;
        double confirmedPosition = confirmed.optDouble("pos", Double.NaN);
        if (!Double.isFinite(confirmedPosition) || Math.abs(confirmedPosition - actual) > .035) return;
        this.media = after;
        this.prior = expected;
        this.session = session;
        this.baseline = actual;
        this.target = target;
        this.snapshotAtAcceptance = snapshot;
    }

    double pendingPosition(JSONObject actual, int currentSession) {
        if (media == null) return Double.NaN;
        RemoteSignalFacts.Position observed = RemoteSignalFacts.position(actual);
        if (session != currentSession || !sameMedia(media, observed)) {
            clear();
            return Double.NaN;
        }
        if (actual == snapshotAtAcceptance && (media.matches(observed) || prior.matches(observed))) return target;
        double position = actual.optDouble("pos", Double.NaN);
        if (!actual.optBoolean("paused") || !Double.isFinite(position) || Math.abs(position - baseline) > .035) {
            clear();
            return Double.NaN;
        }
        if (!media.matches(observed)) {
            if (!media.matches(prior) || !sameOrNextRevision(media, observed)) {
                clear();
                return Double.NaN;
            }
            media = observed;
        }
        return target;
    }

    static boolean sameMedia(RemoteSignalFacts.Position before, RemoteSignalFacts.Position after) {
        return before != null && after != null && before.id().equals(after.id())
                && Double.compare(before.duration(), after.duration()) == 0;
    }

    static boolean sameOrNextRevision(RemoteSignalFacts.Position before, RemoteSignalFacts.Position after) {
        if (before.revision().equals(after.revision())) return true;
        try {
            long earlier = Long.parseLong(before.revision()), later = Long.parseLong(after.revision());
            return earlier >= 0 && earlier < Long.MAX_VALUE && later == earlier + 1;
        } catch (NumberFormatException invalid) { return false; }
    }

    void clear() {
        media = null;
        prior = null;
        snapshotAtAcceptance = null;
    }
}
