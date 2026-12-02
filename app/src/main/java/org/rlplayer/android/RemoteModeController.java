package org.rlplayer.android;

import android.content.Context;
import android.content.ContentResolver;
import android.net.Network;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

final class RemoteModeController implements AutoCloseable {
    interface Callback<T> { void done(T value, String error); }

    static final class Endpoint {
        final String address, name, computerId;
        final boolean mediaChoices, libraryAudio, libraryAudioPrepare;
        Endpoint(String address, String name) { this(address, name, false); }
        Endpoint(String address, String name, boolean mediaChoices) {
            this(address, name, mediaChoices, "");
        }
        Endpoint(String address, String name, boolean mediaChoices, String computerId) {
            this(address, name, mediaChoices, computerId, false);
        }
        Endpoint(String address, String name, boolean mediaChoices, String computerId, boolean libraryAudio) {
            this(address, name, mediaChoices, computerId, libraryAudio, false);
        }
        Endpoint(String address, String name, boolean mediaChoices, String computerId, boolean libraryAudio,
                 boolean libraryAudioPrepare) {
            this.address = address; this.name = name; this.mediaChoices = mediaChoices;
            this.computerId = computerId;
            this.libraryAudio = libraryAudio;
            this.libraryAudioPrepare = libraryAudioPrepare;
        }
    }

    static final class Snapshot {
        final Endpoint endpoint;
        final JSONObject status, queue;
        final boolean online;
        final String error;
        Snapshot(Endpoint endpoint, JSONObject status, JSONObject queue, boolean online, String error) {
            this.endpoint = endpoint; this.status = status; this.queue = queue; this.online = online; this.error = error;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService scanner = Executors.newSingleThreadExecutor();
    private final ExecutorService pairing = Executors.newSingleThreadExecutor();
    private final ExecutorService images = Executors.newFixedThreadPool(2);
    private final ExecutorService thumbnails = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.Semaphore coverSlots = new java.util.concurrent.Semaphore(2);
    private final ExecutorService media = Executors.newSingleThreadExecutor();
    private final ExecutorService libraryPages = Executors.newSingleThreadExecutor();
    private final ExecutorService catalogWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService catalogPages = Executors.newFixedThreadPool(3);
    private final ExecutorService audioSend = Executors.newSingleThreadExecutor();
    private final ExecutorService sourcePreparation = Executors.newSingleThreadExecutor();
    private final RemoteModeCredentials credentials;
    private final Context context;
    private final List<Callback<List<Endpoint>>> discoveryCallbacks = new ArrayList<>();
    private final java.util.Map<String, List<Callback<android.graphics.Bitmap>>> pendingCovers = new java.util.HashMap<>();
    private record Discovered(List<Endpoint> endpoints, long at) { }
    private volatile Discovered discovered = new Discovered(List.of(), 0);
    private Snapshot state;
    private JSONObject profiles;
    private long profilesAt;
    private boolean profilesPending;
    private boolean queueVisible, queuePending;
    private String queueError = "";
    private volatile RemoteCatalog cachedCatalog;
    private volatile long catalogAt;
    private volatile int catalogSession = -1;
    private String token;
    private MobileRtaNet.Session audioSession;
    private MobileRtaNet.State audioState;
    private PhoneCastAudio.Request phoneCast;
    private PlaybackService phoneCastPlayer;
    private Consumer<MobileRtaNet.State> phoneCastUpdate;
    private IntConsumer phoneCastStep, phoneCastSelect;
    private long audioRevision;
    private Runnable listener;
    private ConnectionAttempt connection;
    private volatile int generation;
    private boolean refreshing, closed;
    private boolean foreground = true;
    private final Runnable tick = this::refresh;

    RemoteModeController(Context context) {
        this.context = context.getApplicationContext();
        credentials = new RemoteModeCredentials(this.context);
    }
    boolean active() { return state != null; }
    boolean hasSavedPairing() { return credentials.present(); }
    Snapshot snapshot() { return state; }
    JSONObject profiles() { return profiles; }
    String queueError() { return queueError; }
    int sessionRevision() { return generation; }
    boolean isConnecting() { return connection != null; }
    void setListener(Runnable listener) { this.listener = listener; }

    boolean canSendRtaNet() {
        return !closed && state != null && state.online && token != null && state.status.optBoolean("rtanetPcm");
    }

    MobileRtaNet.State rtaNetState() { return audioState; }

    boolean canSendRlNet() {
        return !closed && state != null && state.online && token != null && state.status.optInt("rlnetAudio") >= 2;
    }

    MobileRtaNet.State rlNetState() { return audioState; }

    void startPhoneCast(PlaybackService player, Consumer<MobileRtaNet.State> update) {
        startPhoneCast(player, player == null ? null : player.phoneCastRequest(), update, false);
    }

    void startPhoneCast(PlaybackService player, MusicLibrary.Track track, long positionMs,
                        Consumer<MobileRtaNet.State> update) {
        startPhoneCast(player, player == null ? null : player.phoneCastRequest(track, positionMs), update, false);
    }

    private void startPhoneCast(PlaybackService player, PhoneCastAudio.Request request,
                                Consumer<MobileRtaNet.State> update, boolean paused) {
        if (!canSendRlNet() || request == null) {
            update.accept(MobileRtaNet.unavailable(request == null ? UiStrings.t("请先选择手机音源")
                    : UiStrings.t("当前电脑未连接或未提供 RLNet 音频接收")));
            return;
        }
        if (audioSession != null) audioSession.cancel();
        if (phoneCastPlayer != null && phoneCastPlayer != player) phoneCastPlayer.updatePhoneCast(null, null);
        phoneCastPlayer = player;
        phoneCast = request;
        phoneCastUpdate = update;
        MobileRtaNet.Session session = createAudioSession(true, update);
        session.setPaused(paused);
        audioState = MobileRtaNet.starting(request);
        player.updatePhoneCast(this, audioState);
        update.accept(audioState);
        audioSend.execute(() -> session.run(request));
    }

    void setPhoneCastPaused(boolean paused) {
        if (audioSession != null && phoneCast != null) audioSession.setPaused(paused);
    }

    void seekPhoneCast(long positionMs) {
        if (audioSession == null || phoneCast == null) return;
        startPhoneCast(phoneCastPlayer, phoneCast.at(positionMs), phoneCastUpdate, audioSession.isPaused());
    }

    void applyPhoneCastProcessing() {
        if (audioSession == null || phoneCast == null || phoneCastPlayer == null) return;
        long position = audioState == null ? phoneCast.positionMs : audioState.positionMs();
        PhoneCastAudio.Request next = phoneCastPlayer.phoneCastRequest(phoneCast.track, position);
        startPhoneCast(phoneCastPlayer, next, phoneCastUpdate, audioSession.isPaused());
    }

    void stopPhoneCast() { stopRtaNet(); }

    void setPhoneCastNavigation(IntConsumer step, IntConsumer select) {
        phoneCastStep = step;
        phoneCastSelect = select;
    }

    void stepPhoneCast(int direction) { if (phoneCastStep != null) phoneCastStep.accept(direction); }
    void selectPhoneCast(int index) { if (phoneCastSelect != null) phoneCastSelect.accept(index); }

    void startRtaNet(ContentResolver resolver, Uri wav, Consumer<MobileRtaNet.State> update) {
        startRtaNet(resolver, wav, 0, update);
    }

    void startRtaNet(ContentResolver resolver, Uri wav, double startSeconds, Consumer<MobileRtaNet.State> update) {
        if (!canSendRtaNet() || wav == null) {
            update.accept(MobileRtaNet.unavailable(UiStrings.t("当前电脑未连接或未提供 RLNet PCM")));
            return;
        }
        if (audioSession != null) {
            if (audioState != null) update.accept(audioState);
            return;
        }
        MobileRtaNet.Session session = createAudioSession(false, update);
        audioState = MobileRtaNet.starting(null);
        update.accept(audioState);
        audioSend.execute(() -> session.run(resolver, wav, startSeconds));
    }

    private MobileRtaNet.Session createAudioSession(boolean modern, Consumer<MobileRtaNet.State> update) {
        long ticket = ++audioRevision;
        String address = state.endpoint.address;
        MobileRtaNet.Session session = new MobileRtaNet.Session(address, token, () -> network(address), modern,
                progress -> main.post(() -> {
                    if (closed || audioRevision != ticket) return;
                    audioState = progress;
                    PlaybackService player = phoneCastPlayer;
                    if (!progress.isActive()) {
                        audioSession = null;
                        phoneCast = null;
                        phoneCastUpdate = null;
                    }
                    update.accept(progress);
                    if (modern && player != null && audioRevision == ticket) {
                        if (!progress.isActive()) phoneCastPlayer = null;
                        player.updatePhoneCast(progress.isActive() ? this : null, progress.isActive() ? progress : null);
                    }
                }));
        audioSession = session;
        return session;
    }

    void stopRtaNet() {
        if (audioSession != null) audioSession.cancel();
    }

    private void resetRtaNet() {
        stopRtaNet();
        ++audioRevision;
        audioSession = null;
        audioState = null;
        phoneCast = null;
        phoneCastUpdate = null;
        if (phoneCastPlayer != null) phoneCastPlayer.updatePhoneCast(null, null);
        phoneCastPlayer = null;
    }

    void setForeground(boolean visible) {
        foreground = visible;
        main.removeCallbacks(tick);
        if (visible) refresh();
    }

    void discover(Callback<List<Endpoint>> callback) {
        if (closed) return;
        discoveryCallbacks.add(callback);
        if (discoveryCallbacks.size() > 1) return;
        scanner.execute(() -> {
            try {
                List<Endpoint> endpoints = RemoteModeDiscovery.scan(context);
                main.post(() -> finishDiscovery(endpoints, ""));
            } catch (Exception failure) {
                main.post(() -> finishDiscovery(null, UiStrings.t("无法搜索局域网，请检查手机和电脑是否在同一网络")));
            }
        });
    }

    private void finishDiscovery(List<Endpoint> endpoints, String error) {
        if (closed) return;
        if (endpoints != null && !endpoints.isEmpty()) cacheDiscovery(endpoints);
        List<Callback<List<Endpoint>>> callbacks = new ArrayList<>(discoveryCallbacks);
        discoveryCallbacks.clear();
        for (Callback<List<Endpoint>> callback : callbacks) callback.done(endpoints, error);
    }

    private Network network(String address) {
        return RemoteModeDiscovery.localNetwork(context, address);
    }

    private static final class ConnectionAttempt {
        volatile boolean canceled;
        void check() throws InterruptedException {
            if (canceled || Thread.currentThread().isInterrupted()) throw new InterruptedException();
        }
    }

    Runnable connect(Endpoint selected, Runnable waiting, Callback<Snapshot> callback) {
        if (closed) return () -> { };
        ConnectionAttempt attempt = startConnection();
        pairing.execute(() -> {
            String secret = null;
            Network route = null;
            boolean savedGrant = false;
            try {
                attempt.check();
                String address = RemoteModeTransport.address(selected.address);
                route = network(address);
                JSONObject hello = hello(route, address);
                Endpoint endpoint = endpoint(address, hello, selected.name);
                if (!selected.computerId.isEmpty() && !selected.computerId.equals(endpoint.computerId))
                    throw new RemoteModeApproval.Failure(UiStrings.t("无法验证电脑身份，请重新扫描"));
                JSONObject saved = credentials.find(endpoint);
                if (saved != null) {
                    try {
                        Snapshot snapshot = openSaved(endpoint, saved);
                        attempt.check();
                        credentials.save(saved.put("address", endpoint.address).put("name", endpoint.name)
                                .put("mediaChoices", endpoint.mediaChoices));
                        connectionReady(attempt, snapshot, saved.getString("token"), callback);
                        return;
                    } catch (RemoteModeTransport.Failure failed) {
                        if (!invalidPairing(failed)) throw failed;
                    }
                }
                if (!hello.optBoolean("pairApproval") || endpoint.computerId.isEmpty())
                    throw new RemoteModeApproval.Failure(UiStrings.t("请更新电脑版 RLPlayer 后使用免输码连接"));
                attempt.check();
                secret = RemoteModeApproval.nonce();
                JSONObject grant = RemoteModeApproval.request(route, address, hello, secret, android.os.Build.MODEL,
                        () -> main.post(() -> { if (connection == attempt && !closed && !attempt.canceled) waiting.run(); }),
                        () -> attempt.canceled);
                attempt.check();
                String key = grant.getString("token");
                JSONObject authorized = new JSONObject().put("address", address).put("name", endpoint.name)
                        .put("computerId", endpoint.computerId).put("deviceId", grant.getString("id"))
                        .put("token", key).put("mediaChoices", endpoint.mediaChoices);
                Snapshot snapshot = openSaved(endpoint, authorized);
                attempt.check();
                credentials.save(authorized);
                savedGrant = true;
                connectionReady(attempt, snapshot, key, callback);
            } catch (Exception failed) {
                connectionFailed(attempt, failed, callback);
            } finally {
                if (secret != null && !savedGrant) RemoteModeApproval.cancel(route, selected.address, secret);
            }
        });
        return () -> { if (connection == attempt) cancelConnection(); };
    }

    private ConnectionAttempt startConnection() {
        cancelConnection();
        connection = new ConnectionAttempt();
        return connection;
    }

    private void cancelConnection() {
        if (connection == null) return;
        connection.canceled = true;
        connection = null;
    }

    private void connectionReady(ConnectionAttempt attempt, Snapshot snapshot, String key, Callback<Snapshot> callback) {
        main.post(() -> {
            if (closed || connection != attempt || attempt.canceled) return;
            connection = null;
            if (state == null || !state.endpoint.address.equals(snapshot.endpoint.address) || !key.equals(token)) {
                resetRtaNet();
                ++generation;
            }
            connected(generation, snapshot, key, callback);
        });
    }

    private void connectionFailed(ConnectionAttempt attempt, Exception failure, Callback<Snapshot> callback) {
        main.post(() -> {
            if (closed || connection != attempt || attempt.canceled) return;
            connection = null;
            callback.done(null, message(failure));
        });
    }

    private JSONObject hello(Network route, String address) throws Exception {
        JSONObject reply = checked(RemoteModeTransport.json(route, address, "GET", "/hello", null, null));
        if (reply.optInt("protocol") != 1) throw new RemoteModeApproval.Failure(UiStrings.t("电脑版本未启用手机遥控协议"));
        return reply;
    }

    private static Endpoint endpoint(String address, JSONObject hello, String fallback) {
        String id = hello.optString("computerId");
        String name = hello.optString("name", fallback).trim();
        if (name.isEmpty() || name.length() > 64) name = fallback;
        return new Endpoint(address, name, hello.optBoolean("mediaChoices"), RemoteModeApproval.validId(id) ? id : "",
                hello.optBoolean("libraryAudio"), hello.optBoolean("libraryAudioPrepare"));
    }

    private Snapshot openSaved(Endpoint endpoint, JSONObject saved) throws Exception {
        String identity = saved.optString("computerId");
        if (!identity.isEmpty()) {
            if (!identity.equals(endpoint.computerId)) throw new RemoteModeApproval.Failure(UiStrings.t("无法验证电脑身份，请重新扫描"));
            RemoteModeApproval.verify(network(endpoint.address), endpoint, saved);
        } else if (!endpoint.address.equals(saved.getString("address"))) {
            throw new RemoteModeApproval.Failure(UiStrings.t("无法验证电脑身份，请重新扫描"));
        }
        return load(endpoint, saved.getString("token"));
    }

    void pair(String input, String code, Callback<Snapshot> callback) {
        if (closed) return;
        final String address;
        try { address = RemoteModeTransport.address(input); }
        catch (IllegalArgumentException invalid) { callback.done(null, invalid.getMessage()); return; }
        if (code == null || !code.trim().matches("[0-9]{6}")) { callback.done(null, UiStrings.t("请输入电脑显示的六位配对码")); return; }
        resetRtaNet();
        int ticket = ++generation;
        worker.execute(() -> {
            try {
                if (ticket != generation) return;
                Network network = network(address);
                JSONObject hello = checked(RemoteModeTransport.json(network, address, "GET", "/hello", null, null));
                if (hello.optInt("protocol") != 1) throw new java.io.IOException(UiStrings.t("电脑版本未启用手机遥控协议"));
                JSONObject paired = checked(RemoteModeTransport.json(network, address, "POST", "/pair", null,
                        new JSONObject().put("code", code.trim()).put("name", "RLPlayer Android")));
                String key = paired.getString("token");
                if (key.length() < 16 || key.length() > 512 || !key.matches("[A-Za-z0-9._~+/=-]+"))
                    throw new java.io.IOException(UiStrings.t("电脑返回了无效的配对凭据"));
                Endpoint endpoint = new Endpoint(address, hello.optString("name", "RLPlayer"), hello.optBoolean("mediaChoices"));
                Snapshot snapshot = load(endpoint, key);
                main.post(() -> {
                    if (ticket != generation || closed) return;
                    worker.execute(() -> {
                        try {
                            if (ticket != generation) return;
                            credentials.save(new JSONObject().put("address", address).put("name", endpoint.name)
                                    .put("token", key).put("mediaChoices", endpoint.mediaChoices));
                            main.post(() -> connected(ticket, snapshot, key, callback));
                        } catch (Exception failed) { failed(ticket, failed, callback); }
                    });
                });
            } catch (Exception failed) { failed(ticket, failed, callback); }
        });
    }

    Runnable reconnect(Callback<Snapshot> callback) {
        if (closed) return () -> { };
        ConnectionAttempt attempt = startConnection();
        pairing.execute(() -> {
            try {
                attempt.check();
                JSONObject saved = credentials.read();
                if (saved == null) throw new RemoteModeApproval.Failure(UiStrings.t("没有已保存的电脑配对"));
                Snapshot snapshot = reconnectSaved(attempt, saved);
                attempt.check();
                credentials.save(saved.put("address", snapshot.endpoint.address).put("name", snapshot.endpoint.name)
                        .put("mediaChoices", snapshot.endpoint.mediaChoices));
                connectionReady(attempt, snapshot, saved.getString("token"), callback);
            } catch (Exception failure) { connectionFailed(attempt, failure, callback); }
        });
        return () -> { if (connection == attempt) cancelConnection(); };
    }

    private Snapshot reconnectSaved(ConnectionAttempt attempt, JSONObject saved) throws Exception {
        String original = saved.getString("address"), name = saved.getString("name"), identity = saved.optString("computerId");
        java.util.Set<String> attempted = new java.util.HashSet<>();
        attempted.add(original);
        if (!identity.isEmpty() && original.startsWith("http://")) {
            Discovered recent = discovered;
            if (android.os.SystemClock.elapsedRealtime() - recent.at() < 15_000) {
                try {
                    Snapshot moved = openDiscovered(saved, attempt, recent.endpoints(), attempted);
                    if (moved != null) return moved;
                } catch (InterruptedException canceled) { throw canceled; }
                catch (Exception unreachable) { /* A recent advertisement may have gone stale. */ }
            }
        }
        try {
            Endpoint savedEndpoint;
            try {
                savedEndpoint = endpoint(original, hello(network(original), original), name);
            } catch (Exception omitted) {
                if (!identity.isEmpty()) throw omitted;
                savedEndpoint = new Endpoint(original, name, saved.optBoolean("mediaChoices"));
            }
            attempt.check();
            return openSaved(savedEndpoint, saved);
        } catch (InterruptedException canceled) { throw canceled; }
        catch (Exception firstFailure) {
            if (identity.isEmpty()) throw firstFailure;
            attempt.check();
            try {
                Snapshot found = openDiscovered(saved, attempt, scanAndCache(), attempted);
                if (found != null) return found;
            } catch (InterruptedException canceled) { throw canceled; }
            catch (Exception rediscoveryFailure) { firstFailure.addSuppressed(rediscoveryFailure); }
            throw firstFailure;
        }
    }

    private List<Endpoint> scanAndCache() throws Exception {
        List<Endpoint> candidates = RemoteModeDiscovery.scan(context);
        if (!candidates.isEmpty()) cacheDiscovery(candidates);
        return candidates;
    }

    private void cacheDiscovery(List<Endpoint> candidates) {
        discovered = new Discovered(List.copyOf(candidates), android.os.SystemClock.elapsedRealtime());
    }

    private Snapshot openDiscovered(JSONObject saved, ConnectionAttempt attempt, List<Endpoint> candidates,
                                    java.util.Set<String> attempted) throws Exception {
        String identity = saved.getString("computerId");
        Exception failure = null;
        for (Endpoint candidate : candidates) {
            if (!identity.equals(candidate.computerId) || !attempted.add(candidate.address)) continue;
            if (attempt != null) attempt.check();
            try {
                Endpoint found = endpoint(candidate.address, hello(network(candidate.address), candidate.address), candidate.name);
                return openSaved(found, saved);
            } catch (InterruptedException canceled) { throw canceled; }
            catch (Exception unavailable) { failure = unavailable; }
        }
        if (failure != null) throw failure;
        return null;
    }

    void refresh() {
        if (closed || !foreground || state == null || refreshing) return;
        refreshing = true;
        int ticket = generation;
        Snapshot before = state;
        String key = token;
        worker.execute(() -> {
            if (ticket != generation) return;
            Snapshot result;
            boolean unauthenticated = false;
            try { result = load(before.endpoint, key); }
            catch (Exception failed) {
                unauthenticated = invalidPairing(failed);
                result = new Snapshot(before.endpoint, before.status, before.queue, false, message(failed));
                if (!before.online && !unauthenticated && !before.endpoint.computerId.isEmpty()) {
                    try {
                        JSONObject saved = credentials.find(before.endpoint);
                        if (saved != null && key.equals(saved.getString("token")) && ticket == generation) {
                            Snapshot recovered = openDiscovered(saved, null, scanAndCache(),
                                    new java.util.HashSet<>(java.util.Set.of(before.endpoint.address)));
                            if (recovered != null && ticket == generation) {
                                credentials.save(saved.put("address", recovered.endpoint.address).put("name", recovered.endpoint.name)
                                        .put("mediaChoices", recovered.endpoint.mediaChoices));
                                result = recovered;
                            }
                        }
                    } catch (Exception recoveryFailure) {
                        if (invalidPairing(recoveryFailure)) {
                            unauthenticated = true;
                            result = new Snapshot(before.endpoint, before.status, before.queue, false, message(recoveryFailure));
                        }
                    }
                }
            }
            Snapshot next = result;
            boolean retry = !unauthenticated;
            main.post(() -> {
                if (ticket != generation || closed) return;
                refreshing = false;
                if (!before.endpoint.address.equals(next.endpoint.address)) {
                    resetRtaNet();
                    connected(++generation, next, key, (snapshot, error) -> { });
                    return;
                }
                JSONObject queue = state == null ? next.queue : state.queue;
                state = new Snapshot(next.endpoint, next.status, queue, next.online, next.error);
                if (!next.online) stopRtaNet();
                publish();
                refreshProfiles(false);
                refreshQueue();
                if (foreground && retry)
                    main.postDelayed(tick, next.online ? 1600 : 5000);
            });
        });
    }

    void request(String method, String path, JSONObject fields, Callback<JSONObject> callback) {
        request(method, path, fields, () -> true, callback);
    }

    void prepareLibraryAudio(JSONObject fields, Callback<JSONObject> callback) {
        call(sourcePreparation, (address, key) -> checked(RemoteModeTransport.json(network(address), address,
                "POST", "/source/prepare", key, fields)), callback, false);
    }

    void request(String method, String path, JSONObject fields, java.util.function.BooleanSupplier valid,
                 Callback<JSONObject> callback) {
        boolean ancillary = "GET".equals(method) && (path.startsWith("/artist?") || path.startsWith("/lyrics?")
                || path.startsWith("/media/"));
        boolean library = "GET".equals(method) && path.startsWith("/library?");
        boolean writeProfiles = "POST".equals(method) && "/studio".equals(path);
        call(library ? libraryPages : ancillary ? media : worker, (address, key) -> {
            if (!valid.getAsBoolean()) throw new java.io.IOException(UiStrings.t("远程请求已取消"));
            Network route = network(address);
            JSONObject response = checked(RemoteModeTransport.json(route, address, method, path, key, fields));
            return writeProfiles ? checked(RemoteModeTransport.json(route, address, "GET", path, key, null)) : response;
        },
                (reply, error) -> {
                    if (writeProfiles && reply != null) cacheProfiles(reply);
                    callback.done(reply, error);
                }, "POST".equals(method));
    }

    void requestPlaybackSeek(JSONObject fields, java.util.function.BooleanSupplier valid, Callback<JSONObject> callback) {
        call(worker, (address, key) -> {
            if (!valid.getAsBoolean()) throw new java.io.IOException(UiStrings.t("远程请求已取消"));
            Network route = network(address);
            checked(RemoteModeTransport.json(route, address, "POST", "/command", key, fields));
            if (!valid.getAsBoolean()) throw new java.io.IOException(UiStrings.t("远程请求已取消"));
            return checked(RemoteModeTransport.json(route, address, "GET", "/status", key, null));
        }, callback, true);
    }

    void refreshProfiles(boolean force) {
        if (state == null || !state.online || profilesPending || (!force && profilesAt != 0
                && android.os.SystemClock.elapsedRealtime() - profilesAt < 4000)) return;
        profilesPending = true;
        request("GET", "/studio", null, (reply, error) -> {
            profilesPending = false;
            profilesAt = android.os.SystemClock.elapsedRealtime();
            if (reply != null && reply.optJSONArray("slots") != null) cacheProfiles(reply);
        });
    }

    private void cacheProfiles(JSONObject reply) {
        JSONObject previous = profiles;
        profilesAt = android.os.SystemClock.elapsedRealtime();
        if (previous == null || !previous.toString().equals(reply.toString())) {
            profiles = reply;
            publish();
        }
    }

    void setQueueVisible(boolean visible) {
        queueVisible = visible;
        if (visible) refreshQueue();
    }

    private void refreshQueue() {
        if (!queueVisible || queuePending || state == null || !state.online) return;
        queuePending = true;
        call(media, (address, key) -> checked(RemoteModeTransport.json(network(address), address, "GET", "/queue", key, null)),
                (queue, error) -> {
                    queuePending = false;
                    if (state == null || !state.online || !queueVisible) return;
                    queueError = error;
                    if (queue != null) state = new Snapshot(state.endpoint, state.status, queue, true, "");
                    publish();
                }, false);
    }

    void invalidateCatalog() {
        cachedCatalog = null;
        catalogSession = -1;
    }

    void catalog(boolean force, java.util.function.BooleanSupplier valid, Callback<RemoteCatalog> callback) {
        int ticket = generation;
        call(catalogWorker, (address, key) -> {
            if (!valid.getAsBoolean() || ticket != generation) throw new InterruptedException();
            long now = android.os.SystemClock.elapsedRealtime();
            RemoteCatalog existing = cachedCatalog;
            if (!force && catalogSession == ticket && existing != null && now - catalogAt < 120_000) return existing;
            Network route = network(address);
            RemoteCatalog result = RemoteCatalog.load(offset -> checked(RemoteModeTransport.json(route, address,
                    "GET", "/library?limit=" + RemoteCatalog.FETCH_SIZE + "&offset=" + offset, key, null)),
                    () -> ticket == generation && valid.getAsBoolean(), catalogPages);
            if (ticket == generation && valid.getAsBoolean()) {
                cachedCatalog = result;
                catalogAt = android.os.SystemClock.elapsedRealtime();
                catalogSession = ticket;
            }
            return result;
        }, callback, false);
    }

    void cover(String id, Callback<android.graphics.Bitmap> callback) {
        if (closed) return;
        List<Callback<android.graphics.Bitmap>> pending = pendingCovers.get(id);
        if (pending != null) { pending.add(callback); return; }
        List<Callback<android.graphics.Bitmap>> waiting = new ArrayList<>();
        waiting.add(callback);
        pendingCovers.put(id, waiting);
        int revision = generation;
        image((address, key) -> coverBytes(address, key, id, () -> revision == generation), (bitmap, error) -> {
            if (!pendingCovers.remove(id, waiting)) {
                if (bitmap != null) bitmap.recycle();
                return;
            }
            for (int i = 0; i < waiting.size(); i++) {
                android.graphics.Bitmap result = bitmap;
                if (bitmap != null && i + 1 < waiting.size()) result = bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
                waiting.get(i).done(result, error);
            }
        });
    }

    void invalidateCover(String id) {
        if (id.isEmpty()) pendingCovers.clear(); else pendingCovers.remove(id);
    }

    void thumbnail(String id, java.util.function.BooleanSupplier visible, Callback<android.graphics.Bitmap> callback) {
        int revision = generation;
        image(thumbnails, (address, key) -> coverBytes(address, key, id,
                () -> revision == generation && visible.getAsBoolean()), 96, callback);
    }

    private byte[] coverBytes(String address, String key, String id, java.util.function.BooleanSupplier valid) throws Exception {
        coverSlots.acquire();
        try {
            return valid.getAsBoolean() ? RemoteModeTransport.cover(network(address), address, key, id) : null;
        } finally {
            coverSlots.release();
        }
    }

    void portrait(String id, Callback<android.graphics.Bitmap> callback) {
        image((address, key) -> RemoteModeTransport.portrait(network(address), address, key, id), callback);
    }

    void mediaPreview(String id, String choice, Callback<android.graphics.Bitmap> callback) {
        image((address, key) -> RemoteModeTransport.mediaPreview(network(address), address, key, id, choice), callback);
    }

    private void image(Operation<byte[]> fetch, Callback<android.graphics.Bitmap> callback) {
        image(images, fetch, 800, callback);
    }

    private void image(ExecutorService executor, Operation<byte[]> fetch, int maxEdge, Callback<android.graphics.Bitmap> callback) {
        call(executor, (address, key) -> {
            byte[] bytes = fetch.call(address, key);
            if (bytes == null) return null;
            android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
            if (options.outWidth < 1 || options.outHeight < 1 || options.outWidth > 16384 || options.outHeight > 16384)
                throw new java.io.IOException(UiStrings.t("电脑返回的图片尺寸无效"));
            options.inJustDecodeBounds = false;
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > maxEdge) options.inSampleSize *= 2;
            return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        }, callback, false);
    }

    private interface Operation<T> { T call(String address, String token) throws Exception; }

    private <T> void call(Operation<T> operation, Callback<T> callback, boolean refreshAfter) {
        call(worker, operation, callback, refreshAfter);
    }

    private <T> void call(ExecutorService executor, Operation<T> operation, Callback<T> callback, boolean refreshAfter) {
        if (closed) return;
        if (state == null || !state.online) {
            main.post(() -> { if (!closed) callback.done(null, UiStrings.t("电脑未连接")); });
            return;
        }
        int ticket = generation;
        String address = state.endpoint.address, key = token;
        executor.execute(() -> {
            try {
                if (ticket != generation) return;
                T result = operation.call(address, key);
                main.post(() -> {
                    if (ticket != generation || closed) return;
                    callback.done(result, "");
                    if (refreshAfter) { main.removeCallbacks(tick); refresh(); }
                });
            } catch (Exception failed) {
                main.post(() -> {
                    if (ticket == generation && !closed) {
                        if (executor == worker && invalidPairing(failed)) markDisconnected(failed);
                        callback.done(null, message(failed));
                        if (refreshAfter && !invalidPairing(failed)) refresh();
                    }
                });
            }
        });
    }

    private Snapshot load(Endpoint endpoint, String key) throws Exception {
        Network network = network(endpoint.address);
        JSONObject status = checked(RemoteModeTransport.json(network, endpoint.address, "GET", "/status", key, null));
        return new Snapshot(endpoint, status, new JSONObject(), true, "");
    }

    private void connected(int ticket, Snapshot snapshot, String key, Callback<Snapshot> callback) {
        if (ticket != generation || closed) return;
        if (!java.util.Objects.equals(key, token) || state == null || !snapshot.endpoint.address.equals(state.endpoint.address)) {
            pendingCovers.clear();
            profiles = null;
            profilesAt = 0;
            profilesPending = false;
        }
        queuePending = false;
        queueError = "";
        token = key;
        state = snapshot;
        refreshing = false;
        main.removeCallbacks(tick);
        if (foreground) main.postDelayed(tick, 1600);
        publish();
        callback.done(snapshot, "");
        refreshProfiles(false);
        refreshQueue();
    }

    private <T> void failed(int ticket, Exception failure, Callback<T> callback) {
        main.post(() -> {
            if (ticket != generation || closed) return;
            refreshing = false;
            if (state != null && foreground && !invalidPairing(failure)) {
                main.removeCallbacks(tick);
                main.postDelayed(tick, 1600);
            }
            callback.done(null, message(failure));
        });
    }

    private static JSONObject checked(JSONObject result) throws Exception {
        if (!result.optBoolean("ok")) throw new java.io.IOException(UiStrings.t("电脑无法完成此操作"));
        return result;
    }

    private static String message(Exception failure) {
        if (failure instanceof RemoteModeTransport.Failure) return UiStrings.nativeError(failure.getMessage());
        if (failure instanceof RemoteModeApproval.Failure) return failure.getMessage();
        if (failure instanceof RemoteCatalog.PageFailure) return failure.getMessage();
        if (failure instanceof java.net.SocketTimeoutException) return UiStrings.t("电脑连接超时，可检查网络后重试");
        if (failure instanceof javax.net.ssl.SSLException) return UiStrings.t("电脑 HTTPS 证书未通过系统校验");
        if (failure instanceof java.net.UnknownHostException) return UiStrings.t("找不到电脑域名");
        if (failure instanceof java.net.ConnectException) return UiStrings.t("无法连接电脑，请确认电脑已开启 RLNet 接收");
        return UiStrings.t("无法完成电脑连接，请检查局域网后重试");
    }

    private static boolean invalidPairing(Exception failure) {
        return failure instanceof RemoteModeTransport.Failure
                && (((RemoteModeTransport.Failure) failure).status == 401 || ((RemoteModeTransport.Failure) failure).status == 403);
    }

    private void markDisconnected(Exception failure) {
        if (state == null) return;
        stopRtaNet();
        state = new Snapshot(state.endpoint, state.status, state.queue, false, message(failure));
        main.removeCallbacks(tick);
        publish();
    }

    private void publish() { if (listener != null) listener.run(); }

    void disconnect() {
        pendingCovers.clear();
        cancelConnection();
        ++generation;
        resetRtaNet();
        refreshing = false;
        state = null;
        token = null;
        profiles = null;
        profilesAt = 0;
        profilesPending = false;
        invalidateCatalog();
        queuePending = false;
        queueError = "";
        main.removeCallbacks(tick);
        publish();
    }

    @Override public void close() {
        listener = null;
        disconnect();
        closed = true;
        discoveryCallbacks.clear();
        scanner.shutdownNow();
        pairing.shutdownNow();
        images.shutdownNow();
        thumbnails.shutdownNow();
        sourcePreparation.shutdownNow();
        media.shutdownNow();
        libraryPages.shutdownNow();
        catalogWorker.shutdownNow();
        catalogPages.shutdownNow();
        worker.shutdownNow();
        audioSend.shutdown();
    }
}
