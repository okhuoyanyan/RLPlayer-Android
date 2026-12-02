package org.rlplayer.android;

/** A bounded response to a verified slow Android shared PCM track. */
final class SharedClockRecovery {
    static boolean verified(SharedOutputClock.Snapshot clock, int physicalRouteId) {
        if (clock == null || clock.status != SharedOutputClock.Status.SLOW || physicalRouteId <= 0
                || clock.routeId != physicalRouteId || clock.underruns != 0
                || clock.queuedFrames < clock.nominalRate / 50L || !Double.isFinite(clock.timestampRate)) return false;
        double ratio = clock.speedRatio, timestampRatio = clock.timestampRate / clock.nominalRate;
        return ratio >= .1 && ratio <= .80 && Math.abs(ratio - timestampRatio) <= .08;
    }

    static int baseRate(int sourceRate, int previousRate) {
        int base = sourceRate > 0 && sourceRate % 44100 == 0 ? 44100
                : sourceRate > 0 && sourceRate % 48000 == 0 ? 48000 : 0;
        return base > 0 && previousRate > base && previousRate % base == 0 ? base : 0;
    }

    private SharedClockRecovery() {}
}
