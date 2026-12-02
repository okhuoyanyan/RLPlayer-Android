package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioFormat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class VerifiedOutputFormats {
    enum Route { USB_NATIVE, USB_SHARED, BLUETOOTH }

    static final class Format {
        final Route route;
        final int rate, bits, channels;
        final boolean dsd, floating;

        Format(Route route, int rate, int bits, int channels, boolean dsd, boolean floating) {
            this.route = route; this.rate = rate; this.bits = bits; this.channels = channels;
            this.dsd = dsd; this.floating = floating;
        }

        String key() { return route.name() + ":" + rate + ":" + bits + ":" + channels + ":" + dsd + ":" + floating; }

        String label() {
            String format = dsd ? UiStrings.f("%1$s · 1 位原生 DSD", MainActivity.dsdRate(rate))
                    : MainActivity.rate(rate) + " · " + (floating ? UiStrings.t("浮点 PCM") : UiStrings.f("PCM %1$s 位", bits));
            return UiStrings.f("%1$s · %2$s 声道", format, channels);
        }

        String evidence() {
            switch (route) {
                case USB_NATIVE: return UiStrings.t("USB 独占 · 曾回读时钟、端点并完成音频帧传输");
                case USB_SHARED: return UiStrings.t("USB 共享 · Android AudioTrack 规格，硬件时钟未知");
                default: return UiStrings.t("蓝牙 · Android AudioTrack 规格，无线编码及设备时钟未知");
            }
        }
    }

    static long outputQueueDrains(JSONObject report) {
        Object value = report.opt("outputQueueDrainsWhileFeeding");
        if (!(value instanceof Number)) return -1;
        Number number = (Number) value;
        long count = number.longValue();
        return count >= 0 && number.doubleValue() == count ? count : -1;
    }

    static boolean alternateConfirmed(JSONObject report) {
        int alternate = report.optInt("alt");
        if (alternate <= 0) return false;
        String evidence = report.optString("altVerifiedBy");
        if ("set-interface-pending".equals(evidence)) return false;
        if ("set-interface-feedback".equals(evidence)) {
            int rate = report.optInt("rate");
            return report.has("kernelAlt") && report.isNull("kernelAlt")
                    && report.optInt("altReadback", -1) == 0 && report.optInt("altReadError", -1) == 0
                    && report.optBoolean("clockVerified") && rate > 0
                    && report.optInt("clockRate") == rate && report.optInt("clockAfterStreamingAlt") == rate
                    && report.optInt("outEndpoint") > 0 && report.optLong("feedbackPackets") > 0
                    && report.optLong("completedPackets") > 0 && report.optLong("completedFrames") > 0
                    && report.optLong("errors", -1) == 0;
        }
        return report.optInt("altReadback", -1) == alternate || report.optInt("kernelAlt", -1) == alternate;
    }

    static Format usb(JSONObject report, long underruns) {
        int exchange = report.optInt("clockRate"), rate = report.optInt("rate");
        long frames = report.optLong("completedFrames"), attempted = report.optLong("submittedFrames", -1);
        if (underruns != 0 || !report.optBoolean("clockVerified") || exchange != rate || rate <= 0
                || !alternateConfirmed(report)
                || report.optInt("outEndpoint") <= 0 || report.optLong("feedbackPackets") <= 0
                || report.optLong("completedPackets") <= 0 || report.optLong("errors", -1) != 0
                || outputQueueDrains(report) != 0
                || frames < rate / 10L || frames != attempted) return null;
        int channels = report.optInt("channels"), bits = report.optInt("bits");
        if (channels < 1 || channels > 8) return null;
        String type = report.optString("format");
        if ("DSD_U32_BE".equals(type)) {
            int dsd = report.optInt("dsdRate");
            return dsd > 0 && dsd == rate * 32L ? new Format(Route.USB_NATIVE, dsd, 1, channels, true, false) : null;
        }
        if (!"PCM".equals(type) || bits < 8 || bits > 32 || (bits + 7) / 8 > report.optInt("subslotBytes")) return null;
        return new Format(Route.USB_NATIVE, rate, bits, channels, false, false);
    }

    static Format shared(Route route, SharedOutputClock.Snapshot clock, int actualTrackRate, int routeId,
                         int encoding, int channels, long frames) {
        if (route == Route.USB_NATIVE || clock == null || clock.routeId != routeId || routeId <= 0
                || clock.status != SharedOutputClock.Status.NORMAL || clock.nominalRate != actualTrackRate
                || clock.underruns != 0 || frames < actualTrackRate
                || channels < 1 || channels > 8 || actualTrackRate <= 0) return null;
        switch (encoding) {
            case AudioFormat.ENCODING_PCM_16BIT: return new Format(route, actualTrackRate, 16, channels, false, false);
            case AudioFormat.ENCODING_PCM_24BIT_PACKED: return new Format(route, actualTrackRate, 24, channels, false, false);
            case AudioFormat.ENCODING_PCM_32BIT: return new Format(route, actualTrackRate, 32, channels, false, false);
            case AudioFormat.ENCODING_PCM_FLOAT: return new Format(route, actualTrackRate, 32, channels, false, true);
            default: return null;
        }
    }

    static void remember(Context context, FloatDecodePolicy.Profile profile, Format format) {
        if (!individual(profile) || format == null) return;
        SharedPreferences store = preferences(context);
        ArrayList<Format> records = new ArrayList<>(read(context, profile));
        for (Format record : records) if (record.key().equals(format.key())) return;
        records.add(0, format);
        JSONArray saved = new JSONArray();
        for (int i = 0; i < Math.min(32, records.size()); ++i) saved.put(records.get(i).key());
        store.edit().putString(profile.id, saved.toString()).apply();
        FloatDecodePolicy.remember(context, profile);
    }

    static List<Format> read(Context context, FloatDecodePolicy.Profile profile) {
        if (!individual(profile)) return Collections.emptyList();
        ArrayList<Format> result = new ArrayList<>();
        try {
            JSONArray saved = new JSONArray(preferences(context).getString(profile.id, "[]"));
            for (int i = 0; i < saved.length() && i < 32; ++i) {
                String[] part = saved.getString(i).split(":");
                if (part.length != 6) continue;
                try {
                    result.add(new Format(Route.valueOf(part[0]), Integer.parseInt(part[1]), Integer.parseInt(part[2]),
                            Integer.parseInt(part[3]), Boolean.parseBoolean(part[4]), Boolean.parseBoolean(part[5])));
                } catch (IllegalArgumentException malformed) { /* Skip the invalid entry. */ }
            }
        } catch (org.json.JSONException malformed) { /* Old or invalid storage does not imply evidence. */ }
        return Collections.unmodifiableList(result);
    }

    static void forget(Context context, FloatDecodePolicy.Profile profile) {
        if (individual(profile)) preferences(context).edit().remove(profile.id).apply();
    }

    static boolean individual(FloatDecodePolicy.Profile profile) {
        return profile != null && profile.individual
                && profile.id.matches("(usb|bluetooth)\\.[0-9a-f]{64}");
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("verified-output-formats", Context.MODE_PRIVATE);
    }

    private VerifiedOutputFormats() {}
}
