package org.rlplayer.android;

import android.view.View;
import android.widget.ImageView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

final class RemotePlaybackViews {
    static final int PICK_PEQ = 718;
    private java.util.function.Consumer<android.net.Uri> pendingPeqImport;
    private final MainActivity host;
    private final RemoteModeController controller;
    private final RemoteLibraryPages libraryPages;
    private final RemoteListeningHistory listeningHistory;
    private final RemoteMediaChoices mediaChoices;
    private final RemoteLyricsView remoteLyrics;
    private TextView miniTitle, miniDetail, listenTitle, nowTitle;
    private PlayerUi.Icon miniToggle, nowToggle;
    private TextView nowStatus;
    private TextView listenStatus;
    private LinearLayout listenHistory, listenOpen;
    private PlayerUi.Icon listenToggle;
    private View listenConnect;
    private String shownHistoryComputer = "";
    private android.widget.SeekBar nowSeek;
    private RemoteSignalFacts.Position seekGesture, seekState, keySeekMedia;
    private Runnable pendingKeySeek;
    private volatile long seekRequest;
    private final RemoteSeekPreview seekPreview = new RemoteSeekPreview();
    private ResumeCorrection resumeCorrection;
    private PlayerSheet queueSheet, connectSheet, settingsSheet, signalSheet, searchSheet;
    private PhoneSourcePreparation preparingSource;
    private LinearLayout settingsSeek, settingsVolume;
    private TextView deviceChainSummary;
    private boolean menuVolume;
    private RemoteSignalFacts.Position menuPosition, menuVolumePosition;
    private boolean menuOnline, menuCd;
    private java.util.List<RemoteSignalFacts.Line> shownSignal = java.util.Collections.emptyList();
    private String renderedQueue = "";
    private int queueOffset;
    private android.widget.ImageView nowCover;
    private String loadedCover = "";
    private LibraryBrowser browsing;
    private int libraryCategory;
    private LinearLayout studioBody;
    private JSONObject studioProfiles;
    private final android.util.LruCache<String, CachedPage> songPages = new android.util.LruCache<>(12);
    private final android.util.LruCache<String, android.graphics.Bitmap> thumbnails = new android.util.LruCache<>(80);
    private record CachedPage(JSONObject page, long time) { }
    private record ResumeCorrection(RemoteSignalFacts.Position media, int session, long request, long deadline, double seconds) { }

    RemotePlaybackViews(MainActivity host, RemoteModeController controller) {
        this.host = host;
        this.controller = controller;
        libraryPages = new RemoteLibraryPages(host, controller);
        listeningHistory = new RemoteListeningHistory(host);
        mediaChoices = new RemoteMediaChoices(host, controller, this::mediaChanged,
                (parent, item) -> trackOptions(parent, item, false, "", 0, 1));
        remoteLyrics = new RemoteLyricsView(host, controller, mediaChoices, this::seek, this::previewPosition, this::toggle);
    }

    String header() {
        RemoteModeController.Snapshot state = controller.snapshot();
        if (state == null) return UiStrings.t("电脑遥控");
        String status = state.online ? UiStrings.t("远程播放") : UiStrings.t("已断线");
        return status + " · " + state.endpoint.name;
    }

    void begin() {
        connect(host::acceptRemoteMode);
    }

    void connect(Runnable onConnected) {
        connect(null, onConnected);
    }

    void connect(RemoteModeController.Endpoint selected, Runnable onConnected) {
        if (connectSheet != null && connectSheet.showing()) connectSheet.dismiss();
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("连接电脑播放器"));
        connectSheet = sheet;
        Runnable[] cancel = {null};
        sheet.onDismiss(() -> {
            if (cancel[0] != null) cancel[0].run();
            if (connectSheet == sheet) connectSheet = null;
        });
        TextView message = host.ui().label("", 13, host.ui().muted, false);
        message.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.body.addView(message);
        LinearLayout discoveries = host.ui().stack();
        int[] scanVersion = {0};
        RemoteModeController.Callback<RemoteModeController.Snapshot> complete = (value, error) -> {
            cancel[0] = null;
            if (!sheet.showing()) return;
            if (value == null) message.setText(error);
            else { sheet.dismiss(); onConnected.run(); }
        };
        java.util.function.Consumer<RemoteModeController.Endpoint> open = endpoint -> {
            if (cancel[0] != null) return;
            ++scanVersion[0];
            message.setText(UiStrings.f("正在连接 %1$s…", endpoint.name));
            cancel[0] = controller.connect(endpoint,
                    () -> message.setText(UiStrings.f("请在 %1$s 上点「允许」", endpoint.name)), complete);
        };
        Runnable scan = () -> {
            if (cancel[0] != null) return;
            int version = ++scanVersion[0];
            message.setText(UiStrings.t("正在寻找局域网播放器…"));
            controller.discover((endpoints, failure) -> {
                if (!sheet.showing() || version != scanVersion[0]) return;
                discoveries.removeAllViews();
                if (endpoints == null || endpoints.isEmpty()) {
                    message.setText(failure.isEmpty() ? UiStrings.t("未发现电脑。请确认手机和电脑在同一局域网，并查看电脑「手机控制」中的接收状态和防火墙提示。") : failure);
                    return;
                }
                message.setText(UiStrings.t("选择要连接的电脑"));
                var ordered = new java.util.ArrayList<>(endpoints);
                ordered.sort(java.util.Comparator.comparing(item -> item.computerId.isEmpty()));
                for (RemoteModeController.Endpoint item : ordered) {
                    String detail = "RLNet · " + java.net.URI.create(item.address).getRawAuthority();
                    host.line(discoveries, "device", item.name, detail, () -> open.accept(item));
                }
            });
        };
        if (selected != null) host.line(discoveries, "device", selected.name, "RLNet", () -> open.accept(selected));
        else if (controller.hasSavedPairing()) host.line(sheet.body, "device", UiStrings.t("重连上次授权的电脑"), "", () -> {
            if (cancel[0] != null) return;
            ++scanVersion[0];
            message.setText(UiStrings.t("正在重连…"));
            cancel[0] = controller.reconnect(complete);
        });
        host.line(sheet.body, null, UiStrings.t("重新扫描"), "", scan);
        if (selected == null) {
            LinearLayout manual = host.ui().stack();
            sheet.body.addView(manual);
            host.line(manual, null, UiStrings.t("找不到电脑？按地址连接"), "", () -> {
                manual.removeAllViews();
                android.widget.EditText field = host.ui().input(UiStrings.t("请输入电脑 IP 与端口或 HTTPS 地址"));
                field.setSingleLine(true);
                field.setContentDescription(UiStrings.t("电脑地址"));
                field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
                field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
                manual.addView(field);
                Runnable enter = () -> {
                    try {
                        String address = RemoteModeTransport.address(field.getText().toString());
                        open.accept(new RemoteModeController.Endpoint(address, java.net.URI.create(address).getRawAuthority()));
                    } catch (IllegalArgumentException invalid) {
                        host.ui().inputError(field, invalid.getMessage());
                    }
                };
                field.setOnEditorActionListener((view, action, event) -> {
                    if (action != android.view.inputmethod.EditorInfo.IME_ACTION_GO) return false;
                    enter.run();
                    return true;
                });
                host.line(manual, null, UiStrings.t("连接"), "", enter);
            });
        }
        sheet.body.addView(discoveries);
        sheet.present();
        if (selected == null) scan.run();
        else open.accept(selected);
    }

    void draw(int tab) {
        if (tab != MainActivity.LISTEN) unbindListeningHome();
        boolean expanded = host.wide() && host.contentWidthDp() >= 540;
        if (tab == MainActivity.LIBRARY && expanded) {
            library(host.room(), true);
            return;
        }
        LinearLayout body = host.scroll(host.room());
        switch (tab) {
            case 1: library(body, false); break;
            case 6: favorites(body); break;
            case 2:
            case 7:
                studio(body);
                break;
            case 3: device(body); break;
            default:
                PlayerUi ui = host.ui();
                listenHistory = ui.stack();
                LinearLayout playlists = ui.stack();
                if (expanded) {
                    LinearLayout columns = ui.row();
                    columns.setTag("remote-listen-landscape");
                    columns.setGravity(android.view.Gravity.TOP);
                    columns.addView(listenHistory, ui.weight());
                    ui.gap(columns, 20);
                    columns.addView(playlists, ui.weight());
                    body.addView(columns);
                } else {
                    body.addView(listenHistory);
                    body.addView(playlists);
                }
                updateListeningHistory(true);
                libraryPages.home(playlists);
                break;
        }
    }

    private void unbindListeningHome() {
        listenHistory = null;
        listenTitle = null;
        listenStatus = null;
        listenOpen = null;
        listenToggle = null;
        listenConnect = null;
        libraryPages.home(null);
    }

    private void updateListeningHistory(boolean force) {
        RemoteModeController.Snapshot snapshot = controller.snapshot();
        String computer = RemoteListeningHistory.computer(snapshot);
        boolean recorded = snapshot != null && snapshot.online && listeningHistory.observe(computer, status());
        if (listenHistory == null || (!force && !recorded && shownHistoryComputer.equals(computer))) return;
        shownHistoryComputer = computer;
        listenHistory.removeAllViews();
        java.util.List<RemoteListeningHistory.Track> tracks = listeningHistory.tracks(computer, host.largeScreen() ? 5 : 3);
        host.listeningHeading(listenHistory, UiStrings.t("最近播放"), tracks.isEmpty() ? null : () -> showListeningHistory(computer),
                null, null);
        if (tracks.isEmpty()) host.hint(listenHistory, UiStrings.t("暂无最近播放"));
        else {
            host.hint(listenHistory, UiStrings.t("本机遥控记录"));
            for (RemoteListeningHistory.Track track : tracks) {
                host.line(listenHistory, "music", track.title(), track.artist(), () -> playFromHistory(computer, track));
            }
        }
    }

    private void showListeningHistory(String computer) {
        java.util.List<RemoteListeningHistory.Track> tracks = listeningHistory.tracks(computer, 128);
        if (tracks.isEmpty()) return;
        String[] choices = new String[tracks.size()];
        for (int index = 0; index < tracks.size(); index++) {
            RemoteListeningHistory.Track track = tracks.get(index);
            choices[index] = track.title() + "\n" + track.artist();
        }
        host.dialog().setTitle(UiStrings.t("最近播放")).setItems(choices,
                (dialog, index) -> playFromHistory(computer, tracks.get(index)))
                .setNegativeButton(UiStrings.t("关闭"), null).show();
    }

    private void playFromHistory(String computer, RemoteListeningHistory.Track track) {
        RemoteModeController.Snapshot state = controller.snapshot();
        if (state == null || !state.online || !computer.equals(RemoteListeningHistory.computer(state))) {
            host.toast(UiStrings.t("电脑未连接"));
            return;
        }
        command("play", "id", track.id());
    }

    View listeningPlayer() {
        PlayerUi ui = host.shellUi();
        LinearLayout row = ui.row();
        boolean compact = host.compactLandscape();
        int control = host.shellControlDp();
        int cover = host.largeScreen() ? 52 : compact ? 34 : 42;
        int padding = compact ? 0 : host.largeScreen() ? 7 : 5;
        row.setMinimumHeight(ui.dp(host.listeningBarHeightDp()));
        row.setPaddingRelative(ui.dp(13), ui.dp(padding), ui.dp(9), ui.dp(padding));
        row.setBackgroundColor(ui.panel);
        listenOpen = ui.row();
        listenOpen.setMinimumHeight(ui.dp(Math.max(control, compact ? 48 : 52)));
        View device = ui.icon("pc", ui.accent);
        device.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        listenOpen.addView(device, ui.size(cover, cover));
        ui.gap(listenOpen, 10);
        LinearLayout words = ui.stack();
        if (!compact) words.addView(ui.oneLine(UiStrings.t("电脑正在播放"), 11, ui.muted, false));
        listenTitle = ui.oneLine("", 15, ui.ink, true);
        listenStatus = ui.oneLine("", 11, ui.muted, false);
        words.addView(listenTitle);
        words.addView(listenStatus);
        listenOpen.addView(words, ui.weight());
        ui.click(listenOpen, UiStrings.t("展开电脑正在播放"), () -> host.navigate(MainActivity.NOW));
        row.addView(listenOpen, ui.weight());
        listenToggle = (PlayerUi.Icon) ui.disc(false, this::toggle);
        row.addView(listenToggle, ui.size(control, control));
        listenConnect = ui.iconButton("device", UiStrings.t("连接电脑播放器"), this::begin);
        row.addView(listenConnect, ui.size(control, control));
        refreshListeningPlayer();
        return row;
    }

    private void refreshListeningPlayer() {
        if (listenTitle == null) return;
        RemoteModeController.Snapshot snapshot = controller.snapshot();
        boolean online = snapshot != null && snapshot.online;
        boolean selected = online && (!status().optString("id").isEmpty() || RemoteSignalFacts.cd(status()));
        listenTitle.setText(selected ? title() : UiStrings.t("未在播放"));
        listenStatus.setText(online ? selected ? details() : snapshot.endpoint.name : UiStrings.t("电脑未连接"));
        listenOpen.setEnabled(online);
        listenToggle.setVisibility(selected ? View.VISIBLE : View.GONE);
        listenToggle.change(toggleIcon(), host.shellUi().onAccent);
        listenToggle.setContentDescription(toggleLabel());
        listenConnect.setVisibility(online ? View.GONE : View.VISIBLE);
    }

    void mini(LinearLayout parent) {
        PlayerUi ui = host.shellUi();
        int control = host.shellControlDp();
        int cover = host.largeScreen() ? 50 : 37;
        LinearLayout row = ui.row();
        row.setBackgroundColor(ui.panel);
        row.setPadding(ui.dp(12), 0, ui.dp(6), 0);
        PlayerUi.Icon device = ui.icon("device", ui.accent);
        device.setBackground(ui.box(ui.tint, 8, false));
        row.addView(device, ui.size(cover, cover));
        ui.gap(row, 9);
        LinearLayout titleBlock = ui.stack();
        titleBlock.setTag("remote-now-entry");
        titleBlock.setGravity(android.view.Gravity.CENTER_VERTICAL);
        titleBlock.setMinimumHeight(ui.dp(control));
        miniTitle = ui.oneLine(title(), 14, ui.ink, true);
        miniDetail = ui.oneLine(details(), 11, ui.muted, false);
        titleBlock.addView(miniTitle);
        titleBlock.addView(miniDetail);
        ui.click(titleBlock, UiStrings.t("展开电脑正在播放"), () -> host.navigate(MainActivity.NOW));
        row.addView(titleBlock, ui.weight());
        miniToggle = ui.icon(toggleIcon(), ui.copy);
        ui.click(miniToggle, toggleLabel(), this::toggle);
        row.addView(miniToggle, ui.size(host.largeScreen() ? control : 46, control));
        row.addView(ui.iconButton("queue", UiStrings.t("电脑播放队列"), this::queue), ui.size(host.largeScreen() ? control : 44, control));
        parent.addView(row, ui.size(-1, host.miniPlayerHeightDp()));
    }

    void now() {
        unbindListeningHome();
        PlayerUi ui = host.ui();
        boolean large = host.largeScreen();
        boolean inline = host.showingNowLyrics();
        boolean expansive = host.expansiveNowPlaying();
        nowCover = new android.widget.ImageView(host);
        nowCover.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        nowCover.setTag("remote-now-cover");
        nowCover.setContentDescription(UiStrings.t("电脑曲目封面"));
        ui.click(nowCover, null, () -> mediaChoices.album(status().optString("id")));
        nowCover.setBackground(ui.box(ui.panel, 16, false));
        nowCover.setClipToOutline(true);
        nowCover.setImageResource(R.drawable.rl_vinyl_fallback);
        LinearLayout body = host.nowPlayingBody(nowCover);
        loadedCover = "";
        int titleSize = inline ? (expansive ? 32 : large ? 26 : 20) : expansive ? 39 : large ? 29 : 25;
        nowTitle = ui.label(title(), titleSize, ui.ink, true);
        nowTitle.setMaxLines(inline ? 1 : 2);
        nowTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        View choose = null;
        if (inline) {
            LinearLayout heading = ui.row();
            heading.addView(nowTitle, ui.weight());
            choose = ui.chip(UiStrings.t("换歌词"), false, remoteLyrics::chooseCurrentLyrics);
            choose.setTag("now-change-lyrics");
            choose.setMinimumHeight(ui.dp(48));
            heading.addView(choose, ui.size(-2, -2));
            body.addView(heading);
        } else body.addView(nowTitle);
        ui.gap(body, 6);
        nowStatus = ui.label(details(), expansive ? 18 : large ? 15 : 13, ui.muted, false);
        nowStatus.setTag("remote-artist-entry");
        ui.click(nowStatus, null, this::openNowArtist);
        body.addView(nowStatus);
        if (inline) nowStatus.setMaxLines(1);
        nowCover.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { view.post(() -> {
                if (view == nowCover) refreshCover();
            }); }
            @Override public void onViewDetachedFromWindow(View view) { }
        });
        if (inline) {
            clearKeySeek();
            seekGesture = null;
            nowSeek = null;
            nowToggle = null;
            remoteLyrics.embed(body, choose);
            refreshMediaEntry();
            addNowActions(host.nowPlayingActionsBody(body));
            return;
        }
        NowPlayingViewport.space(body, ui.dp(8), 1f);
        clearKeySeek();
        nowSeek = new android.widget.SeekBar(host);
        nowSeek.setProgressTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        nowSeek.setThumbTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        nowSeek.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(ui.line));
        nowSeek.setContentDescription(UiStrings.t("电脑曲目进度"));
        nowSeek.setMax(1000);
        nowSeek.setKeyProgressIncrement(20);
        nowSeek.setTag("now-seek");
        ui.focusControl(nowSeek);
        nowSeek.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar slider, int progress, boolean fromUser) {
                if (fromUser && seekGesture == null) keySeek(slider, progress);
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar slider) {
                clearKeySeek();
                seekGesture = seekPosition();
            }
            @Override public void onStopTrackingTouch(android.widget.SeekBar slider) {
                RemoteSignalFacts.Position gesture = seekGesture;
                seekGesture = null;
                if (gesture != null && gesture.matches(seekPosition())) {
                    double target = Math.floor(gesture.duration() * slider.getProgress()) / 1000.0;
                    seek(gesture, String.format(java.util.Locale.ROOT, "%.3f", target));
                }
                refreshSeek();
            }
        });
        if (large) nowSeek.setMinimumHeight(ui.dp(expansive ? 64 : 54));
        body.addView(nowSeek);
        seekGesture = null;
        refreshSeek();
        LinearLayout actions = host.nowPlayingActionsBody(body);
        if (actions == body) NowPlayingViewport.space(body, ui.dp(6), .55f);
        LinearLayout controls = ui.row();
        controls.setTag("now-transport");
        controls.setGravity(android.view.Gravity.CENTER);
        controls.addView(ui.iconButton("repeat", UiStrings.t("循环或随机播放"), this::playMode), ui.weight());
        controls.addView(ui.iconButton("prev", UiStrings.t("上一首"), () -> command("previous", null, null)), ui.weight());
        nowToggle = ui.icon(toggleIcon(), ui.onAccent);
        nowToggle.setBackground(ui.box(ui.accent, 40, false));
        ui.click(nowToggle, toggleLabel(), this::toggle);
        int playTarget = expansive ? 96 : large ? 76 : 55;
        controls.addView(nowToggle, ui.size(playTarget, playTarget));
        controls.addView(ui.iconButton("next", UiStrings.t("下一首"), () -> command("next", null, null)), ui.weight());
        controls.addView(ui.iconButton("queue", UiStrings.t("电脑播放队列"), this::queue), ui.weight());
        actions.addView(controls, ui.size(-1, expansive ? 96 : large ? 76 : actions == body ? 58 : 52));
        if (actions == body) NowPlayingViewport.space(body, ui.dp(8), .8f);
        ui.rule(actions);
        refreshMediaEntry();
        addNowActions(actions);
    }

    private void addNowActions(LinearLayout actions) {
        host.addNowActions(actions,
                new MainActivity.NowAction("lyrics", UiStrings.t(host.showingNowLyrics() ? "收起歌词" : "电脑歌词"), this::showNowLyrics),
                new MainActivity.NowAction("chain", UiStrings.t("信号链"), this::signalChain),
                new MainActivity.NowAction("device", UiStrings.t("电脑播放设置"), this::playbackSettings));
    }

    private void showNowLyrics() {
        if (host.wide()) host.toggleNowLyrics(); else showNowLyricsDialog();
    }

    void showNowLyricsDialog() { remoteLyrics.open(status().optString("id"), title(), true); }
    boolean nowLyricsDialog() { return remoteLyrics.currentDialog(); }
    void dismissNowLyricsDialog() { remoteLyrics.dismissDialog(); }
    void detachInlineLyrics() { remoteLyrics.detachInline(); }

    void nowOptions() {
        JSONObject track = status();
        String id = track.optString("id");
        int session = controller.sessionRevision();
        java.util.function.BooleanSupplier current = () -> controller.sessionRevision() == session
                && host.remoteMode() && host.onNowPage() && id.equals(status().optString("id"));
        PlayerSheet sheet = new PlayerSheet(host, title());
        sheet.option(UiStrings.t("电脑曲目资料"), "", false, () -> trackFacts(track));
        if (!id.isEmpty()) sheet.option(UiStrings.t("歌词字号与同步"), "", false, () -> {
            if (current.getAsBoolean()) remoteLyrics.adjust(id);
        });
        if (!id.isEmpty() && !RemoteSignalFacts.cd(track)) {
            if (mediaChoices.available()) {
                sheet.option(UiStrings.t("选择电脑歌词"), "", false, () -> mediaChoices.select(id, false, current));
                sheet.option(UiStrings.t("选择电脑封面"), "", false, () -> mediaChoices.select(id, true, current));
            }
            sheet.option(UiStrings.t("加入电脑歌单"), "", false, () -> libraryPages.addTrack(id));
        }
        sheet.option(UiStrings.t("电脑播放队列"), "", false, this::queue);
        sheet.present();
    }

    private void openNowArtist() {
        JSONObject current = status();
        String id = current.optString("id"), artist = current.optString("artist");
        if (!id.isEmpty() && !artist.isEmpty()) libraryPages.artist(id, artist);
    }

    void playbackSettings() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("电脑播放设置"));
        if (settingsSheet != null) settingsSheet.dismiss();
        settingsSheet = sheet;
        settingsSeek = host.ui().stack();
        sheet.body.addView(settingsSeek);
        settingsVolume = host.ui().stack();
        sheet.body.addView(settingsVolume);
        menuVolume = false;
        menuPosition = null;
        menuVolumePosition = null;
        menuOnline = menuCd = false;
        sheet.onDismiss(() -> {
            if (settingsSheet == sheet) { settingsSheet = null; settingsSeek = null; settingsVolume = null; }
        });
        refreshSettingsSeek(true);
        refreshSettingsVolume(true);
        sheet.option(UiStrings.t("停止播放"), "", false, () -> command("stop", null, null));
        sheet.present();
    }

    private void refreshSettingsSeek(boolean force) {
        if (settingsSeek == null) return;
        RemoteModeController.Snapshot snapshot = controller.snapshot();
        boolean online = snapshot != null && snapshot.online;
        boolean cd = online && RemoteSignalFacts.cd(status());
        RemoteSignalFacts.Position position = seekPosition();
        if (!force && online == menuOnline && cd == menuCd && java.util.Objects.equals(position, menuPosition)) return;
        menuOnline = online;
        menuCd = cd;
        menuPosition = position;
        settingsSeek.removeAllViews();
        if (position == null) {
            if (cd) host.hint(settingsSeek, UiStrings.t("实体 CD 支持暂停和上下首。电脑未开放曲内定位。"));
            return;
        }
        PlayerSheet opened = settingsSheet;
        EditText field = host.ui().input(UiStrings.t("定位秒数"));
        field.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        settingsSeek.addView(field);
        host.line(settingsSeek, null, UiStrings.t("跳到指定时间"), "", () -> {
            String value = field.getText().toString().trim();
            if (!position.matches(seekPosition())) { refreshSettingsSeek(false); return; }
            if (value.matches("[0-9]{1,8}(\\.[0-9]{1,3})?") && Double.parseDouble(value) <= position.duration()) {
                seek(position, value);
                opened.dismiss();
            } else host.ui().inputError(field, UiStrings.t("请输入曲目范围内的时间（秒）"));
        });
    }

    private boolean volumeAllowed() {
        RemoteModeController.Snapshot snapshot = controller.snapshot();
        return snapshot != null && snapshot.online && RemoteSignalFacts.volumeWritable(status());
    }

    private void refreshSettingsVolume(boolean force) {
        if (settingsVolume == null) return;
        boolean allowed = volumeAllowed();
        RemoteSignalFacts.Position cdPosition = allowed && RemoteSignalFacts.cd(status()) ? seekPosition() : null;
        if (!force && allowed == menuVolume && java.util.Objects.equals(cdPosition, menuVolumePosition)) return;
        menuVolume = allowed;
        menuVolumePosition = cdPosition;
        settingsVolume.removeAllViews();
        if (!allowed) return;
        PlayerSheet opened = settingsSheet;
        EditText volume = host.ui().input(UiStrings.t("电脑音量（dB）"));
        volume.setText(String.valueOf(status().optDouble("volDb", 0)));
        volume.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        settingsVolume.addView(volume);
        host.line(settingsVolume, null, UiStrings.t("设置电脑音量"), UiStrings.t("允许范围 −120 至 +20 dB"), () -> {
            if (!volumeAllowed() || !volumePositionMatches(cdPosition, status())) { refreshSettingsVolume(false); return; }
            try {
                double db = Double.parseDouble(volume.getText().toString().trim());
                if (!Double.isFinite(db) || db < -120 || db > 20) throw new NumberFormatException();
                guardedVolume(db, cdPosition);
                opened.dismiss();
            } catch (NumberFormatException invalid) {
                host.ui().inputError(volume, UiStrings.t("请输入 −120 至 +20 dB"));
            }
        });
    }

    private boolean volumePositionMatches(RemoteSignalFacts.Position expected, JSONObject observed) {
        return expected == null ? !RemoteSignalFacts.cd(observed)
                : RemoteSignalFacts.cd(observed) && expected.matches(RemoteSignalFacts.position(observed));
    }

    private void guardedVolume(double db, RemoteSignalFacts.Position expected) {
        int connection = controller.sessionRevision();
        long ticket = seekRequest;
        controller.request("GET", "/status", null, () -> ticket == seekRequest, (reply, error) -> {
            if (connection != controller.sessionRevision() || ticket != seekRequest
                    || !volumeAllowed() || !volumePositionMatches(expected, status())) return;
            if (reply == null) { host.toast(error); return; }
            JSONObject current = unpack(reply);
            if (!RemoteSignalFacts.volumeWritable(current) || !volumePositionMatches(expected, current)) return;
            JSONObject form = fields("action", "volume", "db", Double.toString(db));
            if (expected != null) {
                with(form, "id", expected.id());
                with(form, "ifRevision", expected.revision());
            }
            controller.request("POST", "/command", form,
                    () -> ticket == seekRequest,
                    (done, failed) -> { if (done == null && ticket == seekRequest) host.toast(failed); });
        });
    }

    private TextView chainEntry(LinearLayout body, String title) {
        PlayerUi ui = host.ui();
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(58));
        row.addView(ui.label(title, 15, ui.ink, true), ui.weight());
        TextView summary = ui.label(chainSummary(), 12, ui.muted, false);
        summary.setGravity(android.view.Gravity.END);
        summary.setMaxLines(2);
        row.addView(summary, ui.weight());
        ui.gap(row, 8);
        row.addView(ui.label("›", 19, ui.muted, false));
        ui.click(row, title, this::signalChain);
        body.addView(row);
        ui.rule(body);
        return summary;
    }

    private String chainSummary() {
        RemoteModeController.Snapshot snapshot = controller.snapshot();
        return snapshot != null && snapshot.online ? RemoteSignalFacts.summary(status()) : UiStrings.t("电脑未连接");
    }

    private void signalChain() {
        if (signalSheet != null) signalSheet.dismiss();
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("电脑信号链"));
        signalSheet = sheet;
        shownSignal = java.util.Collections.emptyList();
        sheet.onDismiss(() -> { if (signalSheet == sheet) signalSheet = null; });
        refreshSignalChain();
        sheet.present();
    }

    private void refreshSignalChain() {
        if (signalSheet == null) return;
        RemoteModeController.Snapshot snapshot = controller.snapshot();
        java.util.List<RemoteSignalFacts.Line> lines = snapshot != null && snapshot.online
                ? RemoteSignalFacts.lines(status())
                : RemoteSignalFacts.disconnected();
        if (lines.equals(shownSignal)) return;
        shownSignal = lines;
        RemoteSignalChainCard.render(signalSheet.body, host.ui(), lines);
    }

    void queue() {
        if (queueSheet != null && queueSheet.showing()) queueSheet.dismiss();
        queueSheet = new PlayerSheet(host, UiStrings.t("电脑播放队列"));
        PlayerSheet opened = queueSheet;
        opened.onDismiss(() -> {
            if (queueSheet != opened) return;
            queueSheet = null;
            controller.setQueueVisible(false);
        });
        queueOffset = 0;
        renderedQueue = "";
        refreshQueue();
        queueSheet.present();
        controller.setQueueVisible(true);
    }

    void close() {
        remoteLyrics.close();
        libraryPages.close();
        mediaChoices.close();
        if (connectSheet != null) connectSheet.dismiss();
        if (queueSheet != null) queueSheet.dismiss();
        if (settingsSheet != null) settingsSheet.dismiss();
        if (signalSheet != null) signalSheet.dismiss();
        if (searchSheet != null) searchSheet.dismiss();
        closePhoneSourcePreparation();
        ++seekRequest;
        seekGesture = null;
        pendingPeqImport = null;
        nowCover = null;
        loadedCover = "";
        songPages.evictAll();
        thumbnails.evictAll();
    }

    private void refreshQueue() {
        RemoteModeController.Snapshot state = controller.snapshot();
        String error = controller.queueError();
        JSONArray entries = state == null ? null : state.queue.optJSONArray("items");
        int total = entries == null ? 0 : entries.length();
        int page = 30;
        queueOffset = Math.min(queueOffset, Math.max(0, (total - 1) / page * page));
        String snapshot = state == null ? "none" : state.online + "|" + state.queue.optString("revision")
                + "|" + total + "|" + queueOffset + "|" + error;
        if (snapshot.equals(renderedQueue)) return;
        renderedQueue = snapshot;
        queueSheet.body.removeAllViews();
        if (state == null || !state.online) queueSheet.option(UiStrings.t("电脑未连接"), "", false, null);
        else if (!error.isEmpty()) host.hint(queueSheet.body, error);
        else if (entries == null) host.hint(queueSheet.body, UiStrings.t("正在读取电脑队列…"));
        else if (total == 0) queueSheet.option(UiStrings.t("队列为空"), "", false, null);
        else {
            addTracks(queueSheet.body, entries, false, state.queue.optString("revision"), queueOffset,
                    Math.min(queueOffset + page, total));
            if (queueOffset > 0) host.line(queueSheet.body, null, UiStrings.t("上一页"), "", () -> {
                queueOffset -= page;
                refreshQueue();
            });
            if (queueOffset + page < total) host.line(queueSheet.body, null, UiStrings.t("下一页"), "", () -> {
                queueOffset += page;
                refreshQueue();
            });
        }
    }

    void refreshOpen() {
        if (preparingSource != null && !preparingSource.active()) preparingSource.sheet.dismiss();
        if (browsing != null) browsing.refreshConnection();
        showStudioProfiles();
        RemoteSignalFacts.Position observed = seekPosition();
        if (!java.util.Objects.equals(seekState, observed)) {
            if (!RemoteSeekPreview.sameMedia(seekState, observed)) {
                ++seekRequest;
                seekPreview.clear();
                resumeCorrection = null;
            }
            seekState = observed;
        }
        applyResumeCorrection(observed, status());
        previewPosition(status());
        libraryPages.refresh();
        mediaChoices.refresh();
        remoteLyrics.refresh();
        if (miniTitle != null && miniTitle.isAttachedToWindow()) {
            miniTitle.setText(title());
            miniDetail.setText(details());
            miniToggle.change(toggleIcon(), host.shellUi().copy);
            miniToggle.setContentDescription(toggleLabel());
        }
        updateListeningHistory(false);
        refreshListeningPlayer();
        if (nowStatus != null && nowStatus.isAttachedToWindow()) {
            nowTitle.setText(title());
            if (nowToggle != null) {
                nowToggle.change(toggleIcon(), host.ui().onAccent);
                nowToggle.setContentDescription(toggleLabel());
            }
            if (nowSeek != null) refreshSeek();
            refreshCover();
            refreshMediaEntry();
        }
        if (queueSheet != null && queueSheet.showing()) refreshQueue();
        refreshSettingsSeek(false);
        refreshSettingsVolume(false);
        refreshSignalChain();
        if (deviceChainSummary != null && deviceChainSummary.isAttachedToWindow()) deviceChainSummary.setText(chainSummary());
    }

    private RemoteSignalFacts.Position seekPosition() {
        RemoteModeController.Snapshot snapshot = controller.snapshot();
        return snapshot == null || !snapshot.online ? null : RemoteSignalFacts.position(status());
    }

    private void refreshSeek() {
        JSONObject actual = status();
        double duration = actual.optDouble("dur", 0);
        RemoteSignalFacts.Position position = seekPosition();
        nowSeek.setEnabled(position != null);
        nowSeek.setContentDescription(RemoteSignalFacts.cd(actual)
                ? position == null ? UiStrings.t("电脑 CD 播放进度，暂不可定位") : UiStrings.t("电脑 CD 播放进度，可定位")
                : UiStrings.t("电脑曲目进度"));
        if (seekGesture != null && !seekGesture.matches(position)) seekGesture = null;
        if (keySeekMedia != null && !keySeekMedia.matches(position)) clearKeySeek();
        double preview = previewPosition(actual);
        double progress = Double.isFinite(preview) ? preview : actual.optDouble("pos", 0);
        if (seekGesture == null && keySeekMedia == null) nowSeek.setProgress(duration > 0 ?
                (int) Math.max(0, Math.min(1000, progress / duration * 1000)) : 0);
    }

    private void keySeek(android.widget.SeekBar slider, int progress) {
        RemoteSignalFacts.Position media = seekPosition();
        if (media == null) return;
        clearKeySeek();
        keySeekMedia = media;
        pendingKeySeek = () -> {
            pendingKeySeek = null;
            keySeekMedia = null;
            if (slider == nowSeek && slider.isAttachedToWindow() && media.matches(seekPosition()))
                seek(media, media.duration() * progress / 1000);
        };
        slider.postDelayed(pendingKeySeek, 130);
    }

    private void clearKeySeek() {
        if (nowSeek != null && pendingKeySeek != null) nowSeek.removeCallbacks(pendingKeySeek);
        pendingKeySeek = null;
        keySeekMedia = null;
    }

    private double previewPosition(JSONObject actual) {
        if (seekPosition() == null) seekPreview.clear();
        return seekPreview.pendingPosition(actual, controller.sessionRevision());
    }

    private void seek(RemoteSignalFacts.Position expected, double seconds) {
        seek(expected, String.format(java.util.Locale.ROOT, "%.3f", seconds));
    }

    private void seek(RemoteSignalFacts.Position expected, String value) {
        if (!expected.matches(seekPosition())) return;
        seekPreview.clear();
        seekState = expected;
        long ticket = ++seekRequest;
        int connection = controller.sessionRevision();
        controller.request("GET", "/status", null, () -> ticket == seekRequest, (reply, error) -> {
            if (ticket != seekRequest || connection != controller.sessionRevision()) return;
            if (reply == null) { host.toast(error); seekPreviewChanged(); return; }
            JSONObject checked = unpack(reply);
            if (!expected.matches(seekPosition()) || !expected.matches(RemoteSignalFacts.position(checked))) return;
            JSONObject form = with(fields("action", "seek", "seconds", value), "id", expected.id());
            if (!expected.revision().isEmpty()) with(form, "ifRevision", expected.revision());
            controller.requestPlaybackSeek(form, () -> ticket == seekRequest,
                    (done, failed) -> {
                        if (ticket != seekRequest || connection != controller.sessionRevision()) return;
                        if (done == null) host.toast(failed);
                        else if (RemoteSeekPreview.sameMedia(expected, seekPosition())) {
                            seekPreview.accepted(expected, connection, checked, unpack(done), status(), Double.parseDouble(value));
                        }
                        seekPreviewChanged();
                    });
        });
    }

    private void seekPreviewChanged() {
        if (nowSeek != null && nowSeek.isAttachedToWindow()) refreshSeek();
        remoteLyrics.seekPreviewChanged();
    }

    private void resumeWithPreview() {
        RemoteSignalFacts.Position expected = seekPosition();
        if (expected == null || !Double.isFinite(previewPosition(status()))) {
            command("resume", null, null);
            return;
        }
        int connection = controller.sessionRevision();
        long ticket = ++seekRequest;
        controller.request("GET", "/status", null, () -> ticket == seekRequest, (reply, failed) -> {
            if (ticket != seekRequest || connection != controller.sessionRevision()) return;
            if (reply == null) { seekPreview.clear(); seekPreviewChanged(); host.toast(failed); return; }
            JSONObject actual = unpack(reply);
            RemoteSignalFacts.Position media = RemoteSignalFacts.position(actual);
            if (!RemoteSeekPreview.sameMedia(expected, media) || !actual.optBoolean("paused")) return;
            double target = previewPosition(actual);
            controller.request("POST", "/command", fields("action", "resume", null, null),
                    () -> ticket == seekRequest, (done, error) -> {
                        if (ticket != seekRequest || connection != controller.sessionRevision()) return;
                        if (done == null) {
                            seekPreview.clear();
                            seekPreviewChanged();
                            host.toast(error);
                        } else if (Double.isFinite(target)) {
                            resumeCorrection = new ResumeCorrection(media, connection, ticket,
                                    android.os.SystemClock.elapsedRealtime() + 8000, target);
                        }
                    });
        });
    }

    private void applyResumeCorrection(RemoteSignalFacts.Position observed, JSONObject actual) {
        ResumeCorrection queued = resumeCorrection;
        if (queued == null) return;
        if (queued.session() != controller.sessionRevision() || queued.request() != seekRequest
                || android.os.SystemClock.elapsedRealtime() > queued.deadline()
                || !RemoteSeekPreview.sameMedia(queued.media(), observed)
                || !RemoteSeekPreview.sameOrNextRevision(queued.media(), observed)) {
            resumeCorrection = null;
            return;
        }
        if (!actual.optBoolean("playing") || actual.optBoolean("paused")) return;
        resumeCorrection = null;
        // Older PC engines count the queued seek wait in their first resumed readhead.
        double position = actual.optDouble("pos", Double.NaN);
        if (Double.isFinite(position) && Math.abs(position - queued.seconds()) > .35) seek(observed, queued.seconds());
    }

    private void refreshMediaEntry() {
        JSONObject current = status();
        boolean albumAvailable = mediaChoices.available() && !RemoteSignalFacts.cd(current)
                && !current.optString("id").isEmpty() && !current.optString("album").isEmpty();
        nowCover.setClickable(albumAvailable);
        nowCover.setFocusable(albumAvailable);
        nowCover.setContentDescription(albumAvailable ? UiStrings.t("查看电脑专辑") : UiStrings.t("电脑曲目封面"));
        String artist = current.optString("artist"), detail = details();
        boolean artistAvailable = !current.optString("id").isEmpty() && !artist.isEmpty();
        nowStatus.setClickable(artistAvailable);
        nowStatus.setFocusable(artistAvailable);
        nowStatus.setContentDescription(artistAvailable ? UiStrings.t("电脑艺人资料") + " · " + detail : null);
        if (artistAvailable && detail.startsWith(artist)) {
            android.text.SpannableString info = new android.text.SpannableString(detail);
            info.setSpan(new android.text.style.UnderlineSpan(), 0, artist.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            nowStatus.setText(info);
        } else nowStatus.setText(detail);
    }

    private void mediaChanged(String id, boolean cover) {
        if (cover) {
            controller.invalidateCover(id);
            thumbnails.evictAll();
        }
        if (cover && nowCover != null && nowCover.isAttachedToWindow()
                && (id.isEmpty() || id.equals(status().optString("id")))) {
            loadedCover = "";
            refreshCover();
        }
        remoteLyrics.mediaChanged(id, cover);
    }

    private void refreshCover() {
        if (nowCover == null || !nowCover.isAttachedToWindow()) return;
        RemoteModeController.Snapshot state = controller.snapshot();
        String id = status().optString("id");
        if (state == null || !state.online || id.isEmpty()) {
            loadedCover = "";
            nowCover.setImageResource(R.drawable.rl_vinyl_fallback);
            return;
        }
        String identity = controller.sessionRevision() + "/" + id + "/"
                + RemoteMediaChoices.revision(status(), "cover");
        if (identity.equals(loadedCover)) return;
        loadedCover = identity;
        android.widget.ImageView destination = nowCover;
        destination.setImageResource(R.drawable.rl_vinyl_fallback);
        requestNowCover(destination, id, identity, 0);
    }

    private void requestNowCover(android.widget.ImageView destination, String id, String identity, int attempt) {
        if (destination != nowCover || !destination.isAttachedToWindow() || !identity.equals(loadedCover)) return;
        controller.cover(id, (bitmap, ignored) -> {
            if (destination != nowCover || !destination.isAttachedToWindow() || !identity.equals(loadedCover)) {
                if (bitmap != null) bitmap.recycle();
                return;
            }
            if (bitmap != null) {
                destination.setImageBitmap(bitmap);
                destination.setVisibility(android.view.View.VISIBLE);
            } else if (attempt < 3) {
                // Desktop artwork enrichment can finish shortly after playback begins.
                destination.postDelayed(() -> requestNowCover(destination, id, identity, attempt + 1),
                        new long[]{1000, 3000, 6000}[attempt]);
            }
        });
    }

    View landscapeLibraryTabs(PlayerUi ui) {
        LinearLayout tabs = ui.row();
        tabs.setTag("remote-library-header-tabs");
        tabs.setGravity(android.view.Gravity.CENTER_VERTICAL);
        String[] names = {"歌曲", "专辑", "艺人"};
        TextView[] buttons = new TextView[names.length];
        int touchH = host.largeScreen() ? ui.dp(50) : ui.dp(42);
        for (int i = 0; i < names.length; i++) {
            final int target = i;
            boolean selected = libraryCategory == i;
            TextView tab = ui.label(UiStrings.t(names[i]), 13, selected ? ui.accent : ui.copy, true);
            tab.setGravity(android.view.Gravity.CENTER);
            tab.setMinHeight(touchH);
            tab.setPadding(ui.dp(10), 0, ui.dp(10), 0);
            tab.setSelected(selected);
            if (selected) tab.setBackground(ui.box(ui.panel, 10, true));
            ui.click(tab, UiStrings.t(names[i]), () -> {
                if (libraryCategory == target && (browsing == null || browsing.group == null)) return;
                libraryCategory = target;
                for (int j = 0; j < buttons.length; j++) {
                    boolean active = j == target;
                    buttons[j].setSelected(active);
                    buttons[j].setTextColor(active ? ui.accent : ui.copy);
                    buttons[j].setBackground(active ? ui.box(ui.panel, 10, true) : null);
                }
                if (browsing != null) browsing.selectCategory(target);
            });
            tabs.addView(tab, new LinearLayout.LayoutParams(-2, touchH));
            if (i < names.length - 1) ui.gap(tabs, 2);
            buttons[i] = tab;
        }
        ui.gap(tabs, 6);
        TextView refresh = ui.chip(UiStrings.t("刷新"), false, () -> {
            if (browsing != null) browsing.forceRefresh();
        });
        refresh.setContentDescription(UiStrings.t("刷新电脑曲库"));
        refresh.setTextSize(12);
        refresh.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        refresh.setMinimumWidth(0);
        refresh.setMinHeight(touchH);
        tabs.addView(refresh, new LinearLayout.LayoutParams(-2, touchH));
        ui.gap(tabs, 4);
        View playlists = ui.iconButton("queue", UiStrings.t("电脑歌单"), libraryPages::playlists);
        playlists.setTag("remote-library-playlists");
        tabs.addView(playlists, ui.size(touchH, touchH));
        android.widget.HorizontalScrollView scroller = new android.widget.HorizontalScrollView(host);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.addView(tabs, new android.widget.HorizontalScrollView.LayoutParams(-2, -2));
        return scroller;
    }

    private void library(LinearLayout body, boolean expanded) {
        if (!expanded) host.line(body, "queue", UiStrings.t("电脑歌单"), "", libraryPages::playlists);
        else {
            body.setTag("remote-library-landscape");
            body.setPaddingRelative(host.ui().dp(12), 0, host.ui().dp(12), 0);
        }
        browsing = new LibraryBrowser(body, false, "", expanded);
    }

    void searchLibrary() { openLibrarySearch(""); }

    private void openLibrarySearch(String initial) {
        if (searchSheet != null) searchSheet.dismiss();
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("搜索电脑曲库"));
        searchSheet = sheet;
        sheet.onDismiss(() -> { if (searchSheet == sheet) searchSheet = null; });
        new LibraryBrowser(sheet.body, true, initial, false);
        sheet.present();
    }

    record BrowseTile(String icon, String title, String subtitle, Runnable open, Runnable more, String focusKey, String coverId)
            implements PhysicalRemote.KeyedItem {
        BrowseTile(String icon, String title, String subtitle, Runnable open, Runnable more) {
            this(icon, title, subtitle, open, more, "", "");
        }
    }

    private final class LibraryBrowser {
        private static final int PAGE_SIZE = 30;
        private final LinearLayout results;
        private final boolean expanded;
        private final TextView[] categories = new TextView[3];
        private final Runnable debouncedSearch = () -> showPage(0, false);
        private volatile long version;
        private int session = -1, category = libraryCategory, offset, groupOffset;
        private boolean online, focusPage;
        private String query = "";
        private RemoteCatalog catalog;
        private RemoteCatalog.Group group;

        LibraryBrowser(LinearLayout body, boolean search, String initial, boolean expanded) {
            this.expanded = expanded;
            PlayerUi ui = host.ui();
            int toolbarTarget = host.largeScreen() ? 58 : 48;
            results = ui.stack();
            if (search) {
                EditText input = ui.input(UiStrings.t("搜索曲名、艺人或专辑"));
                input.setHint(UiStrings.t("搜索曲名、艺人或专辑"));
                input.setContentDescription(UiStrings.t("搜索曲名、艺人或专辑"));
                input.setSingleLine(true);
                input.setText(initial);
                query = initial;
                body.addView(input, ui.size(-1, -2));
                input.addTextChangedListener(new android.text.TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                    @Override public void afterTextChanged(android.text.Editable s) { }
                    @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                        query = s.toString().trim();
                        ++version;
                        results.removeAllViews();
                        results.removeCallbacks(debouncedSearch);
                        results.postDelayed(debouncedSearch, 250);
                    }
                });
                body.addView(ui.chip(UiStrings.t("搜索"), false, () -> {
                    results.removeCallbacks(debouncedSearch);
                    showPage(0, false);
                }));
            } else if (!(expanded && host.hasShellHeader())) {
                LinearLayout tabs = ui.row();
                String[] names = {"歌曲", "专辑", "艺人"};
                for (int i = 0; i < categories.length; i++) {
                    int target = i;
                    boolean selected = category == i;
                    TextView tab = ui.label(UiStrings.t(names[i]), 14, selected ? ui.accent : ui.copy, true);
                    tab.setGravity(android.view.Gravity.CENTER);
                    tab.setMinHeight(ui.dp(toolbarTarget));
                    tab.setSelected(selected);
                    ui.click(tab, null, () -> {
                        if (category == target && group == null) return;
                        selectCategory(target);
                    });
                    tabs.addView(tab, ui.weight());
                    categories[i] = tab;
                }
                TextView refresh = ui.chip(UiStrings.t("刷新"), false, this::forceRefresh);
                refresh.setContentDescription(UiStrings.t("刷新电脑曲库"));
                refresh.setMinHeight(ui.dp(toolbarTarget));
                tabs.addView(refresh, ui.weight());
                if (expanded)
                    tabs.addView(ui.iconButton("queue", UiStrings.t("电脑歌单"), libraryPages::playlists), ui.size(toolbarTarget, toolbarTarget));
                body.addView(tabs);
            }
            if (expanded) body.addView(results, new LinearLayout.LayoutParams(-1, 0, 1));
            else body.addView(results);
            results.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(android.view.View view) {
                    session = -1;
                    refreshConnection();
                }
                @Override public void onViewDetachedFromWindow(android.view.View view) {
                    ++version;
                    results.removeCallbacks(debouncedSearch);
                }
            });
        }

        void selectCategory(int target) {
            if (categories[category] != null) {
                categories[category].setSelected(false);
                categories[category].setTextColor(host.ui().copy);
            }
            category = target;
            libraryCategory = target;
            if (categories[target] != null) {
                categories[target].setSelected(true);
                categories[target].setTextColor(host.ui().accent);
            }
            group = null;
            showPage(0, false);
        }

        void forceRefresh() {
            songPages.evictAll();
            controller.invalidateCatalog();
            catalog = null;
            group = null;
            showPage(0, true);
        }

        void refreshConnection() {
            if (!results.isAttachedToWindow()) return;
            RemoteModeController.Snapshot current = controller.snapshot();
            boolean connected = current != null && current.online;
            int revision = controller.sessionRevision();
            if (revision == session && connected == online) return;
            session = revision;
            online = connected;
            catalog = null;
            group = null;
            showPage(0, false);
        }

        private void showPage(int position, boolean force) {
            offset = position;
            long request = ++version;
            results.removeAllViews();
            if (!online) { host.hint(results, UiStrings.t("电脑未连接")); return; }
            if (category != 0) {
                if (catalog != null) { showGroups(); return; }
                host.hint(results, UiStrings.t("正在整理电脑曲库…"));
                controller.catalog(force, () -> request == version, (reply, error) -> {
                    if (request != version) return;
                    results.removeAllViews();
                    if (reply == null) { retry(error); return; }
                    catalog = reply;
                    showGroups();
                });
                return;
            }
            String path = "/library?limit=" + PAGE_SIZE + "&offset=" + offset + "&q=" + RemoteModeTransport.encode(query);
            String key = session + "|" + path;
            CachedPage cached = songPages.get(key);
            if (!force && cached != null && android.os.SystemClock.elapsedRealtime() - cached.time() < 20_000) {
                showSongs(cached.page());
                return;
            }
            host.hint(results, UiStrings.t("正在加载电脑曲库…"));
            controller.request("GET", path, null, () -> request == version, (reply, error) -> {
                if (request != version) return;
                results.removeAllViews();
                if (reply == null) { retry(error); return; }
                songPages.put(key, new CachedPage(reply, android.os.SystemClock.elapsedRealtime()));
                showSongs(reply);
            });
        }

        private void retry(String error) {
            host.hint(results, error);
            results.addView(host.ui().chip(UiStrings.t("重试"), false, () -> showPage(offset, true)));
        }

        private void showSongs(JSONObject page) {
            JSONArray items = page.optJSONArray("items");
            if (items == null || items.length() == 0) host.hint(results, UiStrings.t("无匹配曲目"));
            else if (expanded) showWideTracks(items);
            else addTracks(results, items, false, "");
            pagination(page.optBoolean("hasMore"));
        }

        private void showGroups() {
            if (group != null) {
                host.section(results, group.title(), UiStrings.t("返回"), () -> {
                    group = null;
                    focusPage = expanded && !results.isInTouchMode();
                    showPage(groupOffset, false);
                });
                JSONArray tracks = new JSONArray();
                for (int i = offset; i < Math.min(offset + PAGE_SIZE, group.tracks().size()); i++) {
                    RemoteCatalog.Track item = group.tracks().get(i);
                    java.util.Map<String, Object> values = new java.util.LinkedHashMap<>();
                    values.put("id", item.id());
                    values.put("title", item.title());
                    values.put("artist", item.artist());
                    values.put("album", item.album());
                    values.put("sampleRate", item.rate());
                    values.put("bits", item.bits());
                    values.put("duration", item.duration());
                    values.put("sourceName", item.sourceName());
                    values.put("libraryAudio", item.libraryAudio());
                    values.put("libraryAudioSource", item.libraryAudioSource());
                    tracks.put(new JSONObject(values));
                }
                if (expanded) showWideTracks(tracks);
                else addTracks(results, tracks, false, "");
                pagination(offset + PAGE_SIZE < group.tracks().size());
                return;
            }
            var groups = category == 1 ? catalog.albums : catalog.artists;
            if (groups.isEmpty()) host.hint(results, UiStrings.t("无匹配曲目"));
            java.util.List<BrowseTile> tiles = new java.util.ArrayList<>();
            for (int i = offset; i < Math.min(offset + PAGE_SIZE, groups.size()); i++) {
                RemoteCatalog.Group item = groups.get(i);
                String count = UiStrings.f("%1$s 首歌曲", item.tracks().size());
                String detail = item.subtitle().trim().isEmpty() ? count : item.subtitle() + " · " + count;
                String icon = category == 1 ? "folder" : "artist";
                Runnable open = () -> {
                    group = item;
                    groupOffset = offset;
                    focusPage = expanded && !results.isInTouchMode();
                    showPage(0, false);
                };
                String coverId = category == 1 && !item.tracks().isEmpty() ? item.tracks().get(0).id() : "";
                if (expanded) tiles.add(new BrowseTile(icon, item.title(), detail, open, null, "", coverId));
                else {
                    View row = host.line(results, icon, item.title(), detail, open);
                    if (!coverId.isEmpty() && row instanceof LinearLayout line) installLibraryCover(line, coverId);
                }
            }
            if (expanded && !tiles.isEmpty()) showWideGrid(tiles);
            pagination(offset + PAGE_SIZE < groups.size());
        }

        private void showWideTracks(JSONArray items) {
            java.util.List<BrowseTile> tiles = new java.util.ArrayList<>(items.length());
            for (int index = 0; index < items.length(); index++) {
                JSONObject item = items.optJSONObject(index);
                if (item == null) continue;
                String id = item.optString("id");
                int selected = index;
                Runnable play = id.isEmpty() ? null : () -> command("play", "id", id);
                Runnable more = id.isEmpty() ? null : () -> trackOptions(results, item, false, "", selected, items.length());
                String detail = String.join(" · ", java.util.Arrays.asList(item.optString("artist"), item.optString("album")))
                        .replaceFirst("^( · )|( · )$", "");
                tiles.add(new BrowseTile("music", item.optString("title", UiStrings.t("曲目")), detail, play, more, id, id));
            }
            if (!tiles.isEmpty()) showWideGrid(tiles);
        }

        private void showWideGrid(java.util.List<BrowseTile> tiles) {
            PlayerUi ui = host.ui();
            boolean large = host.largeScreen();
            android.widget.GridView grid = new android.widget.GridView(host);
            grid.setTag("remote-library-grid-landscape");
            ui.focusList(grid);
            grid.setNumColumns(host.contentWidthDp() >= 920 ? 3 : 2);
            grid.setHorizontalSpacing(ui.dp(large ? 24 : 16));
            grid.setVerticalSpacing(ui.dp(large ? 8 : 4));
            grid.setStretchMode(android.widget.GridView.STRETCH_COLUMN_WIDTH);
            grid.setAdapter(new android.widget.BaseAdapter() {
                @Override public int getCount() { return tiles.size(); }
                @Override public Object getItem(int position) { return tiles.get(position); }
                @Override public long getItemId(int position) { return position; }
                @Override public View getView(int position, View convert, android.view.ViewGroup parent) {
                    BrowseTile item = tiles.get(position);
                    LinearLayout row = ui.row();
                    row.setMinimumHeight(ui.dp(large ? 74 : 54));
                    row.setDescendantFocusability(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS);
                    int iconSize = large ? 48 : 36;
                    row.addView(ui.icon(item.icon(), ui.muted), ui.size(iconSize, iconSize));
                    if (!item.coverId().isEmpty()) installLibraryCover(row, item.coverId());
                    ui.gap(row, large ? 10 : 6);
                    LinearLayout words = ui.stack();
                    words.addView(ui.oneLine(item.title(), large ? 17 : 14, ui.ink, true));
                    if (!item.subtitle().isEmpty())
                        words.addView(ui.oneLine(item.subtitle(), large ? 13 : 11, ui.muted, false));
                    row.addView(words, ui.weight());
                    if (item.more() != null) {
                        View more = ui.iconButton("more", UiStrings.f("%1$s · 更多操作", item.title()), item.more());
                        more.setFocusable(false);
                        row.addView(more, ui.size(large ? 54 : 44, large ? 60 : 48));
                    }
                    return row;
                }
            });
            grid.setOnItemClickListener((parent, view, position, id) -> {
                Runnable open = tiles.get(position).open();
                if (open != null) open.run();
            });
            grid.setOnItemLongClickListener((parent, view, position, id) -> {
                Runnable more = tiles.get(position).more();
                if (more == null) return false;
                more.run();
                return true;
            });
            grid.setOnKeyListener((view, keyCode, event) -> {
                if (keyCode != android.view.KeyEvent.KEYCODE_MENU || event.getAction() != android.view.KeyEvent.ACTION_UP) return false;
                int selection = grid.getSelectedItemPosition();
                if (selection < 0 || selection >= tiles.size() || tiles.get(selection).more() == null) return false;
                tiles.get(selection).more().run();
                return true;
            });
            results.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1));
            if (focusPage) {
                focusPage = false;
                grid.post(() -> {
                    if (grid.isAttachedToWindow()) grid.requestFocus();
                });
            }
        }

        private void pagination(boolean hasMore) {
            if (offset == 0 && !hasMore) return;
            PlayerUi ui = host.ui();
            LinearLayout pages = ui.row();
            if (offset > 0) pages.addView(ui.chip(UiStrings.t("上一页"), false, () -> turn(-PAGE_SIZE)), ui.weight());
            if (hasMore) pages.addView(ui.chip(UiStrings.t("下一页"), false, () -> turn(PAGE_SIZE)), ui.weight());
            results.addView(pages);
        }

        private void turn(int delta) {
            focusPage = expanded && !results.isInTouchMode();
            showPage(offset + delta, false);
            results.requestRectangleOnScreen(new android.graphics.Rect(0, 0, results.getWidth(), host.ui().dp(48)), true);
        }
    }

    private void addTracks(LinearLayout parent, JSONArray items, boolean favorites, String queueRevision) {
        addTracks(parent, items, favorites, queueRevision, 0, items.length());
    }

    private void addTracks(LinearLayout parent, JSONArray items, boolean favorites, String queueRevision, int from, int to) {
        for (int i = from; i < to; i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("id");
            PlayerUi ui = host.ui();
            LinearLayout entry = ui.row();
            LinearLayout itemBody = ui.stack();
            String title = item.optString("title", UiStrings.t("曲目"));
            android.view.View row = host.line(itemBody, "music", title,
                    item.optString("artist") + "  " + item.optString("album"),
                    id.isEmpty() ? null : () -> command("play", "id", id));
            final int index = i;
            entry.addView(itemBody, ui.weight());
            if (!id.isEmpty()) {
                row.setTag("remote-track-row:" + id);
                if (!"".equals(item.optString("cover", "missing")) && row instanceof LinearLayout line)
                    installLibraryCover(line, id);
                Runnable menu = () -> trackOptions(parent, item, favorites, queueRevision, index, items.length());
                entry.addView(ui.iconButton("more", UiStrings.f("%1$s · 更多操作", title), menu), ui.size(46, 48));
                row.setOnLongClickListener(view -> { menu.run(); return true; });
            }
            parent.addView(entry);
        }
    }

    private void installLibraryCover(LinearLayout row, String id) {
        View icon = row.getChildAt(0);
        android.widget.FrameLayout slot = new android.widget.FrameLayout(host);
        android.view.ViewGroup.LayoutParams bounds = icon.getLayoutParams();
        row.removeViewAt(0);
        row.addView(slot, 0, bounds);
        slot.addView(icon, new android.widget.FrameLayout.LayoutParams(-1, -1));
        ImageView art = new ImageView(host);
        art.setTag("remote-library-cover:" + id);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        slot.addView(art, new android.widget.FrameLayout.LayoutParams(-1, -1));
        int session = controller.sessionRevision();
        String key = session + "/" + id;
        final class VisibleCover implements View.OnAttachStateChangeListener, android.view.ViewTreeObserver.OnPreDrawListener {
            private volatile boolean attached;
            private boolean requested;

            @Override public void onViewAttachedToWindow(View view) {
                attached = true;
                if (!requested) art.getViewTreeObserver().addOnPreDrawListener(this);
            }

            @Override public void onViewDetachedFromWindow(View view) {
                attached = false;
                art.getViewTreeObserver().removeOnPreDrawListener(this);
            }

            @Override public boolean onPreDraw() {
                if (requested || session != controller.sessionRevision() || !art.isShown()
                        || !art.getGlobalVisibleRect(new android.graphics.Rect())) return true;
                requested = true;
                art.getViewTreeObserver().removeOnPreDrawListener(this);
                var cached = thumbnails.get(key);
                if (cached != null) art.setImageBitmap(cached);
                else controller.thumbnail(id, () -> attached, (bitmap, error) -> {
                    if (bitmap == null || session != controller.sessionRevision()) return;
                    thumbnails.put(key, bitmap);
                    if (attached) art.setImageBitmap(bitmap);
                });
                return true;
            }
        }
        art.addOnAttachStateChangeListener(new VisibleCover());
    }

    private void studio(LinearLayout body) {
        studioBody = body;
        studioProfiles = null;
        body.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(android.view.View view) { showStudioProfiles(); }
            @Override public void onViewDetachedFromWindow(android.view.View view) { }
        });
        controller.refreshProfiles(false);
    }

    private void showStudioProfiles() {
        LinearLayout body = studioBody;
        if (body == null || !body.isAttachedToWindow()) return;
        RemoteModeController.Snapshot connection = controller.snapshot();
        boolean online = connection != null && connection.online;
        JSONObject observed = online ? controller.profiles() : null;
        if (observed == studioProfiles && body.getChildCount() != 0 && observed != null) return;
        if (observed == null && studioProfiles == null && body.getChildCount() != 0
                && java.util.Objects.equals(body.getTag(), online)) return;
        body.removeAllViews();
        body.setTag(online);
        studioProfiles = observed;
        if (observed != null) addProfiles(body, observed);
        else host.hint(body, UiStrings.t(online ? "正在读取电脑参数…" : "电脑未连接"));
    }

    private void addProfiles(LinearLayout body, JSONObject reply) {
        JSONArray slots = reply.optJSONArray("slots");
        if (slots == null) return;
        PlayerUi ui = host.ui();
        LinearLayout profiles = ui.stack();
        body.addView(profiles);
        LinearLayout mast = ui.row();
        profiles.addView(mast);
        TextView state = ui.label(UiStrings.f("使用中 · %1$s 组", reply.optString("active")), 12, ui.accent, false);
        profiles.addView(state);
        ui.gap(profiles, 10);
        boolean wide = host.wide() && host.contentWidthDp() >= 540;
        LinearLayout[] cols = wide ? host.columns(profiles, 1.0f) : new LinearLayout[]{profiles, profiles};
        LinearLayout leftCol = cols[0], rightCol = cols[1];

        LinearLayout editors = ui.stack();
        editors.setBackground(ui.box(ui.panel, 12, true));
        editors.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        leftCol.addView(editors);

        String activeId = reply.optString("active");
        String activeSlot = "";
        String activeName = "";
        JSONObject activeSettings = null;
        JSONObject activePeq = null;

        for (int index = 0; index < slots.length(); index++) {
            JSONObject item = slots.optJSONObject(index);
            if (item == null) continue;
            String slot = item.optString("id"), name = item.optString("name");
            boolean active = slot.equals(activeId);
            if (active) {
                activeSlot = slot;
                activeName = name;
                activeSettings = item.optJSONObject("settings");
                activePeq = item.optJSONObject("peq");
            }
            TextView pick = ui.chip(slot, active, () -> {
                if (active || Boolean.TRUE.equals(mast.getTag())) return;
                mast.setTag(true);
                state.setText(UiStrings.f("正在切换至 %1$s 组\u2026", slot));
                controller.request("POST", "/studio", fields("action", "apply", "slot", slot), (updated, error) -> {
                    if (!profiles.isAttachedToWindow()) return;
                    mast.setTag(false);
                    if (updated == null) { state.setText(error); return; }
                    showStudioProfiles();
                });
            });
            pick.setPadding(0, 0, 0, 0);
            pick.setContentDescription(UiStrings.f("启用电脑参数组 %1$s", slot));
            if (index > 0) ui.gap(mast, 3);
            pick.setMinHeight(ui.dp(wide ? 42 : 48));
            mast.addView(pick, ui.weight());
            host.line(editors, "studio", slot + " · " + name, active ? UiStrings.t("电脑正在使用 · 编辑参数") : UiStrings.t("编辑参数与均衡器"),
                    () -> profileOptions(profiles, body, slot, name, item.optJSONObject("settings"), item.optJSONObject("peq")));
        }

        if (!activeSlot.isEmpty() && (activeSettings != null || activePeq != null)) {
            if (!wide) ui.gap(rightCol, 12);
            renderActiveRemoteStudio(rightCol, profiles, body, state, activeSlot, activeName, activeSettings, activePeq);
        }
    }

    private void renderActiveRemoteStudio(LinearLayout parent, LinearLayout profiles, LinearLayout body,
                                          TextView statusView, String slot, String name,
                                          JSONObject settings, JSONObject peq) {
        PlayerUi ui = host.ui();
        parent.addView(ui.label(UiStrings.f("当前使用 · %1$s · %2$s", slot, name), 13, ui.muted, true));
        ui.gap(parent, 6);
        LinearLayout card = ui.stack();
        card.setTag("remote-studio-active-panel");
        card.setBackground(ui.box(ui.panel, 12, true));
        card.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        parent.addView(card);
        if (settings != null) {
            if (settings.has("rate")) {
                String rate = settings.optString("rate");
                host.line(card, "studio", UiStrings.t("PCM 输出率"), shownRate(rate),
                        () -> chooseRemoteRate(profiles, body, statusView, slot, rate));
            }
            if (settings.has("filter")) {
                String filter = settings.optString("filter");
                host.line(card, null, UiStrings.t("PCM 滤波"), shownValue(filter),
                        () -> chooseRemoteFilter(profiles, body, statusView, slot, "filter", filter, false));
            }
            if (settings.has("shaper")) {
                String shaper = settings.optString("shaper");
                host.line(card, null, UiStrings.t("PCM 抖动与噪声整形"), shownValue(shaper),
                        () -> chooseRemoteChoice(profiles, body, statusView, slot, "shaper",
                                UiStrings.t("PCM 抖动与噪声整形"), shaper,
                                new String[]{"auto", "none", "TPDF", "RPDF", "Gauss1", "NS1", "NS4", "NS5", "NS9", "LNS15", "shaped"},
                                null));
            }
            if (settings.has("dsd")) {
                String dsd = settings.optString("dsd");
                host.line(card, "studio", UiStrings.t("DSD 倍率"), shownDsd(dsd),
                        () -> chooseRemoteDsd(profiles, body, statusView, slot, dsd));
            }
            if (settings.has("sdmfilt")) {
                String sdmFilt = settings.optString("sdmfilt");
                host.line(card, null, UiStrings.t("SDM 滤波"), shownValue(sdmFilt),
                        () -> chooseRemoteFilter(profiles, body, statusView, slot, "sdmfilt", sdmFilt, true));
            }
            if (settings.has("moddith")) {
                String modDith = settings.optString("moddith");
                host.line(card, null, UiStrings.t("DSD 调制抖动"), shownValue(modDith),
                        () -> chooseRemoteModDither(profiles, body, statusView, slot, modDith));
            }
            if (settings.has("twostage")) {
                String twoStage = settings.optString("twostage");
                host.line(card, null, UiStrings.t("两段升频"), shownTwoStage(twoStage),
                        () -> chooseRemoteChoice(profiles, body, statusView, slot, "twostage",
                                UiStrings.t("两段升频"), twoStage,
                                new String[]{"auto", "0", "1"},
                                new String[]{UiStrings.t("自动"), UiStrings.t("一级"), UiStrings.t("两级")}));
            }
        }
        if (peq != null) {
            host.line(card, null, UiStrings.t("电脑参数均衡器"), peqSummary(peq),
                    () -> peqOptions(profiles, body, null, statusView, slot, peq));
        }
        host.line(card, "settings", UiStrings.t("全部电脑参数"), UiStrings.t("位深、输出设备、缓冲与重命名"),
                () -> profileOptions(profiles, body, slot, name, settings, peq));
    }

    private void saveActiveProfileField(LinearLayout profiles, LinearLayout body, TextView status,
                                        String slot, String key, String current, String nextValue) {
        if (nextValue == null || nextValue.equals(current)) return;
        profileChange(profiles, body, null, status, with(fields("action", "save", "slot", slot), key, nextValue));
    }

    private void chooseRemoteFilter(LinearLayout profiles, LinearLayout body, TextView status,
                                    String slot, String key, String current, boolean dsd) {
        int session = controller.sessionRevision();
        FilterPicker.showRemote(host, dsd, current, NativeDsp.presetNames(), value -> {
            if (!host.remoteMode() || session != controller.sessionRevision()) return;
            saveActiveProfileField(profiles, body, status, slot, key, current, value);
        });
    }

    private void chooseRemoteChoice(LinearLayout profiles, LinearLayout body, TextView status,
                                    String slot, String key, String title, String current,
                                    String[] values, String[] friendly) {
        PlayerSheet menu = new PlayerSheet(host, title);
        for (int i = 0; i < values.length; i++) {
            String value = values[i], shown = friendly == null ? shownValue(value) : friendly[i];
            menu.option(shown, "", value.equals(current),
                    () -> saveActiveProfileField(profiles, body, status, slot, key, current, value));
        }
        menu.present();
    }

    private void chooseRemoteRate(LinearLayout profiles, LinearLayout body, TextView status, String slot, String current) {
        PlayerSheet menu = new PlayerSheet(host, UiStrings.t("PCM 输出率"));
        String[] rates = {"src", "44100", "48000", "88200", "96000", "176400", "192000", "352800", "384000"};
        for (String rate : rates) {
            menu.option("src".equals(rate) ? UiStrings.t("随源") : rate + " Hz", "", rate.equals(current),
                    () -> saveActiveProfileField(profiles, body, status, slot, "rate", current, rate));
        }
        menu.option(UiStrings.t("自定义输入"), current, false,
                () -> promptRemoteText(profiles, body, status, slot, "rate", UiStrings.t("PCM 输出率（Hz 或 src）"), current));
        menu.present();
    }

    private void chooseRemoteDsd(LinearLayout profiles, LinearLayout body, TextView status, String slot, String current) {
        PlayerSheet menu = new PlayerSheet(host, UiStrings.t("DSD 倍率"));
        String[] values = {"0", "64", "128", "256", "512", "1024"};
        for (String value : values) {
            menu.option(shownDsd(value), "", value.equals(current),
                    () -> saveActiveProfileField(profiles, body, status, slot, "dsd", current, value));
        }
        menu.present();
    }

    private void chooseRemoteModDither(LinearLayout profiles, LinearLayout body, TextView status, String slot, String current) {
        PlayerSheet menu = new PlayerSheet(host, UiStrings.t("DSD 调制抖动"));
        String[] values = {"0", "0.5", "1", "-0.5", "-1"};
        for (String value : values) {
            menu.option(value, "", value.equals(current),
                    () -> saveActiveProfileField(profiles, body, status, slot, "moddith", current, value));
        }
        menu.option(UiStrings.t("自定义输入"), current, false,
                () -> promptRemoteText(profiles, body, status, slot, "moddith", UiStrings.t("DSD 调制抖动（−1 至 1）"), current));
        menu.present();
    }

    private void promptRemoteText(LinearLayout profiles, LinearLayout body, TextView status,
                                  String slot, String key, String label, String current) {
        PlayerUi ui = host.ui();
        LinearLayout editor = ui.stack();
        editor.setPadding(ui.dp(17), ui.dp(6), ui.dp(17), ui.dp(6));
        EditText input = ui.input(label);
        input.setSingleLine(true);
        input.setContentDescription(label);
        input.setText(current);
        editor.addView(input);
        host.dialog().setTitle(label).setView(editor)
                .setNegativeButton(UiStrings.t("取消"), null)
                .setPositiveButton(UiStrings.t("保存"), (d, w) -> {
                    String value = input.getText().toString().trim();
                    if (!value.isEmpty()) saveActiveProfileField(profiles, body, status, slot, key, current, value);
                }).show();
    }

    private static String shownRate(String value) {
        if (value == null || value.isEmpty() || "src".equals(value)) return UiStrings.t("随源");
        return value + " Hz";
    }

    private static String shownDsd(String value) {
        if (value == null || value.isEmpty() || "0".equals(value)) return UiStrings.t("关闭");
        return "DSD" + value;
    }

    private static String shownTwoStage(String value) {
        if ("0".equals(value)) return UiStrings.t("一级");
        if ("1".equals(value)) return UiStrings.t("两级");
        return UiStrings.t("自动");
    }

    private static String peqSummary(JSONObject peq) {
        boolean bypass = peq.optBoolean("bypass");
        if (bypass) return UiStrings.t("已旁路");
        JSONArray filters = peq.optJSONArray("filters");
        int count = filters == null ? 0 : filters.length();
        double preamp = peq.optDouble("preamp", 0);
        if (count == 0 && preamp == 0) return UiStrings.t("关闭");
        return UiStrings.f("%1$s 段", count);
    }

    private void profileOptions(LinearLayout profiles, LinearLayout body, String slot, String name, JSONObject settings, JSONObject peq) {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.f("电脑参数组 %1$s", slot));
        TextView status = host.ui().label("", 13, host.ui().muted, false);
        sheet.body.addView(status);
        if (peq != null) host.line(sheet.body, null, UiStrings.t("电脑参数均衡器"), UiStrings.f("编辑和导入到电脑 %1$s 组", slot),
                () -> peqOptions(profiles, body, sheet, status, slot, peq));
        EditText label = host.ui().input(UiStrings.t("参数组名称"));
        label.setContentDescription(UiStrings.t("参数组名称"));
        label.setText(name);
        sheet.body.addView(label);
        host.line(sheet.body, null, UiStrings.t("重命名"), "", () -> {
            String value = label.getText().toString().trim();
            if (value.isEmpty()) { host.ui().inputError(label, UiStrings.t("请输入名称")); return; }
            profileChange(profiles, body, sheet, status, with(fields("action", "rename", "slot", slot), "name", value));
        });
        if (settings != null) {
            String[] keys = {"rate", "bits", "dacbits", "dsd", "moddith", "backend", "device", "buffer"};
            String[] labels = {UiStrings.t("PCM 输出率（Hz 或 src）"), UiStrings.t("PCM 输出位深"), UiStrings.t("DAC 有效位深（0 或 8–32）"),
                    UiStrings.t("DSD 倍率（0 关闭）"), UiStrings.t("DSD 调制抖动（−1 至 1）"), UiStrings.t("输出后端"), UiStrings.t("输出设备"), UiStrings.t("缓冲（毫秒）")};
            java.util.Map<String, EditText> edits = new java.util.LinkedHashMap<>();
            java.util.Map<String, String> choices = new java.util.LinkedHashMap<>();
            profileFilter(sheet, settings, choices, "filter", UiStrings.t("PCM 滤波"), false);
            profileFilter(sheet, settings, choices, "sdmfilt", UiStrings.t("SDM 滤波"), true);
            profileChoice(sheet, settings, choices, "twostage", UiStrings.t("两段升频"),
                    new String[]{"auto","0","1"}, new String[]{UiStrings.t("自动"),UiStrings.t("一级"),UiStrings.t("两级")});
            profileChoice(sheet, settings, choices, "shaper", UiStrings.t("PCM 抖动与噪声整形"),
                    new String[]{"auto","none","TPDF","RPDF","Gauss1","NS1","NS4","NS5","NS9","LNS15","shaped"}, null);
            for (int i = 0; i < keys.length; i++) {
                if (!settings.has(keys[i])) continue;
                sheet.body.addView(host.ui().label(labels[i], 13, host.ui().muted, false));
                EditText field = host.ui().input(labels[i]);
                field.setContentDescription(labels[i]);
                field.setText(settings.optString(keys[i]));
                sheet.body.addView(field);
                edits.put(keys[i], field);
            }
            host.line(sheet.body, null, UiStrings.t("保存电脑参数"), UiStrings.t("正在使用的组保存后立即生效，其他组切换时生效。"), () -> {
                JSONObject form = fields("action", "save", "slot", slot);
                choices.forEach((key, changed) -> {
                    if (!changed.equals(settings.optString(key))) with(form, key, changed);
                });
                edits.forEach((key, edit) -> {
                    String changed = edit.getText().toString().trim();
                    if (!changed.equals(settings.optString(key))) with(form, key, changed);
                });
                if (form.length() == 2) { status.setText(UiStrings.t("参数没有变化")); return; }
                profileChange(profiles, body, sheet, status, form);
            });
        }
        sheet.present();
    }

    private void profileFilter(PlayerSheet parent, JSONObject settings, java.util.Map<String, String> choices,
                               String key, String label, boolean dsd) {
        if (!settings.has(key)) return;
        TextView row = host.ui().chip(label + " · " + shownValue(settings.optString(key)), false, () -> {
            int session = controller.sessionRevision();
            FilterPicker.showRemote(host, dsd, choices.getOrDefault(key, settings.optString(key)), NativeDsp.presetNames(), value -> {
                if (!parent.showing() || !host.remoteMode() || session != controller.sessionRevision()) return;
                choices.put(key, value);
                TextView selected = parent.body.findViewWithTag(key);
                if (selected != null) selected.setText(label + " · " + shownValue(value));
            });
        });
        row.setContentDescription(UiStrings.f("选择电脑%1$s", label));
        row.setTag(key);
        parent.body.addView(row);
    }

    private void profileChoice(PlayerSheet parent, JSONObject settings, java.util.Map<String, String> choices,
                               String key, String label, String[] values, String[] friendly) {
        if (!settings.has(key)) return;
        TextView choice = host.ui().chip(label + " · " + shownValue(settings.optString(key)), false, () -> {
            PlayerSheet menu = new PlayerSheet(host, label);
            String current = choices.getOrDefault(key, settings.optString(key));
            for (int i = 0; i < values.length; i++) {
                String value = values[i], shown = friendly == null ? shownValue(value) : friendly[i];
                menu.option(shown, "", value.equals(current), () -> {
                    choices.put(key, value);
                    TextView selected = parent.body.findViewWithTag(label);
                    if (selected != null) selected.setText(label + " · " + shown);
                });
            }
            menu.present();
        });
        choice.setTag(label);
        parent.body.addView(choice);
    }

    private static String shownValue(String value) {
        if (value.isEmpty() || "auto".equals(value)) return UiStrings.t("自动");
        if ("none".equals(value)) return UiStrings.t("关闭");
        return value;
    }

    private void peqOptions(LinearLayout profiles, LinearLayout body, PlayerSheet profile,
                            TextView status, String slot, JSONObject baseline) {
        PlayerSheet menu = new PlayerSheet(host, UiStrings.f("电脑 %1$s 组 · 参数均衡器", slot));
        int revision = controller.sessionRevision();
        java.util.function.Consumer<JSONObject> save = changed -> {
            if (!host.remoteMode() || revision != controller.sessionRevision()) {
                host.toast(UiStrings.t("电脑连接已改变，请重新打开参数组"));
                return;
            }
            controller.request("GET", "/studio", null, (reply, error) -> {
                if (reply == null) { host.toast(error); return; }
                JSONObject latest = RemotePeq.slot(reply, slot);
                JSONObject current = latest == null ? null : latest.optJSONObject("peq");
                if (current == null || !baseline.toString().equals(current.toString())) {
                    host.toast(RemotePeq.CONFLICT);
                    return;
                }
                profileChange(profiles, body, profile, status, RemotePeq.saveForm(slot, baseline, changed));
            });
        };
        menu.option(UiStrings.t("编辑电脑 PEQ"), "", false, () -> {
            try {
                EqEditorDialog.show(host, host.ui(), RemotePeq.editor(baseline), false, UiStrings.f("电脑 %1$s 组", slot), 0,
                        edited -> {
                            try {
                                JSONObject changed = RemotePeq.wire(baseline, edited);
                                host.confirm(UiStrings.f("保存到电脑 %1$s 组？", slot), UiStrings.t("将替换该组频段和前级。"), () -> save.accept(changed));
                            } catch (org.json.JSONException | IllegalArgumentException error) { host.toast(peqError(error)); }
                        }, null, null, null);
            } catch (org.json.JSONException | IllegalArgumentException error) { host.toast(peqError(error)); }
        });
        boolean bypass = baseline.optBoolean("bypass");
        menu.option(bypass ? UiStrings.t("启用电脑 PEQ") : UiStrings.t("旁路电脑 PEQ"), UiStrings.t("保留该组现有频段"), false, () -> {
            try {
                JSONObject changed = new JSONObject(baseline.toString()).put("bypass", !bypass);
                save.accept(changed);
            } catch (org.json.JSONException error) { host.toast(peqError(error)); }
        });
        menu.option(UiStrings.t("导入耳机 EQ"), UiStrings.t("从耳机库选择曲线"), false, () -> HeadphoneCatalog.show(host, new JSONObject(),
                UiStrings.f("电脑 %1$s 组", slot), correction -> {
                    JSONObject headphone = correction.optJSONObject("headphoneEq");
                    if (headphone == null) return;
                    try { save.accept(RemotePeq.replacement(baseline, headphone.optJSONArray("eq"),
                            headphone.optDouble("eqPreampDb"), true)); }
                    catch (org.json.JSONException error) { throw new IllegalArgumentException(peqError(error)); }
                }));
        menu.option(UiStrings.t("导入 PEQ"), UiStrings.t("打开参数文件"), false, () -> {
            pendingPeqImport = uri -> EqImport.previewReplacement(host, uri, UiStrings.f("电脑 %1$s 组", slot), imported -> {
                try {
                    JSONArray bands = imported.bands.length() == 0 ? RemotePeq.editor(baseline).getJSONArray("eq") : imported.bands;
                    double preamp = imported.hasPreamp ? imported.preampDb : baseline.optDouble("preamp");
                    save.accept(RemotePeq.replacement(baseline, bands, preamp, imported.bands.length() > 0));
                } catch (org.json.JSONException error) { throw new IllegalArgumentException(peqError(error)); }
            });
            host.pickAudio(PICK_PEQ, false);
        });
        menu.present();
    }

    void peqPicked(android.net.Uri uri) {
        java.util.function.Consumer<android.net.Uri> action = pendingPeqImport;
        pendingPeqImport = null;
        if (uri != null && action != null && host.remoteMode()) action.accept(uri);
    }

    private static String peqError(Exception failure) {
        return failure instanceof IllegalArgumentException ? failure.getMessage() : UiStrings.t("无法编辑电脑均衡配置；原有参数已保留");
    }

    private void profileChange(LinearLayout profiles, LinearLayout body, PlayerSheet sheet, TextView status, JSONObject form) {
        if (Boolean.TRUE.equals(status.getTag())) return;
        status.setTag(true);
        status.setText(UiStrings.t("正在发送到电脑…"));
        controller.request("POST", "/studio", form, (reply, error) -> {
            status.setTag(false);
            if (reply == null) {
                if (sheet == null || sheet.showing()) status.setText(error);
                if (sheet == null) host.toast(error);
                return;
            }
            if (sheet != null && sheet.showing()) sheet.dismiss();
            showStudioProfiles();
        });
    }

    private void playMode() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("电脑播放顺序"));
        String[] choices = {UiStrings.t("顺序"), UiStrings.t("列表循环"), UiStrings.t("单曲循环"), UiStrings.t("随机")};
        for (int index = 0; index < choices.length; index++) {
            final int mode = index;
            sheet.option(choices[index], "", status().optInt("mode") == mode,
                    () -> { command("repeat", "mode", Integer.toString(mode)); sheet.dismiss(); });
        }
        sheet.present();
    }

    private void trackOptions(LinearLayout parent, JSONObject item, boolean favorite,
                              String queueRevision, int index, int queueLength) {
        PlayerSheet sheet = new PlayerSheet(host, item.optString("title", UiStrings.t("电脑曲目")));
        String id = item.optString("id");
        android.widget.ImageView cover = new android.widget.ImageView(host);
        cover.setTag("remote-track-cover:" + id);
        cover.setContentDescription(UiStrings.t("电脑专辑封面"));
        cover.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        cover.setVisibility(android.view.View.GONE);
        sheet.body.addView(cover, host.ui().size(-1, 160));
        controller.cover(id, (bitmap, ignored) -> {
            if (bitmap == null) return;
            if (!sheet.showing()) { bitmap.recycle(); return; }
            cover.setImageBitmap(bitmap);
            cover.setVisibility(android.view.View.VISIBLE);
        });
        String album = item.optString("album");
        if (!album.isEmpty()) {
            if (mediaChoices.available()) sheet.option(UiStrings.t("查看电脑专辑"), album, false, () -> {
                sheet.dismiss();
                mediaChoices.album(id);
            });
            else sheet.option(UiStrings.t("搜索专辑"), album, false, () -> {
                sheet.dismiss();
                openLibrarySearch(album);
            });
        }
        sheet.option(UiStrings.t("在电脑播放"), "", false, () -> { command("play", "id", id); sheet.dismiss(); });
        RemoteModeController.Snapshot state = controller.snapshot();
        if (state != null && state.online && RemoteLibraryAudio.offered(state.endpoint, item)) {
            int session = controller.sessionRevision();
            boolean cloudPreparation = state.endpoint.libraryAudioPrepare && "cloud".equals(item.optString("libraryAudioSource"));
            sheet.option(UiStrings.t("在手机播放"), "", false, () -> {
                if (!host.remoteMode() || session != controller.sessionRevision()
                        || controller.snapshot() == null || !controller.snapshot().online) {
                    host.toast(UiStrings.t("电脑未连接"));
                    return;
                }
                host.playPcLibraryTrack(RemoteLibraryAudio.track(host, state.endpoint, item), 0,
                        cloudPreparation ? position -> beginPhonePreparation(state.endpoint, item, session, position) : null);
            });
            if (cloudPreparation) sheet.option(UiStrings.t("缓存后在手机播放"), "", false,
                    () -> beginPhonePreparation(state.endpoint, item, session, 0));
        }
        sheet.option(UiStrings.t("电脑曲目资料"), "", false, () -> trackFacts(item));
        if (!id.isEmpty()) {
            if (mediaChoices.available()) sheet.option(UiStrings.t("选择电脑封面"), "", false, () -> {
                sheet.dismiss();
                mediaChoices.select(id, true, () -> true);
            });
            sheet.option(UiStrings.t("加入电脑歌单"), "", false, () -> libraryPages.addTrack(id));
            sheet.option(UiStrings.t("电脑歌词"), "", false, () -> remoteLyrics.open(id, item.optString("title"), false));
            if (!item.optString("artist").isEmpty())
                sheet.option(UiStrings.t("电脑艺人资料"), item.optString("artist"), false, () -> libraryPages.artist(id, item.optString("artist")));
        }
        if (queueRevision.isEmpty()) {
            sheet.option(UiStrings.t("加入电脑播放队列"), "", false, () ->
                    queueChange(sheet, fields("action", "append", "id", id)));
        } else {
            sheet.option(UiStrings.t("移出队列"), "", false, () ->
                    queueChange(sheet, queueForm("remove", id, queueRevision, index, -1)));
            if (index > 0) sheet.option(UiStrings.t("上移一位"), "", false, () ->
                    queueChange(sheet, queueForm("move", id, queueRevision, index, index - 1)));
            if (index + 1 < queueLength) sheet.option(UiStrings.t("下移一位"), "", false, () ->
                    queueChange(sheet, queueForm("move", id, queueRevision, index, index + 1)));
        }
        if (item.optDouble("cueStart", -1) < 0)
            sheet.option(favorite ? UiStrings.t("从电脑收藏移除") : UiStrings.t("加入电脑收藏"), "", false, () -> {
                controller.request("POST", "/favorites", fields("action", favorite ? "remove" : "add", "id", id),
                        (result, error) -> {
                            if (result == null) { host.toast(error); return; }
                            sheet.dismiss();
                            host.toast(favorite ? UiStrings.t("已从电脑收藏移除") : UiStrings.t("已加入电脑收藏"));
                            if (favorite && parent.isAttachedToWindow()) loadFavorites(parent, 0);
                        });
            });
        sheet.present();
    }

    private void trackFacts(JSONObject item) {
        PlayerSheet facts = new PlayerSheet(host, UiStrings.t("电脑曲目资料"));
        host.section(facts.body, item.optString("title", UiStrings.t("电脑曲目")), null, null);
        fact(facts, "艺人", item.optString("artist"));
        fact(facts, "专辑", item.optString("album"));
        fact(facts, "发行年份", item.optString("year"));
        fact(facts, "音乐类型", item.optString("genre"));
        fact(facts, "厂牌", item.optString("label"));
        int rate = item.optInt("sampleRate"), bits = item.optInt("bits");
        if (rate > 0) fact(facts, "采样率", MainActivity.rate(rate));
        if (bits > 0) fact(facts, "位深", UiStrings.f("%1$s 位", bits));
        double seconds = item.optDouble("duration", 0);
        if (Double.isFinite(seconds) && seconds > 0) fact(facts, "时长", MainActivity.time(Math.round(seconds * 1000)));
        facts.present();
    }

    private void fact(PlayerSheet sheet, String label, String value) {
        if (!value.trim().isEmpty()) host.line(sheet.body, null, UiStrings.t(label), value, null);
    }

    private void queueChange(PlayerSheet sheet, JSONObject form) {
        controller.request("POST", "/queue", form, (reply, error) -> {
            if (reply == null) { host.toast(error); return; }
            sheet.dismiss();
            host.toast(UiStrings.t("电脑队列已更新"));
        });
    }

    private static JSONObject queueForm(String action, String id, String revision, int index, int destination) {
        JSONObject form = with(fields("action", action, "id", id), "revision", revision);
        with(form, "index", Integer.toString(index));
        if (destination >= 0) with(form, "to", Integer.toString(destination));
        return form;
    }

    private void favorites(LinearLayout body) {
        host.section(body, UiStrings.t("电脑收藏"), null, null);
        LinearLayout list = host.ui().stack();
        body.addView(list);
        loadFavorites(list, 0);
    }

    private void loadFavorites(LinearLayout list, int offset) {
        list.removeAllViews();
        controller.request("GET", "/favorites?offset=" + offset + "&limit=50", null, (reply, error) -> {
            if (!list.isAttachedToWindow()) return;
            if (reply == null) { host.line(list, null, error, "", null); return; }
            JSONArray items = reply.optJSONArray("items");
            if (items == null || items.length() == 0) host.line(list, null, UiStrings.t("电脑收藏为空"), "", null);
            else addTracks(list, items, true, "");
            if (offset > 0) host.line(list, null, UiStrings.t("上一页"), "", () -> loadFavorites(list, offset - 50));
            if (reply.optBoolean("hasMore")) host.line(list, null, UiStrings.t("下一页"), "", () -> loadFavorites(list, offset + 50));
        });
    }

    private void device(LinearLayout body) {
        host.section(body, UiStrings.t("电脑遥控"), null, null);
        host.line(body, "device", header(), UiStrings.t("电脑曲库 → 电脑播放"), this::begin);
        deviceChainSummary = chainEntry(body, UiStrings.t("电脑信号链"));
        host.line(body, null, UiStrings.t("断开当前连接"), UiStrings.t("保留电脑配对，可重新连接"), () -> {
            controller.disconnect();
            host.navigate(MainActivity.DEVICES);
        });
    }

    private String toggleIcon() { return status().optBoolean("cloudPreparing") ? "stop" : playing() ? "pause" : "play"; }

    private String toggleLabel() {
        return status().optBoolean("cloudPreparing") ? UiStrings.t("取消") : playing() ? UiStrings.t("暂停") : UiStrings.t("播放");
    }

    private void toggle() {
        if (status().optBoolean("cloudPreparing")) { command("stop", null, null); return; }
        if (playing()) { command("pause", null, null); return; }
        if (status().optBoolean("paused")) { resumeWithPreview(); return; }
        RemoteModeController.Snapshot snapshot = controller.snapshot();
        if (snapshot == null || !snapshot.online) { host.toast(UiStrings.t("电脑未连接")); return; }
        String id = status().optString("id");
        if (id.isEmpty()) {
            JSONArray queue = snapshot.queue.optJSONArray("items");
            JSONObject track = queue == null ? null : queue.optJSONObject(Math.max(0, snapshot.queue.optInt("index")));
            if (track != null) id = track.optString("id");
        }
        if (id.isEmpty()) host.toast(UiStrings.t("请从电脑曲库选择要播放的曲目"));
        else command("play", "id", id);
    }
    private void command(String action, String key, String value) {
        if ("play".equals(action) || "next".equals(action) || "previous".equals(action) || "stop".equals(action)) {
            ++seekRequest;
            seekPreview.clear();
            resumeCorrection = null;
        }
        controller.request("POST", "/command", fields("action", action, key, value),
                (reply, error) -> { if (reply == null) host.toast(error); });
    }

    private JSONObject status() {
        RemoteModeController.Snapshot state = controller.snapshot();
        if (state == null) return new JSONObject();
        return unpack(state.status);
    }

    private static JSONObject unpack(JSONObject response) {
        JSONObject nested = response.optJSONObject("status");
        return nested == null ? response : nested;
    }

    private boolean playing() { JSONObject status = status(); return status.optBoolean("playing") && !status.optBoolean("paused"); }
    private String title() {
        JSONObject status = status();
        String title = status.optString("title");
        if (RemoteSignalFacts.cd(status) && !status.optString("sourceName").isEmpty())
            title = status.optString("sourceName");
        if (title.isEmpty()) title = status.optString("sourceName");
        return title.isEmpty() ? UiStrings.t("电脑播放器") : title;
    }
    private String details() {
        RemoteModeController.Snapshot state = controller.snapshot();
        if (state == null || !state.online) return state == null ? UiStrings.t("未连接") : state.error;
        JSONObject status = status();
        if (status.optBoolean("cloudPreparing")) return preparingAudio(status.optLong("cloudBytes"), status.optLong("cloudTotal"));
        String mode = status.optBoolean("paused") ? UiStrings.t("电脑已暂停") : playing() ? UiStrings.t("电脑正在播放") : UiStrings.t("电脑已停止");
        String playbackError = status.optString("error");
        if (!playbackError.isEmpty()) return mode + " · " + UiStrings.nativeError(playbackError);
        if (status.optDouble("dur", 0) > 0)
            mode += " · " + clock(status.optDouble("pos", 0)) + " / " + clock(status.optDouble("dur", 0));
        String artist = status.optString("artist");
        return artist.isEmpty() ? mode : artist + " · " + mode;
    }

    private String preparingAudio(long current, long total) {
        String bytes = android.text.format.Formatter.formatShortFileSize(host, Math.max(0, current));
        if (total > 0) bytes += " / " + android.text.format.Formatter.formatShortFileSize(host, total);
        return UiStrings.f("正在缓存电脑音频 · %1$s", bytes);
    }

    void closePhoneSourcePreparation() {
        if (preparingSource != null) preparingSource.sheet.dismiss();
    }

    boolean preparingPhoneSource() { return preparingSource != null && preparingSource.active(); }

    private void beginPhonePreparation(RemoteModeController.Endpoint endpoint, JSONObject track, int revision, long positionMs) {
        if (!host.remoteMode() || revision != controller.sessionRevision()) return;
        closePhoneSourcePreparation();
        preparingSource = new PhoneSourcePreparation(endpoint, track, revision, positionMs);
        preparingSource.start();
    }

    private final class PhoneSourcePreparation {
        final PlayerSheet sheet;
        private final TextView progress;
        private final RemoteModeController.Endpoint endpoint;
        private final JSONObject track;
        private final int revision;
        private final long positionMs;
        private String job = "";
        private boolean completed, canceled;
        private int retries;
        private final Runnable poll = () -> request("status");

        PhoneSourcePreparation(RemoteModeController.Endpoint endpoint, JSONObject track, int revision, long positionMs) {
            this.endpoint = endpoint;
            this.track = track;
            this.revision = revision;
            this.positionMs = positionMs;
            sheet = new PlayerSheet(host, UiStrings.t("缓存后在手机播放"));
            progress = host.ui().label(preparingAudio(0, track.optLong("bytes")), 14, host.ui().copy, false);
            sheet.body.addView(progress);
            sheet.option(UiStrings.t("取消"), "", false, () -> { });
            sheet.onDismiss(() -> {
                progress.removeCallbacks(poll);
                if (preparingSource == this) preparingSource = null;
                if (!completed) cancel();
            });
        }

        void start() { sheet.present(); request("start"); }

        private boolean active() {
            return preparingSource == this && sheet.showing() && revision == controller.sessionRevision();
        }

        private void request(String action) {
            if (!active()) return;
            controller.prepareLibraryAudio(form(action), (reply, error) -> {
                if (reply != null && !reply.optString("job").isEmpty()) job = reply.optString("job");
                if (!active()) { cancel(); return; }
                if (reply == null) {
                    if (!job.isEmpty() && retries++ < 2) progress.postDelayed(poll, 1200);
                    else failed(error);
                    return;
                }
                retries = 0;
                switch (reply.optString("state")) {
                    case "running" -> {
                        progress.setText(preparingAudio(reply.optLong("bytes"), reply.optLong("total")));
                        if (job.isEmpty()) failed(""); else progress.postDelayed(poll, 1100);
                    }
                    case "ready" -> {
                        completed = true;
                        sheet.dismiss();
                        host.playPcLibraryTrack(RemoteLibraryAudio.track(host, endpoint, track), positionMs, null);
                    }
                    default -> failed(UiStrings.nativeError(reply.optString("error")));
                }
            });
        }

        private JSONObject form(String action) {
            JSONObject fields = fields("action", action, "id", track.optString("id"));
            return job.isEmpty() ? fields : with(fields, "job", job);
        }

        private void failed(String reason) {
            progress.setText(reason.isEmpty() ? UiStrings.t("电脑音频缓存失败") : reason);
        }

        private void cancel() {
            if (canceled || completed || job.isEmpty() || revision != controller.sessionRevision()) return;
            canceled = true;
            controller.prepareLibraryAudio(form("cancel"), (reply, error) -> { });
        }
    }

    private static String clock(double seconds) {
        int whole = (int) Math.max(0, seconds);
        return String.format(java.util.Locale.ROOT, "%d:%02d", whole / 60, whole % 60);
    }

    private static JSONObject fields(String baseKey, String baseValue, String key, String value) {
        JSONObject fields = with(new JSONObject(), baseKey, baseValue);
        return key == null ? fields : with(fields, key, value);
    }

    private static JSONObject with(JSONObject fields, String key, String value) {
        try {
            fields.put(key, value);
        } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
        return fields;
    }
}
