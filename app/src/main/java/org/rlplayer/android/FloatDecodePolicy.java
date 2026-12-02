package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import java.util.Locale;

final class FloatDecodePolicy {
    static final String KEY = "prefer_float";

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("shared-audio-decode", Context.MODE_PRIVATE);
    }

    static boolean preferred(Context context) { return preferences(context).getBoolean(KEY, false); }

    static void setPreferred(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(KEY, enabled).apply();
    }

    static final String SPEAKER = "speaker", WIRED = "wired", BLUETOOTH = "bluetooth", USB = "usb";
    private static final String MODE = "route_mode.", LABEL = "route_label.";
    private static final String[] CATEGORIES = {SPEAKER, WIRED, BLUETOOTH, USB};

    enum Mode { INHERIT, AUTO, PREFER_FLOAT }

    static final class Profile {
        final String id, label, category;
        final boolean individual, connected;

        Profile(String id, String label, String category, boolean individual, boolean connected) {
            this.id = id; this.label = label; this.category = category;
            this.individual = individual; this.connected = connected;
        }
    }

    static final class Route {
        static final Route UNKNOWN = new Route(null, "unknown");
        final Profile profile;
        final String source;
        Route(Profile profile, String source) { this.profile = profile; this.source = source; }
    }

    static List<Profile> profiles(Context context) {
        SharedPreferences prefs = preferences(context);
        Map<String, Profile> result = new LinkedHashMap<>();
        for (String kind : CATEGORIES) result.put(kind, categoryProfile(kind));
        prefs.getAll().entrySet().stream()
                .filter(item -> item.getKey().startsWith(LABEL) && item.getValue() instanceof String)
                .sorted(Map.Entry.comparingByKey())
                .forEach(item -> {
                    String id = item.getKey().substring(LABEL.length());
                    int separator = id.indexOf('.');
                    if (separator > 0 && known(id.substring(0, separator)))
                        result.put(id, new Profile(id, (String) item.getValue(), id.substring(0, separator), true, false));
                });
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager != null) {
            try {
                for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    Profile connected = output(context, device);
                    if (connected != null) result.put(connected.id, connected);
                }
            } catch (RuntimeException unavailable) { /* Saved profiles remain editable. */ }
        }
        return Collections.unmodifiableList(new ArrayList<>(result.values()));
    }

    static Mode mode(Context context, Profile profile) {
        if (profile == null) return Mode.INHERIT;
        return parseMode(preferences(context).getString(MODE + profile.id, ""));
    }

    static Mode resolvedMode(Context context, Profile profile) {
        Mode selected = mode(context, profile);
        Mode category = profile != null && profile.individual ? mode(context, categoryProfile(profile.category)) : Mode.INHERIT;
        return resolve(selected, category, preferred(context));
    }

    static Mode resolve(Mode selected, Mode category, boolean global) {
        if (selected != Mode.INHERIT) return selected;
        if (category != Mode.INHERIT) return category;
        return global ? Mode.PREFER_FLOAT : Mode.AUTO;
    }

    static void setMode(Context context, Profile profile, Mode mode) {
        SharedPreferences.Editor editor = preferences(context).edit();
        if (mode == Mode.INHERIT) editor.remove(MODE + profile.id);
        else editor.putString(MODE + profile.id, mode.name());
        editor.apply();
        remember(context, profile);
    }

    static boolean remember(Context context, Profile profile) {
        if (profile == null || !profile.individual
                || !(BLUETOOTH.equals(profile.category) || USB.equals(profile.category))
                || !profile.id.matches(profile.category + "\\.[0-9a-f]{64}")) return false;
        SharedPreferences prefs = preferences(context);
        String key = LABEL + profile.id;
        if (profile.label.equals(prefs.getString(key, ""))) return false;
        prefs.edit().putString(key, profile.label).apply();
        return true;
    }

    static boolean rememberReported(Context context, AudioDeviceInfo device) {
        return remember(context, output(context, device));
    }

    static boolean affectsPlayback(String key) { return key == null || KEY.equals(key) || key.startsWith(MODE); }

    private static Mode parseMode(String saved) {
        for (Mode mode : Mode.values()) if (mode.name().equals(saved)) return mode;
        return Mode.INHERIT;
    }

    static Route route(Context context, AudioManager audio, AudioAttributes attributes, AudioDeviceInfo actual, boolean next) {
        if (audio == null) return Route.UNKNOWN;
        Profile reported = output(context, actual);
        boolean attached = reported != null && attached(audio, actual);
        if (attached && !next) return new Route(reported, "reported");
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                List<AudioDeviceInfo> media = audio.getAudioDevicesForAttributes(attributes);
                if (!media.isEmpty()) {
                    List<Profile> endpoints = new ArrayList<>();
                    for (AudioDeviceInfo device : media) endpoints.add(output(context, device));
                    Profile predicted = consensus(endpoints);
                    if (predicted == null) return Route.UNKNOWN;
                    // A strong, current system prediction supersedes a route that is changing.
                    if (attached && reported.id.equals(predicted.id)) return new Route(reported, "reported");
                    return new Route(predicted, "predicted");
                }
            } catch (RuntimeException unavailable) {
                // OEMs may redact address details or reject the query.
            }
        }
        return attached ? new Route(reported, "reported") : Route.UNKNOWN;
    }

    private static boolean attached(AudioManager audio, AudioDeviceInfo actual) {
        try {
            for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                if (sameEndpoint(actual.getId(), actual.getType(), device.getId(), device.getType())) return true;
        } catch (RuntimeException unavailable) { /* No proof that the old endpoint is still available. */ }
        return false;
    }

    static boolean sameEndpoint(int observedId, int observedType, int attachedId, int attachedType) {
        return observedId > 0 && observedId == attachedId && observedType == attachedType;
    }

    static Profile consensus(List<Profile> endpoints) {
        Profile result = null;
        for (Profile output : endpoints) {
            if (output == null) return null;
            if (result == null) result = output;
            else if (!result.category.equals(output.category)) return null;
            else if (!result.id.equals(output.id)) result = categoryProfile(result.category);
        }
        return result;
    }

    static Profile categoryProfile(String category) {
        String label;
        switch (category) {
            case SPEAKER: label = "内置扬声器"; break;
            case WIRED: label = "有线耳机"; break;
            case BLUETOOTH: label = "蓝牙音频"; break;
            case USB: label = "USB 共享输出"; break;
            default: throw new IllegalArgumentException("Unknown route category");
        }
        return new Profile(category, label, category, false, false);
    }

    private static boolean known(String category) {
        for (String kind : CATEGORIES) if (kind.equals(category)) return true;
        return false;
    }

    static String category(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE: return SPEAKER;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return WIRED;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return USB;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_BLE_BROADCAST:
            case AudioDeviceInfo.TYPE_HEARING_AID: return BLUETOOTH;
            default: return "";
        }
    }

    static Profile output(Context context, AudioDeviceInfo device) {
        if (device == null) return null;
        String routeKind = category(device.getType());
        if (routeKind.isEmpty()) return null;
        if (Build.VERSION.SDK_INT < 28) return connectedCategory(routeKind);
        String address;
        try { address = device.getAddress(); }
        catch (SecurityException hidden) { return connectedCategory(routeKind); }
        String identity = "";
        if (device.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) identity = stableBluetooth(address);
        if (USB.equals(routeKind)) identity = stableUsb(context, address);
        CharSequence product = device.getProductName();
        return named(routeKind, identity, product == null ? "" : product.toString());
    }

    static String stableBluetooth(String address) {
        if (address == null || !address.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) return "";
        String mac = address.toLowerCase(Locale.ROOT);
        if ("02:00:00:00:00:00".equals(mac) || "00:00:00:00:00:00".equals(mac)
                || (Integer.parseInt(mac.substring(0, 2), 16) & 3) != 0) return "";
        return mac;
    }

    private static String stableUsb(Context context, String address) {
        if (address == null || !(address.startsWith("/dev/bus/usb/") || address.startsWith("serial="))) return "";
        UsbManager manager = context.getSystemService(UsbManager.class);
        if (manager == null) return "";
        List<UsbIdentity> identified = new ArrayList<>();
        for (UsbDevice device : manager.getDeviceList().values()) {
            if (!manager.hasPermission(device) || !audioInterface(device)) continue;
            try {
                identified.add(new UsbIdentity(device.getDeviceName(), device.getVendorId(), device.getProductId(),
                        device.getSerialNumber()));
            } catch (SecurityException unavailable) {
                // No permission request from the shared-audio flow.
            }
        }
        return usbIdentityForAddress(address, identified);
    }

    static Profile usbProfile(Context context, UsbDevice device) {
        if (device == null) return null;
        CharSequence product = device.getProductName();
        return named(USB, stableUsb(context, device.getDeviceName()), product == null ? "" : product.toString());
    }

    static final class UsbIdentity {
        final String path, serial, identity;
        UsbIdentity(String path, int vendor, int product, String serial) {
            this.path = path;
            this.serial = serial;
            identity = vendor + ":" + product + ":" + serial;
        }
    }

    static String usbIdentityForAddress(String address, List<UsbIdentity> candidates) {
        if (address == null || !(address.startsWith("/dev/bus/usb/") || address.startsWith("serial="))) return "";
        String found = "";
        Map<String, Integer> identities = new LinkedHashMap<>();
        for (UsbIdentity device : candidates) {
            String serial = device.serial;
            if (serial == null || serial.trim().isEmpty() || serial.matches("(?i)(0+|unknown|null)")) continue;
            identities.merge(device.identity, 1, Integer::sum);
            if (address.equals(device.path) || address.equals("serial=" + serial)) {
                if (!found.isEmpty()) return "";
                found = device.identity;
            }
        }
        return identities.getOrDefault(found, 0) == 1 ? found : "";
    }

    private static boolean audioInterface(UsbDevice device) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface iface = device.getInterface(i);
            if (iface.getInterfaceClass() == 1 && iface.getInterfaceSubclass() == 2) return true;
        }
        return false;
    }

    private static Profile connectedCategory(String category) {
        Profile base = categoryProfile(category);
        return new Profile(base.id, base.label, base.category, false, true);
    }

    static Profile named(String category, String identity, String product) {
        if (identity.isEmpty()) return connectedCategory(category);
        String key = digest(category + ":" + identity);
        String name = product.trim();
        String rawDisplayIdentity = identity;
        if (USB.equals(category)) {
            int serial = identity.indexOf(':', identity.indexOf(':') + 1);
            if (serial >= 0) rawDisplayIdentity = identity.substring(serial + 1);
        }
        if (name.isEmpty() || !rawDisplayIdentity.isEmpty()
                && name.toLowerCase(Locale.ROOT).contains(rawDisplayIdentity.toLowerCase(Locale.ROOT))) {
            name = BLUETOOTH.equals(category) ? "蓝牙设备" : "USB 音频设备";
        }
        return new Profile(category + "." + key, name + " · " + key.substring(0, 6), category, true, true);
    }

    private static String digest(String raw) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder encoded = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                encoded.append(Character.forDigit((b & 255) >>> 4, 16));
                encoded.append(Character.forDigit(b & 15, 16));
            }
            return encoded.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static boolean supports(MusicLibrary.Track track) {
        if (track == null || PlaybackService.nativeFormat(track)) return false;
        String mime = track.mimeType.toLowerCase(Locale.ROOT);
        String name = track.sourceName.toLowerCase(Locale.ROOT);
        return ContainerAudio.supports(track) || mime.equals("audio/mpeg") || mime.equals("audio/mp4") || mime.equals("audio/aac")
                || mime.equals("audio/aac-adts") || mime.equals("audio/opus") || mime.equals("audio/ogg")
                || mime.equals("audio/vorbis") || mime.equals("audio/alac") || mime.equals("audio/eac3")
                || name.matches(".*\\.(mp3|m4a|aac|opus|ogg|oga|alac|eac3)$");
    }
}
