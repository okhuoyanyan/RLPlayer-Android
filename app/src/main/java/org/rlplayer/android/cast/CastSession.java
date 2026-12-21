package org.rlplayer.android.cast;

import org.rlplayer.android.UiStrings;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.rlplayer.android.CueTrackSource;
import org.rlplayer.android.MusicLibrary;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.function.Supplier;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns the stream and transport independently of the Activity used to control it. */
public final class CastSession {
    private static CastSession instance;
    public static synchronized CastSession get(Context context) {
        if (instance == null) instance = new CastSession(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final File renderedCache;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final ArrayList<Runnable> listeners = new ArrayList<>();
    private final ArrayList<UpnpRenderer> devices = new ArrayList<>();
    private CastStream.Media media;
    private UpnpRenderer selected;
    private UpnpRenderer active;
    private boolean busy, selectingMedia;
    private Supplier<String> status = () -> UiStrings.t("选择手机音频与同一局域网的接收端。");
    private volatile int generation;
    // The worker owns these two resources. The UI only reads the corresponding active state.
    private CastStream stream;
    private UpnpRenderer transport;
    private MusicLibrary.Track sourceTrack;
    private long remotePositionMs, remoteDurationMs, remoteSyncedAtMs;
    private boolean remotePaused;

    private CastSession(Context context) {
        this.context = context;
        renderedCache = new File(context.getCacheDir(), "cast-rendered");
        File[] abandoned = renderedCache.listFiles((directory, name) -> ownedName(name));
        if (abandoned != null) for (File entry : abandoned) {
            try {
                if (withinCache(entry)) entry.delete();
            } catch (IOException ignored) { }
        }
    }

    public File renderCacheDir() throws IOException {
        if (!renderedCache.isDirectory() && !renderedCache.mkdirs() && !renderedCache.isDirectory()) {
            throw new IOException(UiStrings.t("无法创建投放缓存目录"));
        }
        return renderedCache;
    }

    private static boolean ownedName(String name) {
        return name.startsWith("cast-") && (name.endsWith(".wav") || name.endsWith(".dsf"));
    }

    private boolean withinCache(File file) throws IOException {
        if (file == null || !file.isFile() || !ownedName(file.getName())) return false;
        if (java.nio.file.Files.isSymbolicLink(file.toPath())
                || java.nio.file.Files.isSymbolicLink(renderedCache.toPath())) return false;
        File canonical = file.getCanonicalFile();
        File cache = renderedCache.getCanonicalFile();
        // Android may expose the same app cache as both /data/data and /data/user/0.
        return cache.equals(canonical.getParentFile()) && file.getName().equals(canonical.getName())
                && context.getCacheDir().getCanonicalFile().equals(cache.getParentFile());
    }
    public void addListener(Runnable listener) { listeners.add(listener); }
    public void removeListener(Runnable listener) { listeners.remove(listener); }
    public boolean active() { return active != null; }
    public boolean isPaused() { return remotePaused; }
    public MusicLibrary.Track track() { return sourceTrack; }
    public void associateTrack(MusicLibrary.Track track) {
        this.sourceTrack = track;
        if (track != null && track.durationMs > 0 && remoteDurationMs <= 0) remoteDurationMs = track.durationMs;
        changed();
    }
    public long durationMs() {
        if (remoteDurationMs > 0) return remoteDurationMs;
        return sourceTrack != null ? sourceTrack.durationMs : 0L;
    }
    public long positionMs() {
        if (active == null) return 0L;
        if (remotePaused) return remotePositionMs;
        long est = remotePositionMs + Math.max(0L, SystemClock.elapsedRealtime() - remoteSyncedAtMs);
        long dur = durationMs();
        return dur > 0 ? Math.min(dur, est) : est;
    }
    public String route() { return active == null ? "" : UiStrings.f("手机曲库 → %1$s", active) + " · " + mediaFormat(); }
    public String status() { return status.get(); }
    public String receiverFormats() {
        return selected == null ? "" : selected.formats().description();
    }
    public String mediaFormat() { return media == null ? "" : media.format(); }

    String mediaName() { return media == null ? "" : media.name; }
    boolean busy() { return busy; }
    UpnpRenderer selection() { return selected; }
    List<UpnpRenderer> devices() { return Collections.unmodifiableList(new ArrayList<>(devices)); }

    void select(UpnpRenderer receiver) {
        if (receiver == selected) return;
        selected = receiver;
        changed();
        resolveFormats(receiver);
    }

    private void resolveFormats(UpnpRenderer receiver) {
        if (receiver == null) return;
        network.execute(() -> {
            receiver.refreshFormats();
            ui.post(() -> { if (selected == receiver) changed(); });
        });
    }

    void load(Uri uri) {
        replaceMedia(() -> CastStream.Media.read(context.getContentResolver(), uri));
    }

    void loadTrack(MusicLibrary.Track track) {
        associateTrack(track);
        if (track.isCueTrack()) replaceMedia(() -> cueMedia(track), () -> UiStrings.t("正在准备当前 CUE 分轨…"));
        else load(track.uri);
    }

    void loadCueId(String id) {
        replaceMedia(() -> {
            MusicLibrary.Track track = MusicLibrary.get(context).trackById(id);
            if (track == null || !track.isCueTrack()) throw new IOException(UiStrings.t("曲库中找不到此分轨，请重新选曲"));
            return cueMedia(track);
        }, () -> UiStrings.t("正在准备当前 CUE 分轨…"));
    }

    private CastStream.Media cueMedia(MusicLibrary.Track track) throws Exception {
        File wav = File.createTempFile("cast-", ".wav", renderCacheDir());
        boolean handedOff = false;
        try {
            int rate = CueTrackSource.writeWave(context, track, wav);
            CastStream.Media file = CastStream.Media.rendered(wav, track.title, false, rate, true);
            handedOff = true;
            return file;
        } finally {
            if (!handedOff) java.nio.file.Files.deleteIfExists(wav.toPath());
        }
    }

    public boolean loadRendered(File exclusivelyOwnedCacheFile, String title, boolean dsf, int targetRate) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException(UiStrings.t("投放文件交接须在主线程调用"));
        }
        try {
            if (!withinCache(exclusivelyOwnedCacheFile)) throw new IOException(UiStrings.t("投放文件必须来自专用缓存"));
            File canonical = exclusivelyOwnedCacheFile.getCanonicalFile();
            if (media != null && canonical.equals(media.ownedFile)) return true;
            CastStream.Media prepared = CastStream.Media.rendered(canonical, title, dsf, targetRate);
            replaceMedia(() -> prepared);
            return true;
        } catch (IOException invalid) {
            replaceMedia(() -> { throw invalid; }, () -> UiStrings.f("读取音频失败 · %1$s", reason(invalid)));
            return false;
        }
    }

    private interface Selection { CastStream.Media open() throws Exception; }

    private void replaceMedia(Selection next) {
        replaceMedia(next, () -> UiStrings.t("正在确认手机音频…"));
    }

    private void replaceMedia(Selection next, Supplier<String> pendingStatus) {
        int ticket = ++generation;
        CastStream.Media previous = media;
        media = null;
        active = null;
        selectingMedia = true;
        mark(true, pendingStatus);
        CastKeepAliveService.end(context);
        network.execute(() -> {
            try { closeTransport(true); } catch (Exception ignored) { }
            if (previous != null) previous.release();
            try {
                CastStream.Media file = next.open();
                ui.post(() -> {
                    if (generation != ticket) { file.release(); return; }
                    media = file;
                    selectingMedia = false;
                    mark(false, () -> UiStrings.f("已选择 %1$s", file.name));
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (generation != ticket) return;
                    selectingMedia = false;
                    mark(false, () -> UiStrings.f("读取音频失败 · %1$s", reason(error)));
                });
            }
        });
    }

    void discover() {
        if (busy) return;
        int ticket = generation;
        mark(true, () -> UiStrings.t("正在搜索局域网接收端…"));
        network.execute(() -> {
            try {
                List<UpnpRenderer> found = UpnpRenderer.discover(context);
                ui.post(() -> {
                    if (generation != ticket) return;
                    for (UpnpRenderer receiver : found) remember(receiver);
                    if (selected == null && !devices.isEmpty()) selected = devices.get(0);
                    mark(false, () -> found.isEmpty() ? UiStrings.t("未发现接收端。可输入设备描述地址。") : UiStrings.f("发现 %1$s 台接收端。", found.size()));
                    resolveFormats(selected);
                });
            } catch (Exception error) {
                ui.post(() -> { if (generation == ticket) mark(false, () -> UiStrings.f("搜索失败 · %1$s", reason(error))); });
            }
        });
    }

    void add(String address) {
        if (busy) return;
        if (address.trim().isEmpty()) { mark(false, () -> UiStrings.t("请输入接收端设备描述的完整地址。")); return; }
        int ticket = generation;
        mark(true, () -> UiStrings.t("正在读取设备描述…"));
        network.execute(() -> {
            try {
                UpnpRenderer receiver = UpnpRenderer.describe(address.trim());
                receiver.refreshFormats();
                ui.post(() -> {
                    if (generation != ticket) return;
                    remember(receiver);
                    selected = receiver;
                    mark(false, () -> UiStrings.f("已识别 %1$s", receiver));
                });
            } catch (Exception error) {
                ui.post(() -> { if (generation == ticket) mark(false, () -> UiStrings.f("读取设备描述失败 · %1$s", reason(error))); });
            }
        });
    }

    private void remember(UpnpRenderer receiver) {
        String address = receiver.controlUrl.toExternalForm();
        devices.removeIf(device -> device.controlUrl.toExternalForm().equals(address));
        devices.add(receiver);
        if (selected != null && selected.controlUrl.toExternalForm().equals(address)) selected = receiver;
    }

    void start() {
        if (busy || selected == null || media == null) return;
        UpnpRenderer receiver = selected;
        CastStream.Media file = media;
        int ticket = ++generation;
        AtomicBoolean fetched = new AtomicBoolean();
        active = receiver;
        mark(true, () -> UiStrings.f("正在联系 %1$s\u2026", receiver));
        CastKeepAliveService.begin(context);
        network.execute(() -> {
            try {
                closeTransport(true);
                if (generation != ticket) return;
                String mime = receiver.refreshFormats().mime(file);
                if (generation != ticket) return;
                stream = new CastStream(file, receiver.controlUrl, mime, count -> {
                    if (fetched.compareAndSet(false, true)) ui.post(() -> {
                        if (generation == ticket && !busy) mark(false, () -> transferStatus(receiver));
                    });
                });
                receiver.setMedia(stream.url, file.name, mime, file.length);
                transport = receiver;
                if (generation != ticket) { closeTransport(true); return; }
                receiver.play();
                remotePositionMs = 0L;
                remoteDurationMs = sourceTrack != null ? sourceTrack.durationMs : 0L;
                remoteSyncedAtMs = SystemClock.elapsedRealtime();
                remotePaused = false;
                ui.post(() -> {
                    if (generation != ticket) return;
                    mark(false, () -> fetched.get() ? transferStatus(receiver) : UiStrings.f("%1$s 已接受播放请求，等待从手机取流。", receiver));
                    poll(receiver, ticket, fetched, new CastTransportObservation(SystemClock.elapsedRealtime()));
                });
            } catch (Exception error) {
                try { closeTransport(true); } catch (Exception ignored) {}
                ui.post(() -> {
                    if (generation != ticket) return;
                    active = null;
                    retireRendered();
                    mark(false, () -> UiStrings.f("投放失败 · %1$s", reason(error)));
                    CastKeepAliveService.end(context);
                });
            }
        });
    }

    private void poll(UpnpRenderer receiver, int ticket, AtomicBoolean fetched, CastTransportObservation observation) {
        ui.postDelayed(() -> {
            if (generation != ticket || active == null) return;
            network.execute(() -> {
                String state;
                try { state = receiver.transportState(); }
                catch (Exception error) { state = ""; }
                UpnpRenderer.PositionInfo posInfo = null;
                try { posInfo = receiver.positionInfo(); }
                catch (Exception ignored) { }
                String transportState = state;
                UpnpRenderer.PositionInfo sampledPos = posInfo;
                ui.post(() -> {
                    if (generation != ticket || active == null) return;
                    if (sampledPos != null) {
                        remotePositionMs = sampledPos.positionMs;
                        if (sampledPos.durationMs > 0) remoteDurationMs = sampledPos.durationMs;
                        remoteSyncedAtMs = SystemClock.elapsedRealtime();
                    }
                    long now = SystemClock.elapsedRealtime();
                    boolean read = fetched.get();
                    switch (observation.observe(transportState, read, now)) {
                        case FAILED: finish(ticket, () -> UiStrings.t("接收端报告播放失败。")); return;
                        case FINISHED: finish(ticket, () -> UiStrings.t("接收端已结束本次投放。")); return;
                        case UNCONFIRMED:
                            finish(ticket, () -> UiStrings.t("接收端已取流，但未确认播放。短曲可能在状态查询之间结束。"));
                            return;
                        case NO_FETCH: finish(ticket, () -> UiStrings.t("接收端未从手机取流，已收回链接。")); return;
                        case PLAYING:
                            remotePaused = false;
                            mark(false, () -> UiStrings.f("%1$s 正在播放手机音频。", receiver));
                            changed();
                            break;
                        case PAUSED:
                            remotePaused = true;
                            mark(false, () -> UiStrings.f("%1$s 已暂停。", receiver));
                            changed();
                            break;
                        case WAIT:
                            if (!read && now - observation.started > 5000) {
                                mark(false, () -> UiStrings.f("%1$s 尚未通过取流链接读取音频。", receiver));
                            }
                            break;
                    }
                    poll(receiver, ticket, fetched, observation);
                });
            });
        }, observation.pollDelayMs());
    }

    private void finish(int ticket, Supplier<String> text) {
        if (generation != ticket) return;
        ++generation;
        active = null;
        network.execute(() -> { try { closeTransport(false); } catch (Exception ignored) {} });
        retireRendered();
        mark(false, text);
        CastKeepAliveService.end(context);
    }

    public void pause() {
        UpnpRenderer receiver = active;
        if (receiver == null) return;
        remotePaused = true;
        changed();
        network.execute(() -> {
            try { receiver.pause(); } catch (Exception ignored) {}
        });
    }

    public void resume() {
        UpnpRenderer receiver = active;
        if (receiver == null) return;
        remotePaused = false;
        remoteSyncedAtMs = SystemClock.elapsedRealtime();
        changed();
        network.execute(() -> {
            try { receiver.play(); } catch (Exception ignored) {}
        });
    }

    public void seekTo(long targetMs) {
        UpnpRenderer receiver = active;
        if (receiver == null) return;
        long clamped = Math.max(0L, durationMs() > 0 ? Math.min(durationMs(), targetMs) : targetMs);
        remotePositionMs = clamped;
        remoteSyncedAtMs = SystemClock.elapsedRealtime();
        changed();
        network.execute(() -> {
            try { receiver.seek(clamped); } catch (Exception ignored) {}
        });
    }

    public void stop() {
        remotePositionMs = 0L;
        remoteDurationMs = 0L;
        remotePaused = false;
        if (active == null) {
            if (selectingMedia) {
                ++generation;
                selectingMedia = false;
                mark(false, () -> UiStrings.t("已放弃选择音频。"));
            } else if (media != null && media.ownedFile != null) {
                retireRendered();
                mark(false, () -> UiStrings.t("已放弃处理后的音频。"));
            }
            return;
        }
        int ticket = ++generation;
        mark(true, () -> UiStrings.t("正在停止投放…"));
        network.execute(() -> {
            Supplier<String> text;
            try { closeTransport(true); text = () -> UiStrings.t("投放已停止，取流链接已收回。"); }
            catch (Exception error) { text = () -> UiStrings.f("取流链接已收回，等待接收端确认 · %1$s", reason(error)); }
            Supplier<String> finished = text;
            ui.post(() -> {
                if (generation != ticket) return;
                active = null;
                retireRendered();
                mark(false, finished);
                CastKeepAliveService.end(context);
            });
        });
    }

    private void retireRendered() {
        CastStream.Media retired = media;
        if (retired == null || retired.ownedFile == null) return;
        media = null;
        network.execute(retired::release);
    }

    private void closeTransport(boolean stop) throws Exception {
        CastStream previous = stream; stream = null;
        if (previous != null) previous.close();
        UpnpRenderer receiver = transport; transport = null;
        if (stop && receiver != null) receiver.stop();
    }

    private void mark(boolean loading, Supplier<String> text) {
        if (busy == loading && status().equals(text.get())) return;
        busy = loading; status = text;
        changed();
    }
    private void changed() { for (Runnable listener : new ArrayList<>(listeners)) listener.run(); }
    private static String transferStatus(UpnpRenderer receiver) {
        return receiver.desktopReceiver ? UiStrings.t("正在传送完整音频，电脑收齐后处理。") : UiStrings.f("%1$s 正从手机读取音频。", receiver);
    }
    private static String reason(Exception failure) {
        String message = failure.getLocalizedMessage();
        if (message == null || message.isEmpty()) message = failure.getClass().getSimpleName();
        return message.length() <= 220 ? message : message.substring(0, 220);
    }
}
