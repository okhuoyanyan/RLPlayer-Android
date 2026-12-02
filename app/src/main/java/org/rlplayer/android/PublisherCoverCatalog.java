package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Supplemental release evidence for incomplete local tags. */
final class PublisherCoverCatalog {
    private static final JSONArray RELEASES = load();

    static final class Identity {
        final String artist, album;
        final MetadataProvider.Hit cover;
        final MetadataProvider.EditionFacts edition;
        Identity(JSONObject release) {
            artist = release.optString("artist");
            album = release.optString("release");
            cover = new MetadataProvider.Hit(release.optString("publisher"), "",
                    release.optString("page"), release.optString("image"));
            edition = new MetadataProvider.EditionFacts(release.optString("year"), release.optString("genre"),
                    release.optString("label"), cover.source, cover.url);
        }
    }

    static Identity lookup(String title, String artist, String album, String albumArtist,
                                       long durationMs, int trackNumber, int discNumber) {
        if (durationMs <= 0 || trackNumber <= 0) return null;
        Identity hit = null;
        for (int i = 0; i < RELEASES.length(); ++i) {
            JSONObject release = RELEASES.optJSONObject(i);
            if (release == null || !matchesTag(artist, release.optString("artist"), "未知艺人", "unknown artist")
                    || !matchesTag(albumArtist, release.optString("artist"), "未知艺人", "unknown artist")
                    || !matchesTag(album, release.optString("release"), "未知专辑", "unknown album")) continue;
            JSONArray tracks = release.optJSONArray("tracks");
            if (tracks == null) continue;
            for (int t = 0; t < tracks.length(); ++t) {
                JSONObject track = tracks.optJSONObject(t);
                if (track == null || !MetadataProvider.same(title, track.optString("title"))
                        || trackNumber != track.optInt("track") || (discNumber != 0 && discNumber != track.optInt("disc"))
                        || Math.abs(durationMs - track.optLong("durationMs")) > 1500) continue;
                if (hit != null) return null; // More than one matching release is ambiguous.
                hit = new Identity(release);
            }
        }
        return hit;
    }

    static boolean allowsImage(String url) {
        for (int i = 0; i < RELEASES.length(); ++i) {
            JSONObject release = RELEASES.optJSONObject(i);
            if (release != null && url.equals(release.optString("image"))) return true;
        }
        return false;
    }

    private static boolean matchesTag(String value, String expected, String chinese, String english) {
        return missingTag(value, chinese, english) || MetadataProvider.same(value, expected);
    }

    static boolean missingTag(String value, String chinese, String english) {
        String tag = MetadataProvider.normalize(value);
        return tag.isEmpty() || tag.equals("unknown") || tag.equals("未知") || tag.equals("-")
                || tag.equals(chinese) || tag.equals(english);
    }

    private static JSONArray load() {
        try (InputStream source = PublisherCoverCatalog.class.getResourceAsStream("/publisher-releases.json")) {
            if (source == null) return new JSONArray();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            for (int size; (size = source.read(buffer)) > 0;) {
                if (bytes.size() + size > 128 * 1024) return new JSONArray();
                bytes.write(buffer, 0, size);
            }
            return new JSONArray(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception unavailable) {
            return new JSONArray();
        }
    }
}
