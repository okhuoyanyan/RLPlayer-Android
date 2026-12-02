package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

final class OutputDecodeProfileChecks {
    private static final FloatDecodePolicy.Mode INHERIT = FloatDecodePolicy.Mode.INHERIT;
    private static final FloatDecodePolicy.Mode AUTO = FloatDecodePolicy.Mode.AUTO;
    private static final FloatDecodePolicy.Mode FLOAT = FloatDecodePolicy.Mode.PREFER_FLOAT;

    static String run(Instrumentation test) throws org.json.JSONException {
        synthetic();
        Context real = test.getTargetContext();
        String sandbox = "decode-profile-check-" + UUID.randomUUID();
        Context isolated = new ContextWrapper(real) {
            @Override public SharedPreferences getSharedPreferences(String ignored, int flags) {
                return real.getSharedPreferences(sandbox, flags);
            }
        };
        try {
            FloatDecodePolicy.Profile speaker = FloatDecodePolicy.categoryProfile(FloatDecodePolicy.SPEAKER);
            FloatDecodePolicy.Profile usb = FloatDecodePolicy.categoryProfile(FloatDecodePolicy.USB);
            FloatDecodePolicy.Profile btA = FloatDecodePolicy.named(FloatDecodePolicy.BLUETOOTH, "test-A", "同名耳机");
            FloatDecodePolicy.Profile btB = FloatDecodePolicy.named(FloatDecodePolicy.BLUETOOTH, "test-B", "同名耳机");
            require(FloatDecodePolicy.mode(isolated, speaker) == INHERIT && !FloatDecodePolicy.preferred(isolated),
                    "new preferences inherit global automatic mode");
            require(FloatDecodePolicy.remember(isolated, btA), "save a reported stable device without writing a mode");
            require(!FloatDecodePolicy.remember(isolated, btA) && !FloatDecodePolicy.remember(isolated, usb),
                    "same output and categories never write a named entry again");
            require(FloatDecodePolicy.mode(isolated, btA) == INHERIT
                    && FloatDecodePolicy.profiles(isolated).stream().anyMatch(p -> p.id.equals(btA.id)
                        && !p.connected && p.label.equals(btA.label)),
                    "remembered display label reloads from real SharedPreferences when unplugged");
            require(FloatDecodePolicy.preferences(isolated).getAll().entrySet().stream()
                    .noneMatch(entry -> entry.getKey().contains("test-A") || entry.getValue().toString().contains("test-A")),
                    "raw identity is absent from preferences");
            FloatDecodePolicy.setPreferred(isolated, true);
            FloatDecodePolicy.setMode(isolated, usb, AUTO);
            FloatDecodePolicy.setMode(isolated, btA, AUTO);
            FloatDecodePolicy.setMode(isolated, btB, FLOAT);
            require(FloatDecodePolicy.resolvedMode(isolated, speaker) == FLOAT
                    && FloatDecodePolicy.resolvedMode(isolated, usb) == AUTO
                    && FloatDecodePolicy.resolvedMode(isolated, btA) == AUTO
                    && FloatDecodePolicy.resolvedMode(isolated, btB) == FLOAT,
                    "global compatibility and per-device preferences do not cross-apply");
            FloatDecodePolicy.setMode(isolated, FloatDecodePolicy.categoryProfile(FloatDecodePolicy.BLUETOOTH), AUTO);
            FloatDecodePolicy.setMode(isolated, btB, INHERIT);
            require(FloatDecodePolicy.mode(isolated, btB) == INHERIT
                    && FloatDecodePolicy.resolvedMode(isolated, btB) == AUTO, "individual inherits category before global");
            List<FloatDecodePolicy.Profile> list = FloatDecodePolicy.profiles(isolated);
            require(list.stream().filter(p -> !p.individual).count() == 4, "four categories even without connections");
            require(list.stream().anyMatch(p -> p.id.equals(btA.id) && !p.connected && p.label.equals(btA.label)),
                    "edited named device remains visible after disconnect");
            AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
            FloatDecodePolicy.Route route = FloatDecodePolicy.route(isolated, isolated.getSystemService(AudioManager.class),
                    attributes, null, true);
            require(route.profile == null ? "unknown".equals(route.source) : "predicted".equals(route.source),
                    "connected-only endpoints are never reported as an active media route");
            verifyFormatHistory(isolated, btA, btB);
            return "OUTPUT_DECODE_PROFILES isolated preferences + identity/precedence + verified PCM/DSD formats; system media evidence="
                    + route.source + " category=" + (route.profile == null ? "unknown" : route.profile.category);
        } finally { real.deleteSharedPreferences(sandbox); }
    }

    private static void verifyFormatHistory(Context context, FloatDecodePolicy.Profile btA, FloatDecodePolicy.Profile btB)
            throws org.json.JSONException {
        FloatDecodePolicy.Profile dac = FloatDecodePolicy.named(FloatDecodePolicy.USB, "test-serial", "QA DAC");
        org.json.JSONObject wire = new org.json.JSONObject()
                .put("rate", 44100).put("clockRate", 44100).put("clockVerified", true)
                .put("alt", 1).put("altReadback", 1).put("outEndpoint", 1).put("feedbackPackets", 8)
                .put("completedPackets", 8).put("completedFrames", 10000).put("submittedFrames", 10000)
                .put("errors", 0).put("outputQueueDrainsWhileFeeding", 0)
                .put("channels", 2).put("bits", 24).put("subslotBytes", 4).put("format", "PCM");
        VerifiedOutputFormats.Format pcm = VerifiedOutputFormats.usb(wire, 0);
        require(pcm != null && pcm.bits == 24, "USB PCM stores effective endpoint bits rather than slot width");
        require(VerifiedOutputFormats.usb(wire, 1) == null
                && VerifiedOutputFormats.usb(new org.json.JSONObject(wire.toString()).put("completedFrames", 9999), 0) == null
                && VerifiedOutputFormats.usb(new org.json.JSONObject(wire.toString()).put("altReadback", 0), 0) == null,
                "underrun, incomplete frames and unverified alternate cannot be remembered");
        org.json.JSONObject missingQueueStats = new org.json.JSONObject(wire.toString());
        missingQueueStats.remove("outputQueueDrainsWhileFeeding");
        require(VerifiedOutputFormats.usb(missingQueueStats, 0) == null
                && VerifiedOutputFormats.usb(new org.json.JSONObject(wire.toString()).put("outputQueueDrainsWhileFeeding", 1), 0) == null
                && VerifiedOutputFormats.usb(new org.json.JSONObject(wire.toString()).put("outputQueueDrainsWhileFeeding", "0"), 0) == null,
                "USB output history requires an observed numeric zero for the native output queue");
        verifyAlternateEvidence(wire);
        VerifiedOutputFormats.Format dsd = VerifiedOutputFormats.usb(new org.json.JSONObject(wire.toString())
                .put("format", "DSD_U32_BE").put("dsdRate", 2822400).put("clockRate", 88200).put("rate", 88200)
                .put("altReadback", 0).put("kernelAlt", 1), 0);
        require(dsd != null && dsd.dsd && dsd.bits == 1 && dsd.rate == 2822400, "raw DSD uses real 1-bit DSD rate");
        SharedOutputClock.Snapshot normal = new SharedOutputClock.Snapshot(SharedOutputClock.Status.NORMAL,
                48000, 9, 0, 48000, 48000, 1000, 4500);
        VerifiedOutputFormats.Format bt = VerifiedOutputFormats.shared(VerifiedOutputFormats.Route.BLUETOOTH,
                normal, 48000, 9, android.media.AudioFormat.ENCODING_PCM_FLOAT, 2, 100000);
        require(bt != null && bt.floating && VerifiedOutputFormats.shared(VerifiedOutputFormats.Route.USB_SHARED,
                        normal, 48000, 10, android.media.AudioFormat.ENCODING_PCM_16BIT, 2, 100000) == null,
                "only matching Android track route and encoding are remembered");
        VerifiedOutputFormats.remember(context, dac, pcm);
        VerifiedOutputFormats.remember(context, dac, pcm);
        VerifiedOutputFormats.remember(context, dac, dsd);
        VerifiedOutputFormats.remember(context, btA, bt);
        require(VerifiedOutputFormats.read(context, dac).size() == 2 && VerifiedOutputFormats.read(context, btB).isEmpty(),
                "deduplicated separate stable device and transport histories");
        VerifiedOutputFormats.forget(context, dac);
        require(VerifiedOutputFormats.read(context, dac).isEmpty() && VerifiedOutputFormats.read(context, btA).size() == 1,
                "manual removal clears only the selected device");
        VerifiedOutputFormats.forget(context, btA);
    }

    static void verifyAlternateEvidence(org.json.JSONObject wire) throws org.json.JSONException {
        org.json.JSONObject confirmed = new org.json.JSONObject(wire.toString())
                .put("altVerifiedBy", "set-interface-feedback").put("altReadback", 0)
                .put("altReadError", 0).put("kernelAlt", org.json.JSONObject.NULL)
                .put("clockAfterStreamingAlt", 44100);
        require(VerifiedOutputFormats.usb(confirmed, 0) != null,
                "SET_INTERFACE, current clock, valid feedback and complete wire packets establish the format");
        require(VerifiedOutputFormats.usb(new org.json.JSONObject(confirmed.toString())
                .put("altVerifiedBy", "set-interface-pending"), 0) == null,
                "an acknowledged selection awaiting packets is not a verified format");
        for (String field : new String[]{"altReadback", "altReadError", "kernelAlt", "clockAfterStreamingAlt",
                "feedbackPackets", "completedPackets", "completedFrames", "errors"}) {
            org.json.JSONObject incomplete = new org.json.JSONObject(confirmed.toString());
            incomplete.put(field, field.equals("feedbackPackets") || field.equals("completedPackets")
                    || field.equals("completedFrames") || field.equals("clockAfterStreamingAlt") ? 0 : 2);
            require(!VerifiedOutputFormats.alternateConfirmed(incomplete)
                    && VerifiedOutputFormats.usb(incomplete, 0) == null, "invalid alternate evidence: " + field);
        }
        org.json.JSONObject unobservedKernel = new org.json.JSONObject(confirmed.toString());
        unobservedKernel.remove("kernelAlt");
        require(!VerifiedOutputFormats.alternateConfirmed(unobservedKernel), "missing readback status is not checked");
        require(VerifiedOutputFormats.alternateConfirmed(new org.json.JSONObject(confirmed.toString())
                .put("completedFrames", 9999))
                && VerifiedOutputFormats.usb(new org.json.JSONObject(confirmed.toString())
                .put("completedFrames", 9999), 0) == null, "live transfer evidence cannot bypass complete-format history");
    }

    static void synthetic() {
        require(FloatDecodePolicy.resolve(INHERIT, INHERIT, false) == AUTO
                && FloatDecodePolicy.resolve(INHERIT, INHERIT, true) == FLOAT
                && FloatDecodePolicy.resolve(INHERIT, AUTO, true) == AUTO
                && FloatDecodePolicy.resolve(FLOAT, AUTO, false) == FLOAT
                && FloatDecodePolicy.resolve(AUTO, FLOAT, true) == AUTO, "policy precedence");
        require(FloatDecodePolicy.category(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).equals(FloatDecodePolicy.SPEAKER)
                && FloatDecodePolicy.category(AudioDeviceInfo.TYPE_WIRED_HEADPHONES).equals(FloatDecodePolicy.WIRED)
                && FloatDecodePolicy.category(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).equals(FloatDecodePolicy.BLUETOOTH)
                && FloatDecodePolicy.category(AudioDeviceInfo.TYPE_USB_HEADSET).equals(FloatDecodePolicy.USB)
                && FloatDecodePolicy.category(AudioDeviceInfo.TYPE_HDMI).isEmpty(), "real audio endpoint types map to supported classes");
        require(FloatDecodePolicy.sameEndpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
                && !FloatDecodePolicy.sameEndpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 4, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
                && !FloatDecodePolicy.sameEndpoint(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 3, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                && !FloatDecodePolicy.sameEndpoint(0, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 0, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
                "detached, replaced, and unknown endpoints cannot be treated as current");
        String a = FloatDecodePolicy.stableBluetooth("38:DA:2E:AB:12:34");
        String b = FloatDecodePolicy.stableBluetooth("38:DA:2E:AB:12:35");
        require(!a.isEmpty() && !a.equals(b)
                && FloatDecodePolicy.stableBluetooth("02:00:00:00:00:00").isEmpty()
                && FloatDecodePolicy.stableBluetooth("00:00:00:00:00:00").isEmpty()
                && FloatDecodePolicy.stableBluetooth("card=3;device=1").isEmpty(), "reject placeholder and volatile endpoint IDs");
        FloatDecodePolicy.UsbIdentity firstDac = new FloatDecodePolicy.UsbIdentity("/dev/bus/usb/001/007", 1, 2, "serial-a");
        FloatDecodePolicy.UsbIdentity secondDac = new FloatDecodePolicy.UsbIdentity("/dev/bus/usb/001/008", 1, 2, "serial-b");
        FloatDecodePolicy.UsbIdentity duplicateDac = new FloatDecodePolicy.UsbIdentity("/dev/bus/usb/001/009", 1, 2, "serial-a");
        List<FloatDecodePolicy.UsbIdentity> usb = Arrays.asList(firstDac, secondDac);
        require(FloatDecodePolicy.usbIdentityForAddress(firstDac.path, usb).equals(firstDac.identity)
                && FloatDecodePolicy.usbIdentityForAddress("serial=serial-b", usb).equals(secondDac.identity)
                && FloatDecodePolicy.usbIdentityForAddress("card=1;device=0", usb).isEmpty()
                && FloatDecodePolicy.usbIdentityForAddress(firstDac.path + "0", usb).isEmpty()
                && FloatDecodePolicy.usbIdentityForAddress(firstDac.path, Arrays.asList(firstDac, duplicateDac)).isEmpty(),
                "USB needs exact corroborated address and unique serial, not ALSA index or product name");
        require(!FloatDecodePolicy.named(FloatDecodePolicy.BLUETOOTH, a, "装置 " + a).label.contains(a)
                && !FloatDecodePolicy.named(FloatDecodePolicy.USB, firstDac.identity, "DAC " + firstDac.serial)
                        .label.contains(firstDac.serial), "device identity is redacted even if present in product label");
        FloatDecodePolicy.Profile first = FloatDecodePolicy.named(FloatDecodePolicy.BLUETOOTH, a, "同名耳机");
        FloatDecodePolicy.Profile second = FloatDecodePolicy.named(FloatDecodePolicy.BLUETOOTH, b, "同名耳机");
        FloatDecodePolicy.Profile generic = FloatDecodePolicy.named(FloatDecodePolicy.BLUETOOTH, "", "同名耳机");
        require(!first.id.equals(second.id) && !first.label.equals(second.label) && !generic.individual
                && generic.id.equals(FloatDecodePolicy.BLUETOOTH), "same name may represent different devices");
        require(FloatDecodePolicy.consensus(Arrays.asList(first, first)).id.equals(first.id)
                && FloatDecodePolicy.consensus(Arrays.asList(first, second)).id.equals(FloatDecodePolicy.BLUETOOTH)
                && FloatDecodePolicy.consensus(Arrays.asList(first, generic)).id.equals(FloatDecodePolicy.BLUETOOTH)
                && FloatDecodePolicy.consensus(Arrays.asList(first,
                    FloatDecodePolicy.categoryProfile(FloatDecodePolicy.USB))) == null
                && FloatDecodePolicy.consensus(Arrays.asList(first, null)) == null
                && FloatDecodePolicy.consensus(Collections.emptyList()) == null, "ambiguous routes fall back safely");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
