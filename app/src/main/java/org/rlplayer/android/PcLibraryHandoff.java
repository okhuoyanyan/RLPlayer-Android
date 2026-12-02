package org.rlplayer.android;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class PcLibraryHandoff {
    static final class Offer {
        final List<Candidate> candidates;
        final String computer, notice;
        private final PlaybackService player;
        private final Source source;
        private final long localRevision;
        private final int generation, session;
        private final String pcRevision;

        Offer(List<Candidate> candidates, String computer, String notice, PlaybackService player, Source source,
              long localRevision, int generation, int session, String pcRevision) {
            this.candidates = Collections.unmodifiableList(candidates);
            this.computer = computer; this.notice = notice; this.player = player; this.source = source;
            this.localRevision = localRevision; this.generation = generation; this.session = session; this.pcRevision = pcRevision;
        }
    }

    static final class Candidate {
        final String id, title, artist, album, sourceName, evidence;
        final double durationSeconds;
        final boolean exact;

        Candidate(JSONObject item, boolean exact, String evidence) {
            id = item.optString("id"); title = item.optString("title"); artist = item.optString("artist");
            album = item.optString("album"); sourceName = item.optString("sourceName");
            durationSeconds = item.optDouble("duration"); this.exact = exact; this.evidence = evidence;
        }
    }

    static final class Receipt {
        final String computer, title;
        final double positionSeconds;
        final boolean paused;
        Receipt(String computer, String title, double positionSeconds, boolean paused) {
            this.computer = computer; this.title = title; this.positionSeconds = positionSeconds; this.paused = paused;
        }
    }

    static final class Source {
        final MusicLibrary.Track track;
        final long bytes;
        final double duration;
        Source(MusicLibrary.Track track, long bytes, long durationMs) {
            this.track = track; this.bytes = bytes; duration = durationMs / 1000.0;
        }
    }

    private final Context app;
    private final RemoteModeController controller;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile int generation;
    private boolean committing;
    private Watch watch;

    PcLibraryHandoff(Context context, RemoteModeController controller) {
        app = context.getApplicationContext();
        this.controller = controller;
    }

    void cancel() { generation++; committing = false; stopWatch(); }

    void find(PlaybackService player, RemoteModeController.Callback<Offer> client) {
        cancel();
        int ticket = generation;
        boolean[] delivered = {false};
        RemoteModeController.Callback<Offer> callback = (value, error) -> {
            if (delivered[0] || ticket != generation) return;
            delivered[0] = true;
            stopWatch();
            if (value == null) generation++;
            client.done(value, error);
        };
        if (player == null) { callback.done(null, UiStrings.t("播放服务未连接")); return; }
        PlaybackService.State local = player.state();
        MusicLibrary.Track track = local.track;
        if (track == null || local.preparing || !(local.playing || local.paused)) {
            callback.done(null, UiStrings.t("请先打开准备交接的本机曲目"));
            return;
        }
        long duration = local.durationMs > 0 ? local.durationMs : track.durationMs;
        if (duration <= 0) { callback.done(null, UiStrings.t("无法确认本机曲目的实际时长")); return; }
        long localRevision = player.handoffRevision();
        RemoteModeController.Callback<RemoteModeController.Snapshot> connected = (state, error) -> {
            if (!finding(ticket, player, localRevision, callback)) return;
            if (state == null || !state.online) { callback.done(null, error.isEmpty() ? UiStrings.t("电脑未连接，请先配对") : error); return; }
            int session = controller.sessionRevision();
            Thread reader = new Thread(() -> {
                Source source = new Source(track, sourceBytes(track.uri), duration);
                main.post(() -> {
                    if (!finding(ticket, player, localRevision, callback)) return;
                    if (controller.sessionRevision() != session) { callback.done(null, UiStrings.t("电脑连接已改变")); return; }
                    controller.request("GET", "/status", null, (status, failed) -> {
                        if (!finding(ticket, player, localRevision, callback)) return;
                        if (status == null) { callback.done(null, failed); return; }
                        String revision = status.optString("handoffRevision");
                        if (!status.optBoolean("handoffAvailable") || revision.isEmpty()) {
                            callback.done(null, UiStrings.t("当前电脑版本或输出不支持接续，可继续使用电脑遥控"));
                            return;
                        }
                        List<String> queries = new ArrayList<>();
                        if (!track.title.trim().isEmpty()) queries.add(track.title.trim());
                        String filename = basename(track.sourceName);
                        int point = filename.lastIndexOf('.');
                        String stem = point > 0 ? filename.substring(0, point) : filename;
                        if (!stem.isEmpty() && !identity(stem).equals(identity(track.title))) queries.add(stem);
                        search(ticket, session, player, localRevision, source, state.endpoint.name, revision, queries,
                                0, 0, new LinkedHashMap<>(), callback);
                    });
                });
            }, "RLPlayer-PC-handoff-source");
            reader.start();
        };
        RemoteModeController.Snapshot current = controller.snapshot();
        boolean reconnect = current == null || !current.online;
        int session = controller.sessionRevision() + (reconnect ? 1 : 0);
        watch = new Watch(main, 20000,
                () -> player.handoffRevision() == localRevision && controller.sessionRevision() == session,
                () -> callback.done(null, UiStrings.t("手机播放或电脑连接已改变，请重新查找")),
                () -> callback.done(null, UiStrings.t("电脑曲库查询超时，请重试")));
        watch.start();
        if (reconnect) controller.reconnect(connected);
        else connected.done(current, "");
    }

    private boolean finding(int ticket, PlaybackService player, long localRevision, RemoteModeController.Callback<Offer> callback) {
        if (ticket != generation) return false;
        if (player.handoffRevision() != localRevision) { callback.done(null, UiStrings.t("手机播放已改变，请重新交接")); return false; }
        return true;
    }

    private void search(int ticket, int session, PlaybackService player, long localRevision, Source source,
                        String computer, String pcRevision, List<String> queries, int queryIndex, int offset,
                        LinkedHashMap<String, Candidate> results, RemoteModeController.Callback<Offer> callback) {
        if (!finding(ticket, player, localRevision, callback)) return;
        if (session != controller.sessionRevision()) { callback.done(null, UiStrings.t("电脑连接已改变")); return; }
        if (queryIndex >= queries.size() || results.size() >= 40) {
            if (results.isEmpty()) { callback.done(null, UiStrings.t("电脑曲库没有可核对的曲目，请确认已经加入电脑曲库")); return; }
            List<Candidate> candidates = new ArrayList<>(results.values());
            candidates.sort(Comparator.comparing((Candidate item) -> !item.exact));
            boolean uncertain = candidates.size() != 1 || !candidates.get(0).exact;
            callback.done(new Offer(candidates, computer, uncertain ? UiStrings.t("请选择并确认对应版本。资料不足时请核对电脑曲目。")
                    : UiStrings.t("已核对曲目资料。确认后从手机当前进度接续。"), player, source, localRevision, ticket, session, pcRevision), "");
            return;
        }
        String query = queries.get(queryIndex);
        while (query.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 240) {
            query = query.substring(0, query.offsetByCodePoints(query.length(), -1));
        }
        controller.request("GET", "/library?limit=50&offset=" + offset + "&q=" + RemoteModeTransport.encode(query),
                null, (reply, error) -> {
                    if (!finding(ticket, player, localRevision, callback)) return;
                    if (reply == null) { callback.done(null, error); return; }
                    JSONArray rows = reply.optJSONArray("items");
                    for (int i = 0; rows != null && i < rows.length() && results.size() < 40; i++) {
                        JSONObject row = rows.optJSONObject(i);
                        Candidate item = row == null ? null : match(source, row);
                        if (item != null) results.putIfAbsent(item.id, item);
                    }
                    if (reply.optBoolean("hasMore") && offset < 100) search(ticket, session, player, localRevision, source,
                            computer, pcRevision, queries, queryIndex, offset + 50, results, callback);
                    else search(ticket, session, player, localRevision, source, computer, pcRevision, queries,
                            queryIndex + 1, 0, results, callback);
                });
    }

    void confirm(Offer offer, Candidate candidate, RemoteModeController.Callback<Receipt> callback) {
        if (offer == null || candidate == null || !offer.candidates.contains(candidate) || !valid(offer)) {
            callback.done(null, UiStrings.t("播放或电脑连接已变化，请重新交接"));
            return;
        }
        if (committing) return;
        PlaybackService.State current = offer.player.state();
        if (current.track == null || !current.track.id.equals(offer.source.track.id) || !(current.playing || current.paused)) {
            callback.done(null, UiStrings.t("本机曲目已变化，请重新交接")); return;
        }
        double seconds = current.positionMs / 1000.0;
        if (seconds < 0 || seconds + 1 >= Math.min(offer.source.duration, candidate.durationSeconds)) {
            callback.done(null, UiStrings.t("曲目已接近结尾，请在下一首继续")); return;
        }
        boolean paused = !current.playing;
        String request = UUID.randomUUID().toString();
        try {
            JSONObject fields = new JSONObject().put("id", candidate.id).put("seconds", Double.toString(seconds))
                    .put("paused", paused ? "1" : "0").put("ifRevision", offer.pcRevision).put("requestId", request);
            committing = true;
            watch = new Watch(main, 19000, () -> valid(offer),
                    () -> stale(offer, callback),
                    () -> finish(null, UiStrings.t("电脑未确认接续，手机播放保持原状"), callback));
            watch.start();
            java.util.concurrent.atomic.AtomicLong sentAt = new java.util.concurrent.atomic.AtomicLong();
            controller.request("POST", "/handoff", fields, () -> {
                if (!valid(offer)) return false;
                sentAt.set(SystemClock.elapsedRealtime());
                return true;
            }, (reply, error) -> {
                if (!valid(offer)) { stale(offer, callback); return; }
                long started = sentAt.get();
                if (started <= 0 || reply != null && (!candidate.id.equals(reply.optString("id")) || !request.equals(reply.optString("handoffId")))) {
                    finish(null, error.isEmpty() ? UiStrings.t("电脑没有确认本次接续，手机播放保持原状") : error, callback);
                    return;
                }
                // A dropped HTTP reply does not tell us whether the PC applied
                // the command. Look for this exact receipt; never resend play.
                poll(offer, candidate, request, seconds, paused, started, reply != null, Double.NaN, error, callback);
            });
        } catch (org.json.JSONException malformed) { finish(null, UiStrings.t("无法生成接续请求"), callback); }
    }

    private void poll(Offer offer, Candidate candidate, String ticket, double target, boolean paused, long started,
                      boolean acknowledged, double before, String initialError, RemoteModeController.Callback<Receipt> callback) {
        if (!valid(offer)) { stale(offer, callback); return; }
        if (SystemClock.elapsedRealtime() - started >= 16000) {
            finish(null, initialError.isEmpty() ? UiStrings.t("电脑未确认接续，手机播放保持原状") : initialError, callback); return;
        }
        controller.request("GET", "/status", null, (state, failure) -> {
            if (!valid(offer)) { stale(offer, callback); return; }
            boolean receipt = state != null && ticket.equals(state.optString("handoffId")) && candidate.id.equals(state.optString("id"));
            if (!receipt) {
                if (state != null && acknowledged) {
                    finish(null, UiStrings.t("电脑曲目或播放状态已改变，手机播放保持原状"), callback); return;
                }
                if (state != null && !offer.pcRevision.equals(state.optString("handoffRevision"))) {
                    finish(null, initialError.isEmpty() ? UiStrings.t("电脑播放意图已改变，请重新接续") : initialError, callback); return;
                }
                main.postDelayed(() -> poll(offer, candidate, ticket, target, paused, started, acknowledged,
                        Double.NaN, initialError, callback), 260);
                return;
            }
            if (!state.optString("error").isEmpty()) { finish(null, UiStrings.t("电脑播放失败，手机播放保持原状"), callback); return; }
            double seconds = state.optDouble("pos", Double.NaN);
            boolean near = validPosition(seconds, target, paused, SystemClock.elapsedRealtime() - started);
            boolean ready = state.optBoolean("handoffReady");
            if (near && ready && (paused ? state.optBoolean("paused")
                    : state.optBoolean("playing") && !state.optBoolean("paused") && Double.isFinite(before) && seconds - before >= .07)) {
                if (!paused && !offer.player.pauseForHandoff(offer.localRevision)) { stale(offer, callback); return; }
                finish(new Receipt(offer.computer, candidate.title, seconds, paused), "", callback);
                return;
            }
            double sample = near && ready && state.optBoolean("playing") && !state.optBoolean("paused") ? seconds : Double.NaN;
            main.postDelayed(() -> poll(offer, candidate, ticket, target, paused, started, true, sample, initialError, callback), 170);
        });
    }

    static boolean validPosition(double actual, double target, boolean paused, long elapsedMs) {
        double ahead = paused ? .35 : Math.max(0, elapsedMs) / 1000.0 + .55;
        return Double.isFinite(actual) && actual >= target - .20 && actual <= target + ahead;
    }

    private boolean valid(Offer offer) {
        return generation == offer.generation && controller.sessionRevision() == offer.session
                && offer.player.handoffRevision() == offer.localRevision;
    }

    private void stale(Offer offer, RemoteModeController.Callback<Receipt> callback) {
        if (generation == offer.generation) finish(null, UiStrings.t("播放已变化，手机播放保持原状"), callback);
    }

    private void finish(Receipt receipt, String error, RemoteModeController.Callback<Receipt> callback) {
        cancel();
        callback.done(receipt, error);
    }

    private void stopWatch() {
        if (watch != null) { watch.close(); watch = null; }
    }

    /** The remote controller intentionally drops callbacks from obsolete sessions. */
    static final class Watch implements Runnable, AutoCloseable {
        private final Handler handler;
        private final long waitMs;
        private final java.util.function.BooleanSupplier valid;
        private final Runnable invalid, timeout;
        private long deadline;
        private boolean running;

        Watch(Handler handler, long waitMs, java.util.function.BooleanSupplier valid, Runnable invalid, Runnable timeout) {
            this.handler = handler; this.waitMs = waitMs; this.valid = valid; this.invalid = invalid; this.timeout = timeout;
        }

        void start() {
            running = true;
            deadline = SystemClock.elapsedRealtime() + waitMs;
            handler.post(this);
        }

        @Override public void run() {
            if (!running) return;
            long left = deadline - SystemClock.elapsedRealtime();
            if (valid.getAsBoolean() && left > 0) { handler.postDelayed(this, Math.min(left, 180)); return; }
            close();
            if (left <= 0) timeout.run(); else invalid.run();
        }

        @Override public void close() {
            running = false;
            handler.removeCallbacks(this);
        }
    }

    static Candidate match(Source source, JSONObject item) {
        MusicLibrary.Track track = source.track;
        if (item.optString("id").isEmpty()) return null;
        double duration = item.optDouble("duration");
        if (!(duration > 0) || !Double.isFinite(duration) || Math.abs(duration - source.duration) > .65
                || !cue(track.cueStart75, item.optDouble("cueStart"))
                || !cue(track.cueEnd75, item.optDouble("cueEnd"))) return null;
        int ra = track.sourceDsdRate > 0 ? track.sourceDsdRate : track.sampleRate, rb = item.optInt("sampleRate");
        if (ra > 0 && rb > 0 && ra != rb) return null;
        boolean name = same(basename(track.sourceName), basename(item.optString("sourceName")));
        boolean title = same(track.title, item.optString("title"));
        boolean artist = same(track.artist, item.optString("artist"));
        boolean album = same(track.album, item.optString("album"));
        long remoteBytes = item.optLong("bytes");
        boolean bytes = source.bytes > 0 && remoteBytes > 0 && source.bytes == remoteBytes;
        if (!title && !name) return null;
        boolean conflict = different(track.title, item.optString("title")) || different(track.artist, item.optString("artist"))
                || different(track.album, item.optString("album")) || (source.bytes > 0 && remoteBytes > 0 && !bytes);
        boolean exact = !conflict && ra > 0 && rb > 0 && (name && bytes || title && artist && album && name);
        return new Candidate(item, exact, exact ? (bytes ? UiStrings.t("已核对文件名、大小、采样率和时长") : UiStrings.t("已核对标签、文件名、采样率和时长"))
                : conflict ? UiStrings.t("标签或文件大小不同，请核对版本") : UiStrings.t("部分身份资料缺失，请核对版本"));
    }

    private static boolean cue(long local, double remote) { return local < 0 ? remote == -1 : Math.abs(local / 75.0 - remote) <= .006; }
    private static boolean same(String one, String other) { return !identity(one).isEmpty() && identity(one).equals(identity(other)); }
    private static boolean different(String one, String other) { return !identity(one).isEmpty() && !identity(other).isEmpty() && !same(one, other); }
    private static String identity(String value) {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC).trim().toLowerCase(Locale.ROOT);
    }

    private static String basename(String value) {
        String normalized = value.replace('\\', '/');
        return normalized.substring(normalized.lastIndexOf('/') + 1);
    }

    private long sourceBytes(Uri uri) {
        try {
            if ("file".equals(uri.getScheme())) return new File(uri.getPath()).length();
            try (Cursor cursor = app.getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                return cursor != null && cursor.moveToFirst() && !cursor.isNull(0) ? cursor.getLong(0) : -1;
            }
        } catch (RuntimeException failure) { return -1; }
    }
}
