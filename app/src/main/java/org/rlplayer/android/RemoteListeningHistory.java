package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

final class RemoteListeningHistory {
    private static final int MAX_TRACKS = 128;
    record Track(String id, String title, String artist) { }

    private final SharedPreferences preferences;
    private String lastComputer = "", lastTrack = "";

    RemoteListeningHistory(Context context) {
        this(context, "remote-listening-history");
    }

    RemoteListeningHistory(Context context, String preferencesName) {
        preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE);
    }

    static String computer(RemoteModeController.Snapshot state) {
        if (state == null) return "";
        String identity = state.endpoint.computerId;
        if (identity.isEmpty()) identity = state.endpoint.name + '\0' + state.endpoint.address;
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
    }

    boolean observe(String computer, JSONObject state) {
        if (computer.isEmpty() || !state.optBoolean("playing") || state.optBoolean("paused") || RemoteSignalFacts.cd(state)) return false;
        double position = state.optDouble("pos", 0);
        String id = state.optString("id"), title = state.optString("title", state.optString("sourceName"));
        if (id.isEmpty() || title.isEmpty() || !Double.isFinite(position) || position <= 0) return false;
        if (computer.equals(lastComputer) && id.equals(lastTrack)) return false;
        lastComputer = computer;
        lastTrack = id;
        List<Track> history = new ArrayList<>(tracks(computer, MAX_TRACKS));
        Track played = new Track(id, title, state.optString("artist"));
        if (!history.isEmpty() && played.equals(history.get(0))) return false;
        history.removeIf(item -> item.id().equals(id));
        history.add(0, played);
        JSONArray saved = new JSONArray();
        for (Track item : history.subList(0, Math.min(MAX_TRACKS, history.size()))) {
            try { saved.put(new JSONObject().put("id", item.id()).put("title", item.title()).put("artist", item.artist())); }
            catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        preferences.edit().putString(computer, saved.toString()).apply();
        return true;
    }

    List<Track> tracks(String computer, int limit) {
        if (computer.isEmpty()) return Collections.emptyList();
        List<Track> history = new ArrayList<>();
        try {
            JSONArray items = new JSONArray(preferences.getString(computer, "[]"));
            for (int index = 0; index < items.length() && history.size() < Math.min(MAX_TRACKS, limit); index++) {
                JSONObject row = items.optJSONObject(index);
                if (row == null || row.optString("id").isEmpty() || row.optString("title").isEmpty()) continue;
                history.add(new Track(row.optString("id"), row.optString("title"), row.optString("artist")));
            }
        } catch (JSONException invalid) { /* A damaged preference is displayed as empty history. */ }
        return history;
    }
}
