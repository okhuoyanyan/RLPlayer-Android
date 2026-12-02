package org.rlplayer.android;

import android.app.Dialog;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONObject;

final class RemoteLyricsView {
    private final MainActivity host;
    private final RemoteModeController remote;
    private final RemoteMediaChoices choices;
    private final java.util.function.ObjDoubleConsumer<RemoteSignalFacts.Position> seek;
    private final java.util.function.ToDoubleFunction<JSONObject> previewPosition;
    private final Runnable toggle;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable clock = this::tick;
    private Dialog pane;
    private LinearLayout inline;
    private View retry;
    private String shownNote = "";
    private boolean loading;
    private TextView title, artistLabel, note;
    private ImageView cover;
    private View chooseLyrics;
    private ListView list;
    private Rows rows;
    private SeekBar timeline;
    private TextView playbackClock;
    private PlayerUi.Icon playbackButton;
    private PlayerUi palette;
    private RemoteSignalFacts.Position seekGesture;
    private boolean dragging;
    private LyricsFollow follow;
    private LocalLyrics document;
    private LocalLyrics.Word activeWord;
    private String current = "", fixedId = "", fixedTitle = "";
    private String coverRevision = "", lyricsRevision = "";
    private int coverGeneration;
    private boolean followTrack, online;
    private String owner = "";
    private long sourceOffsetMs;
    private long seenAt;
    private int generation, session, highlighted = -1;
    private JSONObject latest;

    RemoteLyricsView(MainActivity host, RemoteModeController controller, RemoteMediaChoices choices,
                     java.util.function.ObjDoubleConsumer<RemoteSignalFacts.Position> seek,
                     java.util.function.ToDoubleFunction<JSONObject> previewPosition, Runnable toggle) {
        this.host = host; this.remote = controller; this.choices = choices;
        this.seek = seek; this.previewPosition = previewPosition; this.toggle = toggle;
    }

    void close() {
        dismissDialog();
        detachInline();
        main.removeCallbacks(clock);
    }

    private boolean activeSurface() { return inline != null || pane != null && pane.isShowing(); }
    boolean currentDialog() { return pane != null && pane.isShowing() && followTrack; }

    void dismissDialog() {
        Dialog old = pane;
        if (old == null) return;
        pane = null;
        resetReader();
        old.dismiss();
    }

    void detachInline() {
        if (inline == null) return;
        inline = null;
        resetReader();
    }

    private void resetReader() {
        ++generation;
        ++coverGeneration;
        if (follow != null) follow.reset();
        main.removeCallbacks(clock);
        document = null;
        highlighted = -1;
        activeWord = null;
        retry = null;
    }

    void embed(LinearLayout parent, View choose) {
        dismissDialog();
        boolean continuing = inline != null;
        followTrack = true;
        PlayerUi ui = palette = host.signalPalette();
        inline = ui.stack();
        inline.setTag("now-inline-lyrics");
        if (parent.getParent() instanceof NowPlayingViewport) {
            parent.addView(inline, ui.size(-1, Math.max(118, host.contentHeightDp() - 100)));
        } else {
            parent.addView(inline, new LinearLayout.LayoutParams(-1, 0, 1));
        }
        chooseLyrics = choose;
        cover = null;
        title = artistLabel = playbackClock = null;
        timeline = null;
        playbackButton = null;
        note = ui.label("", 14, ui.muted, false);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        inline.addView(note, ui.size(-1, -2));
        list = new ListView(host);
        ui.focusList(list);
        list.setTag("now-lyric-lines");
        list.setDivider(null);
        list.setVerticalScrollBarEnabled(false);
        NowPlayingViewport.bindLyricFocus(list);
        rows = new Rows(document, ui, true);
        list.setAdapter(rows);
        if (follow != null) follow.reset();
        follow = new LyricsFollow(list);
        bindLineSelection();
        inline.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        retry = ui.chip(UiStrings.t("重试"), false, () -> load(0));
        retry.setMinimumHeight(ui.dp(48));
        inline.addView(retry, ui.size(-1, -2));
        if (!continuing) session = -1;
        else showNote(shownNote, document != null);
        refresh();
        main.removeCallbacks(clock);
        main.post(clock);
    }

    private String tuningKey(String id) {
        var snapshot = remote.snapshot();
        String endpoint = snapshot == null || snapshot.endpoint == null ? owner : snapshot.endpoint.address;
        return "pc/" + android.net.Uri.encode(endpoint) + "/" + android.net.Uri.encode(id);
    }

    void adjust(String id) {
        LyricTuning.show(host, tuningKey(id), () -> {
            if (rows != null) rows.notifyDataSetChanged();
            seekPreviewChanged();
            if (host.outputService() != null) host.outputService().refreshLyricStyle();
        });
    }

    private long totalOffset() {
        return sourceOffsetMs + LyricTuning.offset(host,tuningKey(current));
    }

    void chooseCurrentLyrics() {
        String id = current;
        if (!selectionAvailable()) return;
        choices.select(id, false, () -> inline != null && id.equals(current) && selectionAvailable());
    }

    void open(String track, String name, boolean followPlayingTrack) {
        detachInline();
        dismissDialog();
        followTrack = followPlayingTrack;
        fixedId = track; fixedTitle = name;
        session = -1;
        RemoteModeController.Snapshot initial = remote.snapshot();
        owner = initial == null ? "" : initial.endpoint.address;
        Dialog surface = new PhysicalRemote.KeyDialog(host, android.R.style.Theme_Material_NoActionBar);
        pane = surface;
        PlayerUi ui = palette = host.signalPalette();
        boolean wide = host.wide();
        LinearLayout page = ui.stack();
        page.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{ui.panel, ui.bg, ui.bg}));
        page.setFitsSystemWindows(true);
        LinearLayout head = ui.row();
        head.setPadding(ui.dp(7), 0, ui.dp(12), 0);
        head.addView(ui.iconButton("down", UiStrings.t("收起歌词"), surface::dismiss), ui.size(48, 48));
        head.addView(ui.label(UiStrings.t("电脑歌词"), 17, ui.ink, true), ui.weight());
        chooseLyrics = ui.iconButton("more", UiStrings.t("歌词选项"), () -> {
            String id = current;
            java.util.function.BooleanSupplier valid = () -> pane == surface && surface.isShowing()
                    && id.equals(current) && selectionAvailable();
            PlayerSheet options = new PlayerSheet(host, UiStrings.t("歌词选项"));
            if (!id.isEmpty()) options.option(UiStrings.t("歌词字号与同步"), "", false, () -> adjust(id));
            if (online && !id.isEmpty() && document == null) options.option(UiStrings.t("重试"), "", false, () -> {
                if (pane == surface && id.equals(current)) load(0);
            });
            if (selectionAvailable()) {
                options.option(UiStrings.t("选择电脑歌词"), "", false, () -> choices.select(id, false, valid));
                options.option(UiStrings.t("选择电脑封面"), "", false, () -> choices.select(id, true, valid));
            }
            options.present();
        });
        head.addView(chooseLyrics, ui.size(48, 48));
        page.addView(head, ui.size(-1, 52));

        LinearLayout stage = wide ? ui.row() : ui.stack();
        stage.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), ui.dp(16));
        stage.setGravity(wide ? Gravity.CENTER_VERTICAL : Gravity.TOP);
        LinearLayout identity = wide ? ui.stack() : ui.row();
        identity.setGravity(wide ? Gravity.START : Gravity.CENTER_VERTICAL);
        int side = wide ? Math.max(68, Math.min(145, host.availableWindowDp().getHeight() - 208)) : 58;
        FrameLayout sleeve = new FrameLayout(host);
        sleeve.setBackground(ui.box(ui.tint, 12, false));
        sleeve.setClipToOutline(true);
        sleeve.addView(ui.icon("music", ui.accent), new FrameLayout.LayoutParams(ui.dp(side / 2), ui.dp(side / 2), Gravity.CENTER));
        cover = new ImageView(host);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        sleeve.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        identity.addView(sleeve, ui.size(side, side));
        ui.gap(identity, 14);
        LinearLayout meta = ui.stack();
        title = ui.label("", wide ? 23 : 19, ui.ink, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        meta.addView(title);
        artistLabel = ui.label("", 14, ui.muted, false);
        artistLabel.setPadding(0, ui.dp(6), 0, 0);
        meta.addView(artistLabel);
        identity.addView(meta, wide ? ui.size(-1, -2) : ui.weight());
        stage.addView(identity, wide ? ui.size(Math.min(240, host.availableWindowDp().getWidth() / 3), -2)
                : ui.size(-1, -2));
        ui.gap(stage, wide ? 25 : 16);
        LinearLayout verses = ui.stack();
        verses.setGravity(Gravity.CENTER_VERTICAL);
        note = ui.label("", 13, ui.muted, false);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        verses.addView(note, ui.size(-1, -2));
        list = new ListView(host);
        ui.focusList(list);
        list.setDivider(null);
        list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false);
        list.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            int inset = Math.min(ui.dp(112), Math.max(ui.dp(24), (b - t) / 5));
            if (list.getPaddingTop() != inset) list.setPadding(0, inset, 0, ui.dp(26));
        });
        rows = new Rows(document, ui, false);
        list.setAdapter(rows);
        follow = new LyricsFollow(list);
        bindLineSelection();
        verses.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        stage.addView(verses, wide ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, 0, 1));
        page.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        page.addView(transport(ui), ui.size(-1, 48));
        surface.setContentView(page);
        surface.setOnDismissListener(ignored -> {
            if (pane != surface) return;
            pane = null;
            resetReader();
        });
        surface.show();
        Window window = surface.getWindow();
        if (window != null) {
            window.setLayout(-1, -1);
            window.setStatusBarColor(ui.bg);
            window.setNavigationBarColor(ui.bg);
            window.getDecorView().setSystemUiVisibility(ui.lightTheme ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
        }
        refresh();
        main.post(clock);
    }

    private void bindLineSelection() {
        list.setOnItemClickListener((parent, row, index, id) -> {
            RemoteSignalFacts.Position media = currentPosition();
            if (media == null || document == null || !document.timed || index >= document.lines.size()) return;
            seek.accept(media, Math.max(0, Math.min(media.duration(), (document.lines.get(index).timeMs - totalOffset()) / 1000.0)));
            follow.resume();
        });
    }

    private View transport(PlayerUi ui) {
        LinearLayout bar = ui.row();
        bar.setPaddingRelative(ui.dp(14), 0, ui.dp(23), 0);
        playbackButton = (PlayerUi.Icon) ui.iconButton("play", UiStrings.t("播放"), toggle);
        bar.addView(playbackButton, ui.size(48, 48));
        timeline = new SeekBar(host);
        timeline.setMax(1000);
        ui.focusControl(timeline);
        timeline.setContentDescription(UiStrings.t("歌词播放进度"));
        timeline.setProgressTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        timeline.setThumbTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        timeline.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(ui.line));
        seekGesture = null;
        dragging = false;
        timeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar slider) {
                dragging = true;
                seekGesture = currentPosition();
            }
            @Override public void onProgressChanged(SeekBar slider, int progress, boolean fromUser) {
                if (!fromUser) return;
                RemoteSignalFacts.Position media = dragging ? seekGesture : currentPosition();
                if (media == null) return;
                double at = media.duration() * progress / 1000;
                playbackClock.setText(MainActivity.time(Math.round(at * 1000)));
                if (!dragging) seek.accept(media, at);
            }
            @Override public void onStopTrackingTouch(SeekBar slider) {
                RemoteSignalFacts.Position media = seekGesture;
                seekGesture = null;
                dragging = false;
                if (media != null && media.matches(currentPosition())) {
                    seek.accept(media, media.duration() * slider.getProgress() / 1000);
                    follow.resume();
                }
            }
        });
        bar.addView(timeline, new LinearLayout.LayoutParams(0, ui.dp(48), 1));
        playbackClock = ui.oneLine("", 12, ui.muted, false);
        bar.addView(playbackClock);
        return bar;
    }

    void refresh() {
        if (!activeSurface()) return;
        RemoteModeController.Snapshot state = remote.snapshot();
        boolean available = state != null && state.online;
        JSONObject status = state == null ? new JSONObject() : state.status;
        JSONObject nested = status.optJSONObject("status");
        if (nested != null) status = nested;
        if (latest != status) { latest = status; seenAt = SystemClock.elapsedRealtime(); }
        String next = followTrack ? status.optString("id") : fixedId;
        if (!followTrack && available && !owner.isEmpty() && !owner.equals(state.endpoint.address)) {
            if (online) {
                online = false;
                ++generation;
                document = null;
                highlighted = -1;
                activeWord = null;
                follow.reset();
                rows.replace(null);
            }
            cover.setImageDrawable(null);
            chooseLyrics.setVisibility(View.GONE);
            showNote(UiStrings.t("电脑已切换，请从当前电脑曲库重新打开"));
            return;
        }
        boolean changed = online != available || session != remote.sessionRevision() || !current.equals(next);
        boolean playingItem = next.equals(status.optString("id"));
        String nextCover = playingItem ? RemoteMediaChoices.revision(status, "cover") : "";
        String nextLyrics = playingItem ? RemoteMediaChoices.revision(status, "lyrics") : "";
        if (changed) {
            online = available; session = remote.sessionRevision(); current = next;
            String song = followTrack ? (RemoteSignalFacts.cd(status) ? status.optString("sourceName")
                    : status.optString("title", status.optString("sourceName"))) : fixedTitle;
            if (title != null) title.setText(song.isEmpty() ? UiStrings.t("电脑歌词") : song);
            String artist = next.equals(status.optString("id")) ? status.optString("artist") : "";
            if (artistLabel != null) {
                artistLabel.setText(artist);
                artistLabel.setVisibility(artist.isEmpty() ? View.GONE : View.VISIBLE);
            }
        }
        if (changed || !coverRevision.equals(nextCover)) { coverRevision = nextCover; loadCover(); }
        if (changed || !lyricsRevision.equals(nextLyrics)) { lyricsRevision = nextLyrics; load(0); }
        chooseLyrics.setVisibility(selectionAvailable() || inline == null && online && !current.isEmpty()
                ? View.VISIBLE : View.GONE);
    }

    private boolean selectionAvailable() {
        return choices.available() && online && !current.isEmpty()
                && (latest == null || !current.equals(latest.optString("id")) || !RemoteSignalFacts.cd(latest));
    }

    void mediaChanged(String id, boolean changedCover) {
        if (!activeSurface() || (!id.isEmpty() && !current.equals(id))) return;
        if (changedCover) loadCover();
        else load(0);
    }

    private void loadCover() {
        int ticket = ++coverGeneration;
        if (cover == null) return;
        cover.setImageDrawable(null);
        if (!online || current.isEmpty()) return;
        Dialog opened = pane;
        remote.cover(current, (picture, error) -> {
            if (picture == null) return;
            if (pane == opened && pane.isShowing() && ticket == coverGeneration && online) cover.setImageBitmap(picture);
            else picture.recycle();
        });
    }

    private void load(int attempts) {
        if (!activeSurface()) return;
        int ticket = ++generation;
        String id = current;
        document = null;
        sourceOffsetMs = 0;
        highlighted = -1;
        activeWord = null;
        follow.reset();
        rows.replace(null);
        loading = false;
        if (!online) { showNote(UiStrings.t("电脑未连接，重连后会重新读取歌词")); return; }
        if (id.isEmpty()) { showNote(UiStrings.t("请在电脑选择要播放的曲目")); return; }
        loading = true;
        showNote(UiStrings.t("正在读取电脑歌词…"));
        remote.request("GET", "/lyrics?id=" + RemoteModeTransport.encode(id), null, (reply, error) -> {
            if (!activeSurface() || ticket != generation || !id.equals(current)) return;
            loading = false;
            if (reply == null) { showNote(UiStrings.t("暂时无法读取歌词，请稍后重试。")); return; }
            if (reply.has("id") && !id.equals(reply.optString("id"))) { showNote(UiStrings.t("电脑返回了其他曲目的歌词")); return; }
            String text = reply.isNull("text") ? "" : reply.optString("text");
            if (text.length() > 256 * 1024) { showNote(UiStrings.t("电脑返回的歌词超出显示范围")); return; }
            boolean pending = reply.optBoolean("pending");
            if (text.isEmpty()) {
                if (pending && attempts < 3) {
                    loading = true;
                    showNote(UiStrings.t("电脑正在查找歌词…"));
                    main.postDelayed(() -> {
                        if (ticket == generation) load(attempts + 1);
                    }, 1900);
                } else if (pending) showNote(UiStrings.t("电脑已有待处理请求，请稍后重试"));
                else if (reply.optBoolean("instrumental")) showNote(UiStrings.t("此版本被标记为纯器乐"));
                else showNote(UiStrings.t("电脑没有可用的歌词"));
                return;
            }
            LocalLyrics lyrics = LocalLyrics.parse(text);
            if (!lyrics.hasBody()) { showNote(UiStrings.t("电脑没有可用的歌词")); return; }
            document = lyrics;
            double offset = reply.optDouble("timeOffset", 0);
            if (Double.isFinite(offset) && Math.abs(offset) <= 86400) sourceOffsetMs = Math.round(offset * 1000);
            showNote(document.timed ? "" : UiStrings.t("歌词没有时间标签，无法同步"), true);
            rows.replace(document);
            updateHighlight();
        });
    }

    private void showNote(String message) { showNote(message, false); }

    private void showNote(String message, boolean hasLyrics) {
        shownNote = message;
        note.setText(message);
        note.setGravity(hasLyrics ? Gravity.START : Gravity.CENTER);
        note.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        list.setVisibility(hasLyrics ? View.VISIBLE : View.GONE);
        if (retry != null) retry.setVisibility(!loading && !hasLyrics && online && !current.isEmpty() ? View.VISIBLE : View.GONE);
        chooseLyrics.setVisibility(selectionAvailable() || inline == null && online && !current.isEmpty()
                ? View.VISIBLE : View.GONE);
    }

    private void tick() {
        if (!activeSurface()) return;
        updateHighlight();
        main.postDelayed(clock, 100);
    }

    private void updateHighlight() {
        int active = -1;
        LocalLyrics.Word word = null;
        boolean belongs = online && latest != null && !current.isEmpty() && current.equals(latest.optString("id"));
        long position = -1;
        if (belongs) {
            double preview = previewPosition.applyAsDouble(latest);
            position = Double.isFinite(preview) ? Math.round(preview * 1000)
                    : positionMs(latest, SystemClock.elapsedRealtime() - seenAt);
        }
        updateTransport(belongs, position);
        if (document != null && document.timed) {
            if (position >= 0) {
                long lyricPosition = position + totalOffset();
                active = document.active(lyricPosition);
                if (active >= 0) word = document.lines.get(active).wordAt(lyricPosition);
            }
        }
        int previous = highlighted;
        boolean changedWord = word != activeWord;
        highlighted = active;
        activeWord = word;
        if (previous != active) restyle(previous);
        if (previous != active || changedWord) restyle(active);
        follow.update(active);
    }

    void seekPreviewChanged() {
        if (activeSurface()) updateHighlight();
    }

    private RemoteSignalFacts.Position currentPosition() {
        return online && latest != null && current.equals(latest.optString("id")) ? RemoteSignalFacts.position(latest) : null;
    }

    private void updateTransport(boolean belongs, long position) {
        if (timeline == null) return;
        RemoteSignalFacts.Position media = currentPosition();
        timeline.setEnabled(media != null);
        playbackButton.setEnabled(belongs);
        boolean playing = belongs && latest.optBoolean("playing") && !latest.optBoolean("paused");
        playbackButton.change(playing ? "pause" : "play", palette.accent);
        String action = playing ? UiStrings.t("暂停") : UiStrings.t("播放");
        if (!android.text.TextUtils.equals(playbackButton.getContentDescription(), action)) {
            playbackButton.setContentDescription(action);
        }
        if (seekGesture != null && !seekGesture.matches(media)) seekGesture = null;
        if (!dragging) {
            timeline.setProgress(media == null || position < 0 ? 0 : (int) Math.min(1000, position / media.duration()));
            String time = position < 0 ? "" : MainActivity.time(position);
            if (!android.text.TextUtils.equals(playbackClock.getText(), time)) playbackClock.setText(time);
        }
    }

    static long positionMs(JSONObject state, long elapsedMs) {
        double at = state.optDouble("pos", Double.NaN);
        if (!Double.isFinite(at) || at < 0 || !(state.optBoolean("playing") || state.optBoolean("paused"))) return -1;
        double elapsed = state.optBoolean("playing") && !state.optBoolean("paused") ? Math.min(1600, Math.max(0, elapsedMs)) : 0;
        double end = state.optDouble("dur", 0) * 1000;
        double estimate = at * 1000 + elapsed;
        return Math.round(end > 0 ? Math.min(estimate, end) : estimate);
    }

    private void restyle(int index) {
        if (document == null || index < 0 || index < list.getFirstVisiblePosition() || index > list.getLastVisiblePosition()) return;
        View visible = list.getChildAt(index - list.getFirstVisiblePosition());
        LocalLyrics.Line line = rows.getItem(index);
        if (line != null && visible instanceof TextView row) styleLine(row, line, index, palette, inline != null, true);
    }

    private void styleLine(TextView row, LocalLyrics.Line line, int index, PlayerUi ui, boolean embedded, boolean live) {
        boolean active = live && index == highlighted;
        if (line == null) {
            row.setText("");
            row.setContentDescription(null);
            row.setSelected(false);
            return;
        }
        LyricsFollow.text(row, line, active ? activeWord : null, ui.accent);
        row.setTextSize(LyricTuning.size(host, embedded ? ui.textSp(active ? 22 : 17) : active ? 24 : 18));
        row.setTextColor(active ? (line.words.isEmpty() ? ui.accent : ui.ink) : ui.muted);
        row.setTypeface(active ? android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                : android.graphics.Typeface.DEFAULT);
        row.setSelected(active);
        row.setContentDescription(active ? UiStrings.f("当前歌词 · %1$s", line.text) : null);
    }

    private final class Rows extends BaseAdapter {
        private LocalLyrics snapshot;
        private final PlayerUi ui;
        private final boolean embedded;

        Rows(LocalLyrics snapshot, PlayerUi ui, boolean embedded) {
            this.snapshot = snapshot; this.ui = ui; this.embedded = embedded;
        }

        void replace(LocalLyrics next) {
            snapshot = next;
            notifyDataSetChanged();
        }

        @Override public boolean areAllItemsEnabled() { return snapshot != null && snapshot.timed; }
        @Override public boolean isEnabled(int index) { return areAllItemsEnabled() && getItem(index) != null; }
        @Override public int getCount() { return snapshot == null ? 0 : snapshot.lines.size(); }
        @Override public LocalLyrics.Line getItem(int index) {
            return index < 0 || index >= getCount() ? null : snapshot.lines.get(index);
        }
        @Override public long getItemId(int index) { return index; }
        @Override public View getView(int index, View old, ViewGroup parent) {
            TextView row = old instanceof TextView ? (TextView) old : ui.label("", 18, ui.muted, false);
            if (old == null) {
                row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                row.setPadding(ui.dp(3), ui.dp(9), ui.dp(5), ui.dp(9));
            }
            styleLine(row, getItem(index), index, ui, embedded, this == rows && snapshot == document);
            return row;
        }
    }
}
