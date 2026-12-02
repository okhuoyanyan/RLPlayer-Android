package org.rlplayer.android;

import java.util.List;

/** Keeps a phone queue on the selected computer while the listening-room remote stays independent. */
final class PhoneCastPlayback {
    private final MainActivity host;
    private final RemoteModeController controller;
    private long operation;
    private MobileRtaNet.State state;

    PhoneCastPlayback(MainActivity host, RemoteModeController controller) {
        this.host = host;
        this.controller = controller;
        controller.setPhoneCastNavigation(direction -> step(direction, false), index -> {
            PlaybackService player = host.outputService();
            if (player != null) select(player.state().queue, index);
        });
    }

    MobileRtaNet.State active() { return state != null && state.isActive() ? state : null; }

    void start() {
        PlaybackService player = host.outputService();
        PlaybackService.State local = host.playback();
        if (player == null || local == null || local.track == null || host.remoteMode()) return;
        if (!controller.canSendRlNet()) {
            host.toast(UiStrings.t("这台电脑尚未启用 RLNet 音频接收，请检查电脑版本和输出设置。"));
            return;
        }
        send(player, local.queue, local.index, local.positionMs, true);
    }

    void select(List<MusicLibrary.Track> tracks, int index) {
        PlaybackService player = host.outputService();
        if (player != null && index >= 0 && index < tracks.size()) send(player, tracks, index, 0, false);
    }

    void step(int direction, boolean natural) {
        PlaybackService player = host.outputService();
        if (player == null) return;
        if (!natural && direction < 0 && active() != null && state.positionMs() > 3000) {
            controller.seekPhoneCast(0);
            return;
        }
        int index = player.phoneCastNextIndex(direction, natural);
        if (index >= 0) select(player.state().queue, index);
        else if (natural) {
            PlaybackService.State local = player.state();
            if (local.track != null) player.stagePhoneCastQueue(local.queue, local.index, 0);
        }
    }

    private void send(PlaybackService player, List<MusicLibrary.Track> tracks, int index, long position, boolean initial) {
        long ticket = ++operation;
        long revision = player.handoffRevision();
        boolean[] confirmed = {false};
        java.util.function.Consumer<MobileRtaNet.State> update = next -> {
            if (host.closed() || ticket != operation || host.outputService() != player) return;
            MobileRtaNet.Phase previous = state == null ? null : state.phase;
            state = next;
            if (!confirmed[0] && next.phase == MobileRtaNet.Phase.STREAMING) {
                if (initial && (revision != player.handoffRevision() ||
                        (player.state().playing && !player.pauseForHandoff(revision)))) {
                    stop(false);
                    return;
                }
                confirmed[0] = true;
                player.stagePhoneCastQueue(tracks, index, next.positionMs());
                if (initial) host.toast(next.physicalOutput ? UiStrings.t("电脑已开始播放") : UiStrings.t("电脑已接收音频 · 无声输出"));
            }
            if (next.phase == MobileRtaNet.Phase.FAILED) {
                if (confirmed[0]) remember(next);
                host.toast(UiStrings.nativeError(next.detail));
            } else if (next.phase == MobileRtaNet.Phase.STOPPED && confirmed[0]) {
                remember(next);
            } else if (next.phase == MobileRtaNet.Phase.FINISHED && confirmed[0]) {
                remember(next);
                step(1, true);
                if (ticket != operation) return;
            }
            host.phoneCastUpdated(previous != next.phase);
        };
        if (initial) controller.startPhoneCast(player, update);
        else controller.startPhoneCast(player, tracks.get(index), position, update);
    }

    void pauseOrResume() {
        if (active() != null) controller.setPhoneCastPaused(state.phase != MobileRtaNet.Phase.PAUSED);
    }

    void seek(long position) { if (active() != null) controller.seekPhoneCast(position); }

    void stop(boolean remember) {
        MobileRtaNet.State last = active();
        if (last == null) return;
        ++operation;
        state = null;
        controller.stopPhoneCast();
        if (remember && last.renderedFrames > 0) remember(last);
        host.phoneCastUpdated(true);
    }

    private void remember(MobileRtaNet.State last) {
        PlaybackService player = host.outputService();
        if (player == null) return;
        PlaybackService.State local = player.state();
        if (local.track != null && last.track != null && local.track.id.equals(last.track.id))
            player.stagePhoneCastQueue(local.queue, local.index, last.positionMs());
    }
}
