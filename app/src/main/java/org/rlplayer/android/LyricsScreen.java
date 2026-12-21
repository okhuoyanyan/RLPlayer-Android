package org.rlplayer.android;

import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.util.AtomicFile;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

final class LyricsScreen {
    static final int PICK = 15;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final Typeface ACTIVE_LINE_FONT = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final MainActivity activity;
    private final ExecutorService disk = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable lyricClock = this::tickLyrics;
    private android.app.Dialog dialog;
    private LinearLayout inline;
    private View retry;
    private boolean loading;
    private TextView note, clock;
    private android.widget.SeekBar timeline;
    private boolean dragging;
    private ListView rows;
    private TextView empty;
    private PlayerUi.Icon transport;
    private MusicLibrary.Track opened, pending;
    private LocalLyrics document;
    private LocalLyrics convertedDocument;
    private int readingMode;
    private java.util.Map<String,String> readings=java.util.Collections.emptyMap();
    private java.util.Map<String,String> aiLines=java.util.Collections.emptyMap();
    private String aiTaskTag = "none";
    private java.util.concurrent.Future<?> conversion, aiJob;
    private long conversionRevision, aiRevision;
    private MetadataRepository.Request lookup;
    private boolean saved, busy, searching, following;
    private int active = -1, revision;
    private String source = "", message = "";
    private String shownLyric = "";
    private LyricsFollow follow;
    private LocalLyrics.Word activeWord;
    private boolean clockRunning;
    private PlayerUi palette;

    LyricsScreen(MainActivity activity) { this.activity = activity; }
    void close() { if(conversion!=null)conversion.cancel(true); if(aiJob!=null)aiJob.cancel(true); dismissCurrentDialog(); detachInline(); if (lookup != null) lookup.cancel(); disk.shutdown(); }
    private boolean open() { return dialog != null || inline != null; }
    boolean followsPlayback() { return open() && document != null && document.timed; }
    boolean currentDialog() { return dialog != null && dialog.isShowing() && following; }

    void dismissCurrentDialog() {
        android.app.Dialog old = dialog;
        if (old == null) return;
        dialog = null;
        resetReader();
        old.dismiss();
    }

    void detachInline() {
        if (inline == null) return;
        inline = null;
        resetReader();
    }

    private void resetReader() {
        revision++;
        if (lookup != null) lookup.cancel();
        setClockRunning(false);
        if (follow != null) follow.reset();
        follow = null;
        opened = null;
        rows = null;
        retry = null;
        transport = null;
        timeline = null;
        clock = null;
        document = null;
    }

    void embed(LinearLayout parent, MusicLibrary.Track track) {
        dismissCurrentDialog();
        PlayerUi ui = palette = activity.signalPalette();
        inline = ui.stack();
        inline.setTag("now-inline-lyrics");
        if (parent.getParent() instanceof NowPlayingViewport) {
            parent.addView(inline, ui.size(-1, Math.max(118, activity.contentHeightDp() - 100)));
        } else {
            parent.addView(inline, new LinearLayout.LayoutParams(-1, 0, 1));
        }
        note = ui.label("", 13, ui.muted, false);
        inline.addView(note);
        rows = new ListView(activity);
        ui.focusList(rows);
        rows.setTag("now-lyric-lines");
        NowPlayingViewport.bindLyricFocus(rows);
        rows.setDivider(null);
        rows.setVerticalScrollBarEnabled(false);
        if (follow != null) follow.reset();
        follow = new LyricsFollow(rows);
        inline.addView(rows, new LinearLayout.LayoutParams(-1, 0, 1));
        empty = ui.label("", 14, ui.muted, false);
        empty.setGravity(Gravity.CENTER);
        empty.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        inline.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        retry = ui.chip(UiStrings.t("重试"), false, this::search);
        retry.setMinimumHeight(ui.dp(48));
        inline.addView(retry, ui.size(-1, -2));
        following = true;
        if (track == null) {
            empty.setText(UiStrings.t("先选择一首歌曲。"));
            rows.setVisibility(View.GONE);
            retry.setVisibility(View.GONE);
            resetReader();
        } else if (opened == null || !opened.id.equals(track.id)) changeTrack(track);
        else renderLines();
    }

    void libraryUpdated() {
        if (!open() || opened == null) return;
        MusicLibrary.Track track = activity.currentMetadata(opened);
        if (!track.title.equals(opened.title) || !track.artist.equals(opened.artist)
                || !track.album.equals(opened.album) || track.durationMs != opened.durationMs
                || !track.sourceName.equals(opened.sourceName) || !track.uri.equals(opened.uri)
                || !java.util.Objects.equals(track.artwork, opened.artwork)) {
            changeTrack(track);
        }
    }

    void show(MusicLibrary.Track track) {
        if (track == null) { activity.toast(UiStrings.t("先选择一首歌曲。")); return; }
        detachInline();
        dismissCurrentDialog();
        android.app.Dialog created = new PhysicalRemote.KeyDialog(activity, android.R.style.Theme_Material_NoActionBar);
        dialog = created;
        created.setOnDismissListener(d -> {
            if (dialog != created) return;
            dialog = null;
            resetReader();
        });
        following = activity.current() != null && activity.current().id.equals(track.id);
        changeTrack(track);
        created.show();
        if (created.getWindow() != null) created.getWindow().setLayout(-1,-1);
    }

    private void changeTrack(MusicLibrary.Track track) {
        setClockRunning(false);
        int token = ++revision;
        if (lookup != null) lookup.cancel();
        opened = track; document = null; saved = false; searching = false; active = -1;
        shownLyric = "";
        activity.refreshLocalMediaChoices();
        source = ""; message = UiStrings.t("正在读取歌词…");
        loading = true;
        if (inline != null) renderLines(); else relayout();
        MetadataRepository repo = MetadataRepository.get(activity);
        MetadataRepository.TrackResult cached = repo.cachedTrack(track);
        if (cached.lyrics != null) displayResult(cached, "");
        lookup = repo.lookupTrack(track, false, true, false, result -> {
            if (revision == token && open()) {
                loading = false;
                displayResult(result, "");
            }
        });
    }

    void relayout() {
        if (dialog == null || opened == null)
            return;
        PlayerUi ui = palette = activity.signalPalette();
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setStatusBarColor(ui.bg);
            w.setNavigationBarColor(ui.bg);
            w.getDecorView().setSystemUiVisibility(ui.lightTheme
                            ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                            : 0);
        }
        android.widget.FrameLayout scene = new android.widget.FrameLayout(activity);
        scene.setBackgroundColor(ui.bg);
        android.widget.ImageView wash = activity.artwork(opened, true);
        wash.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            wash.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(
                    ui.dp(35), ui.dp(35), android.graphics.Shader.TileMode.CLAMP));
            wash.setAlpha(ui.lightTheme ? .18f : .29f);
        } else
            wash.setAlpha(.07f);
        scene.addView(wash, new android.widget.FrameLayout.LayoutParams(-1, -1));
        View veil = new View(activity);
        int base = ui.bg & 0x00ffffff;
        veil.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {0x17000000 | base, 0x60000000 | base, 0xdc000000 | base}));
        scene.addView(veil, new android.widget.FrameLayout.LayoutParams(-1, -1));
        LinearLayout page = ui.stack();
        if (android.os.Build.VERSION.SDK_INT >= 35)
            page.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        LinearLayout head = ui.row();
        head.setPadding(ui.dp(7), 0, ui.dp(8), 0);
        head.addView(ui.iconButton("down", UiStrings.t("收起歌词"), () -> dialog.dismiss()), ui.size(47, 46));
        head.addView(ui.label(UiStrings.t("歌词"), 17, ui.ink, true), ui.weight());
        PlayerUi.Icon heart = ui.icon("heart", ui.muted);
        Runnable updateHeart = () -> {
            boolean favorite = activity.library().isFavorite(opened.id);
            heart.change(favorite ? "heartFill" : "heart", favorite ? 0xffea9e95 : ui.copy);
            heart.setContentDescription(favorite ? UiStrings.t("取消喜欢") : UiStrings.t("喜欢这首歌"));
        };
        ui.click(heart, null, () -> {
            activity.library().toggleFavorite(opened.id);
            updateHeart.run();
        });
        updateHeart.run();
        head.addView(heart, ui.size(43, 46));
        TextView change = ui.label(UiStrings.t("换歌词"), 14, ui.accent, true);
        change.setGravity(Gravity.CENTER);
        change.setPaddingRelative(ui.dp(6), 0, ui.dp(6), 0);
        change.setMinWidth(ui.dp(48));
        ui.click(change, UiStrings.t("选择歌词"), this::choose);
        head.addView(change, ui.size(-2, 48));
        head.addView(ui.iconButton("more", UiStrings.t("歌词选项"), this::options), ui.size(48, 48));
        page.addView(head, ui.size(-1, 52));
        boolean wide = activity.wide();
        LinearLayout stage = wide ? ui.row() : ui.stack();
        stage.setPadding(ui.dp(23), ui.dp(4), ui.dp(23), 0);
        stage.setGravity(wide ? Gravity.CENTER_VERTICAL : Gravity.TOP);
        LinearLayout artist = wide ? ui.stack() : ui.row();
        int size = wide ? Math.max(70, Math.min(151, activity.availableWindowDp().getHeight() - 235))
                        : 58;
        artist.addView(activity.artwork(opened, false), ui.size(size, size));
        ui.gap(artist, 14);
        LinearLayout text = ui.stack();
        TextView title = ui.label(opened.title, wide ? 22 : 18, ui.ink, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.addView(title);
        ui.gap(text, 5);
        text.addView(ui.oneLine(opened.displayArtist(), 13, ui.muted, false));
        artist.addView(text, wide ? ui.size(-1, -2) : ui.weight());
        stage.addView(artist,
                wide ? ui.size(Math.min(240, activity.availableWindowDp().getWidth() / 3), -2)
                     : ui.size(-1, -2));
        ui.gap(stage, wide ? 36 : 20);
        android.widget.FrameLayout reader = new android.widget.FrameLayout(activity);
        rows = new ListView(activity);
        ui.focusList(rows);
        rows.setDivider(null);
        rows.setVerticalScrollBarEnabled(false);
        rows.setVerticalFadingEdgeEnabled(true);
        rows.setFadingEdgeLength(ui.dp(20));
        if (follow != null) follow.reset();
        follow = new LyricsFollow(rows);
        reader.addView(rows, new android.widget.FrameLayout.LayoutParams(-1, -1));
        empty = ui.label("", 15, ui.muted, false);
        empty.setGravity(Gravity.CENTER);
        empty.setPaddingRelative(ui.dp(16), 0, ui.dp(16), 0);
        empty.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        reader.addView(empty, new android.widget.FrameLayout.LayoutParams(-1, -1));
        stage.addView(reader, wide ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, 0, 1));
        page.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        timeline = new android.widget.SeekBar(activity);
        timeline.setMax(1000);
        ui.focusControl(timeline);
        timeline.setContentDescription(UiStrings.t("歌词播放进度"));
        timeline.setPadding(ui.dp(23), 0, ui.dp(23), 0);
        timeline.setProgressTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        timeline.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(ui.line));
        timeline.setThumbTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        timeline.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onStartTrackingTouch(android.widget.SeekBar bar) {
                dragging = true;
            }
            @Override
            public void onProgressChanged(android.widget.SeekBar bar, int value, boolean user) {
                if (user && clock != null && opened != null) {
                    long at = playingDuration() * value / 1000;
                    clock.setText(MainActivity.time(at));
                    if (!dragging && bar.isFocused() && !bar.isInTouchMode()) {
                        activity.seekLyric(opened, at);
                        follow.resume();
                    }
                }
            }
            @Override
            public void onStopTrackingTouch(android.widget.SeekBar bar) {
                if (opened != null)
                    activity.seekLyric(opened, playingDuration() * bar.getProgress() / 1000);
                dragging = false;
                follow.resume();
            }
        });
        page.addView(timeline, ui.size(-1, 31));
        LinearLayout foot = ui.row();
        foot.setPadding(ui.dp(21), 0, ui.dp(13), 0);
        note = ui.label("", 12, ui.muted, false);
        note.setMaxLines(2);
        foot.addView(note, ui.weight());
        clock = ui.oneLine("", 12, ui.muted, false);
        foot.addView(clock);
        ui.gap(foot, 9);
        foot.addView(ui.iconButton("prev", UiStrings.t("上一首"), () -> activity.stepLocal(false)), ui.size(42, 46));
        transport = ui.icon("play", ui.accent);
        ui.click(transport, UiStrings.t("播放或暂停"), () -> {
            MusicLibrary.Track now = activity.current();
            if (now == null || !now.id.equals(opened.id)) {
                following = true;
                activity.playAlbumFrom(opened);
            } else
                activity.toggleLocal();
        });
        foot.addView(transport, ui.size(46, 46));
        foot.addView(ui.iconButton("next", UiStrings.t("下一首"), () -> activity.stepLocal(true)), ui.size(42, 46));
        page.addView(foot, ui.size(-1, 54));
        scene.addView(page, new android.widget.FrameLayout.LayoutParams(-1, -1));
        dialog.setContentView(scene);
        renderLines();
    }

    private void options() {
        if (opened == null)
            return;
        PlayerSheet pane = new PlayerSheet(activity, UiStrings.t("歌词选项"));
        MusicLibrary.Track track = opened;
        if (document == null && !searching && !busy) pane.option(UiStrings.t("重试"), "", false, this::search);
        pane.option(UiStrings.t("导入本机歌词"), "", false, () -> pick(track));
        pane.option(UiStrings.t("AI 歌词翻译与音译"), aiMenuSummary(track), false, () -> aiMenu(track));
        pane.option(UiStrings.t("显示样式与双语切分"), styleSummary(), false, () -> displayStyleSheet(track));
        pane.option("读音与繁简 (离线)",LyricReading.LABELS[LyricReading.mode(activity,track.id)],false,()->reading(track));
        pane.option(UiStrings.t("歌词字号与时间偏移"), "", false, () -> adjust(track));
        pane.option(UiStrings.t("封面与歌词"), "", false, () -> CoverLyricsModal.show(activity, track));
        pane.option(UiStrings.t("桌面、状态栏与通知歌词"), UiStrings.t("悬浮歌词、状态栏单行歌词与控件设置"), false, this::surfaces);
        pane.present();
    }

    void showGlobalSettings() {
        surfaces();
    }

    private String styleSummary() {
        boolean single = LyricTuning.displayMode(activity) == LyricTuning.MODE_SINGLE_LINE;
        boolean bi = LyricTuning.bilingualSplit(activity);
        return (single ? UiStrings.t("单行焦点") : UiStrings.t("多行瀑布流"))
                + (bi ? UiStrings.t(" · 双语分离") : UiStrings.t(" · 整行合并"));
    }

    private String aiMenuSummary(MusicLibrary.Track track) {
        AiLyricsService.Task t = AiLyricsService.Task.fromTag(LyricTuning.aiTask(activity, track == null ? "" : track.id));
        return t == AiLyricsService.Task.NONE ? UiStrings.t("翻译 / 音译 / 假名 / 繁体") : UiStrings.t(t.label);
    }

    private void displayStyleSheet(MusicLibrary.Track track) {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("歌词排版样式"));
        int mode = LyricTuning.displayMode(activity);
        boolean bi = LyricTuning.bilingualSplit(activity);
        sheet.choice(UiStrings.t("多行瀑布流（推荐）"), UiStrings.t("上下滚动展示全部上下文歌词"),
                mode == LyricTuning.MODE_WATERFALL, () -> {
                    LyricTuning.setDisplayMode(activity, LyricTuning.MODE_WATERFALL);
                    renderLines();
                });
        sheet.choice(UiStrings.t("单行高对比焦点"), UiStrings.t("突出高亮当前句，淡化上下邻句"),
                mode == LyricTuning.MODE_SINGLE_LINE, () -> {
                    LyricTuning.setDisplayMode(activity, LyricTuning.MODE_SINGLE_LINE);
                    renderLines();
                });
        sheet.option(UiStrings.t("双语歌词自动拆行"), bi ? UiStrings.t("已开启 · 按「// / 换行」分离主副句") : UiStrings.t("已关闭 · 保持单段显示"),
                bi, () -> {
                    LyricTuning.setBilingualSplit(activity, !bi);
                    renderLines();
                });
        if (track != null) {
            sheet.option(UiStrings.t("调整字号与本曲时间偏移"), UiStrings.f("字号 %1$s%%", LyricTuning.scale(activity)),
                    false, () -> adjust(track));
        }
        sheet.present();
    }

    void aiMenu(MusicLibrary.Track track) {
        if (track == null) return;
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("AI 歌词翻译与音译"));
        String activeTag = LyricTuning.aiTask(activity, track.id);
        for (AiLyricsService.Task task : AiLyricsService.Task.values()) {
            boolean active = task.tag.equals(activeTag);
            String desc = switch (task) {
                case NONE -> UiStrings.t("仅显示原始歌词或本地双语");
                case TRANSLATE -> UiStrings.t("由 AI 逐行翻译成中文，自动按行号对齐缓存");
                case TRANSLITERATE -> UiStrings.t("转为拼音 / 罗马字 (Hepburn) / 拉丁字母");
                case FURIGANA -> UiStrings.t("为日语汉字行内标注平假名读音");
                case TRAD_CHINESE -> UiStrings.t("按词义高精度转换为繁体中文");
            };
            sheet.choice(UiStrings.t(task.label), desc, active, () -> {
                LyricTuning.setAiTask(activity, track.id, task.tag);
                if (task == AiLyricsService.Task.NONE) {
                    aiLines = java.util.Collections.emptyMap();
                    aiTaskTag = "none";
                    renderLines();
                    reloadSurface(track.id);
                    return;
                }
                triggerAiLyrics(track, task);
            });
        }
        sheet.option(UiStrings.t("配置 AI 接入服务"), UiStrings.t("填写 HTTPS Chat Completions 地址与密钥"), false,
                () -> TagOrganizer.configureGlobal(activity));
        sheet.present();
    }

    private void triggerAiLyrics(MusicLibrary.Track track, AiLyricsService.Task task) {
        if (document == null || document.lines.isEmpty()) {
            activity.toast(UiStrings.t("当前歌曲暂无歌词，无法执行 AI 处理"));
            return;
        }
        if (aiJob != null) aiJob.cancel(true);
        long rev = ++aiRevision;
        java.util.ArrayList<String> lines = new java.util.ArrayList<>(document.lines.size());
        for (LocalLyrics.Line l : document.lines) lines.add(l.text);
        aiTaskTag = task.tag;
        activity.toast(UiStrings.f("正在执行：%1$s…", UiStrings.t(task.label)));
        aiJob = disk.submit(() -> {
            try {
                java.util.Map<String, String> mapped = AiLyricsService.generate(activity, track.id, lines, task, "zh");
                main.post(() -> {
                    if (rev != aiRevision || activity.closed()) return;
                    aiLines = mapped;
                    renderLines();
                    reloadSurface(track.id);
                    activity.toast(UiStrings.f("%1$s完成（已缓存）", UiStrings.t(task.label)));
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (rev != aiRevision || activity.closed()) return;
                    activity.toast(UiStrings.f("AI 歌词失败：%1$s", String.valueOf(e.getMessage())));
                });
            }
        });
    }

    void reading(MusicLibrary.Track track) {
        activity.dialog().setTitle("保留原文 · 离线标注（读音仅供参考）")
                .setSingleChoiceItems(LyricReading.LABELS,LyricReading.mode(activity,track.id),(d,i)->{
                    d.dismiss();LyricReading.set(activity,track.id,i);
                    if (opened!=null && track.id.equals(opened.id)) renderLines();
                }).setNegativeButton("取消",null).show();
    }

    private void prepareReading(LocalLyrics value) {
        int mode=LyricReading.mode(activity,opened.id);
        if(convertedDocument==value && readingMode==mode)return;
        if(conversion!=null)conversion.cancel(true);
        long revision=++conversionRevision;
        readings=java.util.Collections.emptyMap();
        convertedDocument=value;readingMode=mode;
        if(value==null || mode==0)return;
        String song=opened.id;
        conversion=disk.submit(()->{
            try {
                var mapped=LyricReading.convert(value,mode);
                main.post(()->{
                    if(revision!=conversionRevision||activity.closed())return;
                    readings=mapped;
                    if(open())renderLines();
                });
            } catch(InterruptedException ignored){Thread.currentThread().interrupt();}
            catch(Exception | LinkageError error){
                main.post(()->{
                    if(revision!=conversionRevision || activity.closed())return;
                    LyricReading.set(activity,song,0);
                    activity.toast("无法标注，已保留原文 · "+error.getMessage());
                    if(open())renderLines();
                });
            }
        });
    }

    void adjust(MusicLibrary.Track track) {
        LyricTuning.show(activity, track.id, () -> {
            if (open() && opened != null) renderLines();
            if (activity.outputService() != null) activity.outputService().refreshLyricStyle();
        });
    }

    void choose() {
        MusicLibrary.Track track = opened;
        if (track != null && open()) activity.chooseLocalLyrics(track,
                () -> open() && opened == track, () -> {
                    if (inline != null) reloadSurface(track.id); else choiceChanged(track.id);
                });
    }

    void choiceChanged(String trackId) {
        reloadSurface(trackId);
        if (open() && opened != null && opened.id.equals(trackId)) changeTrack(opened);
    }

    void refreshInlineChoice(String trackId) {
        if (inline != null && opened != null && opened.id.equals(trackId)) changeTrack(opened);
    }

    private void surfaces() {
        SharedPreferences prefs = PlaybackLyrics.preferences(activity);
        PlayerSheet pane = new PlayerSheet(activity, UiStrings.t("歌词、桌面歌词与状态栏设置"));
        String mode = prefs.getString(PlaybackLyrics.MODE, PlaybackLyrics.OFF);
        boolean overlayAllowed = Settings.canDrawOverlays(activity);
        boolean notify = prefs.getBoolean(PlaybackLyrics.NOTIFICATION, false);
        boolean canNotify = PlaybackLyrics.canNotify(activity);
        boolean media = prefs.getBoolean(PlaybackLyrics.MEDIA_CARD, false);

        pane.option(UiStrings.t("歌词排版与双语样式"), styleSummary(), false, () -> displayStyleSheet(opened));
        pane.option(UiStrings.t("全局歌词字号与同步"), UiStrings.f("当前字号 %1$s%%", LyricTuning.scale(activity)), false,
                () -> {
                    MusicLibrary.Track t = opened != null ? opened : activity.current();
                    if (t != null) adjust(t);
                    else adjustFontOnly();
                });
        pane.option(UiStrings.t("关闭桌面/贴顶歌词"), UiStrings.t("仅在应用内播放页显示歌词"), PlaybackLyrics.OFF.equals(mode),
                () -> { prefs.edit().putString(PlaybackLyrics.MODE, PlaybackLyrics.OFF).apply(); pane.dismiss(); surfaces(); });
        pane.option(UiStrings.t("桌面悬浮歌词"), overlayAllowed ? UiStrings.t("全屏跨应用悬浮，支持自由拖动与一键隐藏") : UiStrings.t("需允许「显示在其他应用上方」悬浮权限"),
                overlayAllowed && PlaybackLyrics.FLOAT.equals(mode), () -> selectOverlay(prefs, PlaybackLyrics.FLOAT));
        pane.option(UiStrings.t("状态栏贴顶歌词"), overlayAllowed ? UiStrings.t("单行贴合顶部状态栏，自动避让挖孔与时钟")
                : UiStrings.t("需允许「显示在其他应用上方」权限"),
                overlayAllowed && PlaybackLyrics.TOP.equals(mode), () -> selectOverlay(prefs, PlaybackLyrics.TOP));
        pane.option(notify ? UiStrings.t("通知栏歌词与状态栏独立控件：已开启") : UiStrings.t("开启通知栏歌词与状态栏控件"),
                UiStrings.t("在系统状态栏/下拉通知展示同步歌词、封面及切歌控件"), notify && canNotify,
                () -> selectNotification(prefs, notify, canNotify));
        pane.option(UiStrings.t("系统媒体卡片同步歌词副行"), media ? UiStrings.t("已开启 · 状态栏媒体卡片显示当前歌词句")
                        : UiStrings.t("在状态栏音乐控件的副标题行显示实时歌词"),
                media, () -> { prefs.edit().putBoolean(PlaybackLyrics.MEDIA_CARD, !media).apply(); pane.dismiss(); surfaces(); });
        if (notify && !canNotify) pane.option(UiStrings.t("授权通知显示权限"), UiStrings.t("点击跳转到系统通知授权页"), false,
                () -> selectNotification(prefs, false, false));
        pane.present();
    }

    private void adjustFontOnly() {
        PlayerUi ui = activity.ui();
        LinearLayout body = ui.stack();
        TextView font = ui.label("", 16, ui.ink, true);
        body.addView(font);
        android.widget.SeekBar scale = new android.widget.SeekBar(activity);
        scale.setMax(20);
        scale.setProgress((LyricTuning.scale(activity) - 70) / 5);
        font.setText(UiStrings.t("全部歌词字号") + " · " + LyricTuning.scale(activity) + "%");
        scale.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar b, int n, boolean u) {
                int pct = 70 + 5 * n;
                font.setText(UiStrings.t("全部歌词字号") + " · " + pct + "%");
                font.setTextSize(16 * pct / 100f);
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar b) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar b) {}
        });
        body.addView(scale, ui.size(-1, 48));
        activity.dialog().setTitle(UiStrings.t("全局歌词字号")).setView(body)
                .setNegativeButton(UiStrings.t("取消"), null)
                .setPositiveButton(UiStrings.t("保存"), (d, w) -> {
                    LyricTuning.setScale(activity, 70 + 5 * scale.getProgress());
                    if (activity.outputService() != null) activity.outputService().refreshLyricStyle();
                }).show();
    }

    private void selectOverlay(SharedPreferences prefs, String mode) {
        if (!Settings.canDrawOverlays(activity)) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.fromParts("package", activity.getPackageName(), null)));
            } catch (android.content.ActivityNotFoundException ignored) {
                activity.toast(UiStrings.t("此设备无法打开悬浮窗授权设置"));
                return;
            }
        }
        prefs.edit().putString(PlaybackLyrics.MODE, mode).apply();
    }

    private void selectNotification(SharedPreferences prefs, boolean enabled, boolean allowed) {
        prefs.edit().putBoolean(PlaybackLyrics.NOTIFICATION, !enabled).apply();
        if (enabled || allowed) return;
        if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            boolean alreadyAsked = prefs.getBoolean("notificationPermissionAsked", false);
            if (!alreadyAsked || activity.shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS)) {
                prefs.edit().putBoolean("notificationPermissionAsked", true).apply();
                activity.requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 152);
                return;
            }
        }
        Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
        if (activity.getSystemService(android.app.NotificationManager.class)
                .getNotificationChannel(PlaybackLyrics.CHANNEL) != null
                && activity.getSystemService(android.app.NotificationManager.class).areNotificationsEnabled()) {
            settings = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())
                    .putExtra(Settings.EXTRA_CHANNEL_ID, PlaybackLyrics.CHANNEL);
        }
        try { activity.startActivity(settings); }
        catch (android.content.ActivityNotFoundException ignored) { activity.toast(UiStrings.t("请在系统设置允许通知")); }
    }

    private void reloadSurface(String trackId) {
        PlaybackService service = activity.outputService();
        if (service != null) service.reloadPlaybackLyrics(trackId);
    }

    private void search() {
        if (opened == null || searching || busy)
            return;
        int token = ++revision;
        if (lookup != null)
            lookup.cancel();
        searching = true;
        loading = false;
        message = UiStrings.t("正在查找歌词…");
        renderLines();
        lookup = MetadataRepository.get(activity).lookupTrack(opened, false, true, true, result -> {
            if (!open() || token != revision)
                return;
            searching = false;
            reloadSurface(opened.id);
            if (saved) {
                message = UiStrings.t("优先显示已绑定的本地歌词");
                renderLines();
            } else
                displayResult(result, "");
        });
    }

    private void displayResult(MetadataRepository.TrackResult result, String failure) {
        String nextMessage = safeStatus(result.message, failure);
        if (!shownLyric.isEmpty() && shownLyric.equals(result.lyricFingerprint) && source.equals(result.lyricsSource)) {
            message = nextMessage;
            return;
        }
        document = result.lyrics;
        shownLyric = result.lyricFingerprint;
        source = result.lyricsSource;
        saved = MetadataLocalLyrics.BOUND.equals(source);
        active = -1;
        message = nextMessage;
        renderLines();
    }

    private static String safeStatus(String status, String failure) {
        if (failure.isEmpty()) {
            if (status.isEmpty() || status.equals(UiStrings.t("未找到与这首曲目匹配的歌词"))
                    || status.equals(UiStrings.t("此版本被标记为纯器乐"))
                    || status.equals(UiStrings.t("缺少可靠的曲名、艺人或时长，无法确认联网歌词"))) return status;
        }
        return UiStrings.t("暂时无法读取歌词，请稍后重试。");
    }

    void enriched(MetadataRepository.TrackResult result) {
        if (!open() || opened == null || !opened.id.equals(result.trackId) || saved || busy || searching
                || result.lyrics == null) return;
        MetadataRepository.TrackResult current = MetadataRepository.get(activity).cachedTrack(opened);
        if (current.manualLyric && (!current.lyricFingerprint.equals(result.lyricFingerprint)
                || !current.lyricsSource.equals(result.lyricsSource))) return;
        if (document != null && document.timed && !result.lyrics.timed && !result.manualLyric) return;
        displayResult(result, "");
    }

    void pick(MusicLibrary.Track track) {
        if (busy) return;
        pending = track;
        Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        activity.startActivityForResult(open, PICK);
    }

    void result(Uri uri) {
        MusicLibrary.Track track = pending; pending = null;
        if (track == null || uri == null || !open() || opened == null || !opened.id.equals(track.id)) return;
        busy = true;
        disk.execute(() -> {
            try {
                byte[] contents;
                try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
                    contents = read(input);
                }
                LocalLyrics parsed = decode(contents);
                if (!parsed.hasBody()) throw new IOException(UiStrings.t("文件中没有可显示的歌词。"));
                AtomicFile file = storage(track);
                FileOutputStream out = file.startWrite();
                try { out.write(contents); file.finishWrite(out); }
                catch (IOException error) { file.failWrite(out); throw error; }
                activity.runOnUiThread(() -> {
                    busy = false;
                    if (activity.closed()) return;
                    MetadataRepository.get(activity).changeLyrics(track, null, error -> {
                        if (activity.closed()) return;
                        if (!error.isEmpty()) { activity.toast(error); return; }
                        reloadSurface(track.id);
                        if (opened != null && track.id.equals(opened.id)) publish(parsed, "");
                        activity.toast(UiStrings.f("歌词已绑定到《%1$s》", track.title));
                    });
                });
            } catch (Exception failure) {
                activity.runOnUiThread(() -> {
                    busy = false;
                    if (!activity.closed()) activity.toast(UiStrings.f("导入歌词失败 · %1$s", MainActivity.message(failure)));
                });
            }
        });
    }

    private void delete(MusicLibrary.Track track) {
        busy = true;
        disk.execute(() -> {
            String problem = "";
            try { storage(track).delete(); }
            catch (IOException failure) { problem = MainActivity.message(failure); }
            String error = problem;
            activity.runOnUiThread(() -> {
                busy = false;
                if (activity.closed()) return;
                if (error.isEmpty()) {
                    reloadSurface(track.id);
                    if (opened != null && track.id.equals(opened.id)) changeTrack(track);
                    activity.toast(UiStrings.t("已解除歌词绑定"));
                } else activity.toast(UiStrings.f("解除绑定失败 · %1$s", error));
            });
        });
    }

    private AtomicFile storage(MusicLibrary.Track track) throws IOException {
        File dir = new File(activity.getFilesDir(), "local-lyrics");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException(UiStrings.t("无法创建本地歌词目录。"));
        return MetadataLocalLyrics.boundFile(activity, track);
    }

    private static byte[] read(InputStream input) throws IOException {
        if (input == null) throw new IOException(UiStrings.t("无法打开歌词文件。"));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) {
            if (output.size() + count > MAX_BYTES) throw new IOException(UiStrings.t("歌词文件请小于 1 MB。"));
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static LocalLyrics decode(byte[] text) throws IOException {
        try {
            String decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(text)).toString();
            if (decoded.indexOf(0) >= 0) throw new IOException(UiStrings.t("请选择 UTF-8 的 LRC 或纯文本歌词。"));
            return LocalLyrics.parse(decoded);
        } catch (CharacterCodingException malformed) { throw new IOException(UiStrings.t("请选择 UTF-8 编码的本地歌词。"), malformed); }
    }

    private void publish(LocalLyrics value, String failure) {
        if (!open() || rows == null) return;
        revision++; if (lookup != null) lookup.cancel();
        saved = value != null && !value.lines.isEmpty(); searching = false;
        if (!saved) { displayResult(MetadataRepository.get(activity).cachedTrack(opened), failure); return; }
        document = value; shownLyric = ""; source = UiStrings.t("本地歌词"); message = failure; active = -1; renderLines();
    }

    private void renderLines() {
        if (rows == null || opened == null || !open())
            return;
        PlayerUi ui = palette;
        LocalLyrics value = document;
        prepareReading(value);
        prepareAiLines(value);
        boolean present = value != null && !value.lines.isEmpty();
        active = -1;
        activeWord = null;
        follow.reset();
        rows.setVisibility(present ? View.VISIBLE : View.GONE);
        empty.setVisibility(present ? View.GONE : View.VISIBLE);
        empty.setText(present ? "" : searching ? UiStrings.t("正在查找歌词…")
                : message.isEmpty() ? UiStrings.t("暂无歌词") : message);
        if (retry != null) retry.setVisibility(present || searching || loading ? View.GONE : View.VISIBLE);
        boolean plainText = present && !value.timed;
        note.setText(plainText ? UiStrings.t("歌词没有时间标签，无法同步") : "");
        if (inline != null) note.setVisibility(plainText ? View.VISIBLE : View.GONE);
        boolean embedded = inline != null;
        rows.setAdapter(new BaseAdapter() {
            @Override public boolean areAllItemsEnabled() { return value != null && value.timed; }
            @Override public boolean isEnabled(int index) { return value != null && value.timed; }
            @Override
            public int getCount() {
                return value == null ? 0 : value.lines.size();
            }
            @Override
            public LocalLyrics.Line getItem(int index) {
                return index < 0 || index >= getCount() ? null : value.lines.get(index);
            }
            @Override
            public long getItemId(int index) {
                return index;
            }
            @Override
            public View getView(int index, View recycled, ViewGroup parent) {
                TextView line = (TextView) recycled;
                if (line == null) {
                    line = ui.label("", 20, ui.copy, false);
                    line.setPadding(ui.dp(2), ui.dp(10), ui.dp(4), ui.dp(10));
                }
                LocalLyrics.Line item = getItem(index);
                if (item != null) styleLine(line, item, index, ui, embedded, value == document);
                else {
                    line.setText("");
                    line.setContentDescription(null);
                    line.setSelected(false);
                }
                return line;
            }
        });
        rows.setOnItemClickListener(present && value.timed ? (parent, row, index, id) -> {
            activity.seekLyric(opened, LyricTuning.seek(value.lines.get(index).timeMs, LyricTuning.offset(activity,opened.id)));
            follow.resume();
        } : null);
        activity.syncLyrics();
    }

    private long playingDuration() {
        return opened.durationMs>0 ? opened.durationMs : activity.playbackDuration(activity.playback());
    }

    void sync(MusicLibrary.Track playing, long positionMs) {
        if (opened == null || !open() || rows == null)
            return;
        boolean relevant = playing != null && opened.id.equals(playing.id);
        if (following && playing != null && !relevant) {
            changeTrack(playing);
            return;
        }
        boolean playingNow = relevant && activity.playing();
        if (transport != null) transport.change(playingNow ? "pause" : "play", palette.accent);
        long duration = relevant && timeline != null ? playingDuration() : 0;
        if (timeline != null) timeline.setEnabled(duration > 0);
        if (timeline != null && !dragging) {
            clock.setText(relevant ? MainActivity.time(positionMs) : "");
            timeline.setProgress(duration > 0 ? (int) (1000 * positionMs / duration) : 0);
        }
        setClockRunning(playingNow && document != null && document.timed);
        highlight(relevant ? positionMs : -1);
    }

    private void setClockRunning(boolean running) {
        if (running == clockRunning) return;
        clockRunning = running;
        if (running) main.postDelayed(lyricClock, 60);
        else main.removeCallbacks(lyricClock);
    }

    private void tickLyrics() {
        if (!clockRunning || !open()) return;
        highlight(activity.lyricPosition());
        main.postDelayed(lyricClock, 60);
    }

    private void highlight(long positionMs) {
        if (document == null || !document.timed || rows.getAdapter() == null) return;
        positionMs = LyricTuning.display(positionMs, LyricTuning.offset(activity,opened.id));
        int index = document.active(positionMs);
        LocalLyrics.Word word = index < 0 ? null : document.lines.get(index).wordAt(positionMs);
        int previous = active;
        boolean changedWord = word != activeWord;
        active = index;
        activeWord = word;
        if (previous != index) restyle(previous);
        if (previous != index || changedWord) restyle(index);
        follow.update(index);
    }

    private void restyle(int index) {
        if (document == null || index < 0 || index >= document.lines.size()
                || index < rows.getFirstVisiblePosition() || index > rows.getLastVisiblePosition()) return;
        View visible = rows.getChildAt(index - rows.getFirstVisiblePosition());
        if (visible instanceof TextView line) styleLine(line, document.lines.get(index), index, palette, inline != null, true);
    }

    private void prepareAiLines(LocalLyrics value) {
        if (opened == null || value == null) {
            aiLines = java.util.Collections.emptyMap();
            return;
        }
        String tag = LyricTuning.aiTask(activity, opened.id);
        AiLyricsService.Task task = AiLyricsService.Task.fromTag(tag);
        if (task == AiLyricsService.Task.NONE) {
            aiTaskTag = "none";
            aiLines = java.util.Collections.emptyMap();
            return;
        }
        java.util.Map<String, String> hit = AiLyricsService.cached(activity, opened.id, task, "zh");
        if (!hit.isEmpty()) {
            aiTaskTag = tag;
            aiLines = hit;
        } else {
            aiTaskTag = "none";
            aiLines = java.util.Collections.emptyMap();
        }
    }

    private void styleLine(TextView row, LocalLyrics.Line line, int index, PlayerUi ui, boolean embedded, boolean live) {
        boolean highlight = live && index == active;
        boolean singleMode = LyricTuning.displayMode(activity) == LyricTuning.MODE_SINGLE_LINE;
        String aiTranslated = aiLines.get(line.text == null ? "" : line.text.trim());
        String offlineReading = readings.get(line.text);
        if (aiTranslated != null && !aiTranslated.isEmpty() && !aiTranslated.equals(line.text.trim())) {
            String primary = LyricTuning.bilingualSplit(activity)
                    ? AiLyricsService.splitBilingualLine(line.text).first : line.text;
            row.setText(primary + "\n" + aiTranslated);
        } else if (LyricTuning.bilingualSplit(activity)) {
            android.util.Pair<String, String> split = AiLyricsService.splitBilingualLine(line.text);
            if (!split.second.isEmpty()) {
                row.setText(split.first + "\n" + split.second);
            } else {
                LyricsFollow.text(row, line, highlight ? activeWord : null, ui.accent);
                LyricReading.append(row, line.text, offlineReading);
            }
        } else {
            LyricsFollow.text(row, line, highlight ? activeWord : null, ui.accent);
            LyricReading.append(row, line.text, offlineReading);
        }
        row.setTextSize(LyricTuning.size(activity, embedded
                ? ui.textSp(highlight ? (singleMode ? 25 : 22) : (singleMode ? 14 : 17))
                : highlight ? (singleMode ? 27 : 25) : (singleMode ? 15 : 20)));
        row.setTextColor(highlight ? (line.words.isEmpty() ? ui.accent : ui.ink) : ui.copy);
        row.setAlpha(singleMode && live && active >= 0 ? (highlight ? 1f : Math.abs(index - active) <= 1 ? 0.35f : 0.14f) : 1f);
        row.setTypeface(highlight ? ACTIVE_LINE_FONT : Typeface.DEFAULT);
        row.setSelected(highlight);
        row.setContentDescription(highlight ? UiStrings.f("当前歌词 · %1$s", line.text) : null);
    }
}
