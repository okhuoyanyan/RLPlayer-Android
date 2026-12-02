package org.rlplayer.android;

import android.widget.LinearLayout;
import java.util.LinkedHashMap;

final class PlaybackDestinationSheet {
    private final MainActivity host;
    private final RemoteModeController controller;
    private final RemotePlaybackViews remote;
    private final PlayerSheet sheet;
    private final LinearLayout computers;
    private int search;

    static PlayerSheet show(MainActivity host, RemoteModeController controller, RemotePlaybackViews remote) {
        PlaybackDestinationSheet view = new PlaybackDestinationSheet(host, controller, remote);
        view.open();
        return view.sheet;
    }

    private PlaybackDestinationSheet(MainActivity host, RemoteModeController controller, RemotePlaybackViews remote) {
        this.host = host;
        this.controller = controller;
        this.remote = remote;
        sheet = new PlayerSheet(host, UiStrings.t("RLNet 电脑"));
        computers = host.ui().stack();
    }

    private void open() {
        MobileRtaNet.State stream = host.phoneCastState();
        if (stream != null) {
            RemoteModeController.Snapshot connection = controller.snapshot();
            String name = connection == null ? "RLNet" : connection.endpoint.name;
            host.section(sheet.body, name, null, null);
            host.hint(sheet.body, host.phoneCastFormat(stream));
            boolean paused = stream.phase == MobileRtaNet.Phase.PAUSED;
            sheet.option(paused ? UiStrings.t("继续播放") : UiStrings.t("暂停"), "", false,
                    () -> controller.setPhoneCastPaused(!paused));
            sheet.option(UiStrings.t("停止投放"), "", false, host::stopPhoneCast);
            sheet.present();
            return;
        }
        host.section(sheet.body, UiStrings.t("RLNet 电脑"), UiStrings.t("重新搜索"), this::find);
        sheet.body.addView(computers);
        sheet.present();
        find();
    }

    private void find() {
        int ticket = ++search;
        computers.removeAllViews();
        RemoteModeController.Snapshot linked = controller.snapshot();
        LinkedHashMap<String, RemoteModeController.Endpoint> hosts = new LinkedHashMap<>();
        if (linked != null && linked.online) {
            hosts.put(identity(linked.endpoint), linked.endpoint);
            addComputer(linked.endpoint, false);
        } else host.hint(computers, UiStrings.t("正在查找电脑…"));
        controller.discover((found, error) -> {
            if (!sheet.showing() || search != ticket) return;
            if (found != null) for (RemoteModeController.Endpoint endpoint : found) hosts.put(identity(endpoint), endpoint);
            computers.removeAllViews();
            java.util.HashSet<String> names = new java.util.HashSet<>(), duplicates = new java.util.HashSet<>();
            for (RemoteModeController.Endpoint endpoint : hosts.values())
                if (!names.add(endpoint.name)) duplicates.add(endpoint.name);
            for (boolean compatible : new boolean[]{true, false})
                for (RemoteModeController.Endpoint endpoint : hosts.values())
                    if (canReceive(endpoint) == compatible) addComputer(endpoint, duplicates.contains(endpoint.name));
            if (hosts.isEmpty()) host.hint(computers, UiStrings.t("未发现电脑。请确认手机和电脑在同一局域网，并查看电脑「手机控制」中的接收状态和防火墙提示。"));
        });
    }

    private static String identity(RemoteModeController.Endpoint endpoint) {
        return endpoint.computerId.isEmpty() ? endpoint.address : endpoint.computerId;
    }

    private boolean canReceive(RemoteModeController.Endpoint endpoint) {
        RemoteModeController.Snapshot connected = controller.snapshot();
        if (connected != null && connected.online && identity(connected.endpoint).equals(identity(endpoint)))
            return controller.canSendRlNet();
        // RLNet receivers with phone DSP and tap-to-authorize advertise their persistent computer ID.
        return !endpoint.computerId.isEmpty();
    }

    private void addComputer(RemoteModeController.Endpoint endpoint, boolean showAddress) {
        boolean supported = canReceive(endpoint);
        String caption = supported ? UiStrings.t("播放手机音源 · 使用手机设置") : UiStrings.t("请更新电脑版以接收手机音频");
        android.view.View row = host.line(computers, "pc", endpoint.name, showAddress ? caption + "\n" + endpoint.address : caption, supported ? () -> {
            MusicLibrary.Track track = host.current();
            if (track == null) { host.toast(UiStrings.t("请先选择手机上的歌曲")); return; }
            sheet.dismiss();
            remote.connect(endpoint, () -> {
                MusicLibrary.Track current = host.current();
                if (!host.closed() && current != null && track.id.equals(current.id)) host.beginPhoneCast();
            });
        } : null);
        if (!supported) row.setAlpha(.65f);
    }
}
