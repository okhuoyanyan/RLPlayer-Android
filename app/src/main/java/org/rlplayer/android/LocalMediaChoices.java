package org.rlplayer.android;

import android.net.Uri;
import android.widget.ImageView;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class LocalMediaChoices {
    private final MainActivity host;
    private final MetadataRepository repository;
    private PlayerSheet active;
    private PlayerSheet lyricPreview;
    private MetadataRepository.Request loading;
    private BooleanSupplier valid;
    private Consumer<Uri> coverFile;

    LocalMediaChoices(MainActivity host) {
        this.host = host;
        repository = MetadataRepository.get(host);
    }

    void close() {
        coverFile = null;
        if (loading != null) { loading.cancel(); loading = null; }
        if (lyricPreview != null) { lyricPreview.dismiss(); lyricPreview = null; }
        if (active != null) { active.dismiss(); active = null; }
    }

    void refresh() {
        if (active != null && !valid.getAsBoolean()) close();
    }

    void showCover(MusicLibrary.Track track, boolean album, BooleanSupplier context, Runnable changed) {
        show(track, true, album, context, changed);
    }

    void coverFilePicked(Uri uri) {
        Consumer<Uri> pending = coverFile;
        coverFile = null;
        if (pending != null && uri != null) pending.accept(uri);
    }

    void show(MusicLibrary.Track track, boolean cover, BooleanSupplier context, Runnable changed) {
        show(track, cover, false, context, changed);
    }

    private void show(MusicLibrary.Track track, boolean cover, boolean album,
                      BooleanSupplier context, Runnable changed) {
        close();
        valid = context;
        String title = cover ? (album ? "更换专辑封面" : "更换本曲封面") : "选择歌词";
        PlayerSheet pane = new PlayerSheet(host, UiStrings.t(title));
        active = pane;
        pane.onDismiss(() -> {
            if (active != pane) return;
            coverFile = null;
            if (lyricPreview != null) { lyricPreview.dismiss(); lyricPreview = null; }
            active = null;
            if (loading != null) { loading.cancel(); loading = null; }
        });
        if (cover) coverActions(pane, track, album, false, changed);
        else host.section(pane.body, track.title, null, null);
        host.hint(pane.body, cover ? UiStrings.t("正在查找封面…") : UiStrings.t("正在查找歌词…"));
        pane.present();
        java.util.Map<String, Integer> labels = new java.util.LinkedHashMap<>();
        java.util.function.BiConsumer<MetadataRepository.MediaChoices, Boolean> display = (options, finished) -> {
            if (!live(pane) || !pane.body.isEnabled()) return;
            if (finished) loading = null;
            pane.updateBody(() -> {
                pane.body.removeAllViews();
                if (cover) coverActions(pane, track, album, options.selected().isEmpty(), changed);
                else {
                    host.section(pane.body, track.title, null, null);
                    pane.keepOpenOption(UiStrings.t("自动"), "", options.selected().isEmpty(),
                            () -> choose(pane, track, false, false, null, null, changed));
                }
                java.util.List<MetadataRepository.MediaChoice> ordered = new java.util.ArrayList<>(options.items());
                for (MetadataRepository.MediaChoice option : ordered)
                    labels.computeIfAbsent(option.id(), unused -> labels.size() + 1);
                ordered.sort(java.util.Comparator.comparingInt(option -> labels.get(option.id())));
                for (MetadataRepository.MediaChoice option : ordered) {
                    String label = cover ? UiStrings.f("封面 %1$d", labels.get(option.id())) : UiStrings.f("歌词 %1$d", labels.get(option.id()));
                    boolean selected = option.id().equals(options.selected());
                    if (cover && option.image() != null) {
                        ImageView image = new ImageView(host);
                        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        image.setContentDescription(UiStrings.f("%1$s预览", label));
                        pane.body.addView(image, host.ui().size(-1, 110));
                        host.loadImage(image, option.image());
                    }
                    LocalLyrics document = cover ? null : LocalLyrics.parse(option.lyrics());
                    String detail = document == null ? "" : lyricSummary(document) + "\n" + excerpt(document, 2);
                    pane.keepOpenOption(label, detail, selected, cover
                            ? () -> choose(pane, track, true, album, option, null, changed)
                            : () -> previewLyrics(pane, track, label, option, changed));
                }
                if (!finished) host.hint(pane.body, UiStrings.t("正在查找歌词…"));
                else if (options.items().isEmpty()) {
                    boolean unavailable = !cover && options.lyricSources().stream()
                            .anyMatch(item -> item.status() == MetadataProvider.LyricStatus.UNAVAILABLE);
                    host.hint(pane.body, UiStrings.t(unavailable ? "暂时无法读取候选"
                            : cover ? "暂无可选封面" : "暂无可选歌词"));
                }
            });
        };
        Consumer<MetadataRepository.MediaChoices> completed = options -> display.accept(options, true);
        loading = cover ? repository.coverChoices(track, album, completed)
                : repository.lyricsChoices(track, options -> display.accept(options, false), completed);
    }

    private void coverActions(PlayerSheet pane, MusicLibrary.Track track, boolean album, boolean automatic,
                              Runnable changed) {
        String heading = album ? track.displayAlbum() : track.title;
        host.section(pane.body, heading.isEmpty() ? track.title : heading, null, null);
        String credit = MainActivity.credit(track);
        if (!album && track.durationMs > 0)
            credit += (credit.isEmpty() ? "" : " · ") + MainActivity.time(track.durationMs);
        if (!credit.isEmpty()) host.hint(pane.body, credit);
        if (album) host.hint(pane.body, UiStrings.t("用于专辑和沿用专辑封面的歌曲；歌曲自己的封面会保留。"));
        pane.keepOpenOption(UiStrings.t("恢复自动封面"), "", automatic,
                () -> choose(pane, track, true, album, null, null, changed));
        pane.keepOpenOption(UiStrings.t("从本机选择图片"), "", false, () -> {
            if (!live(pane) || !pane.body.isEnabled()) return;
            coverFile = uri -> choose(pane, track, true, album, null, uri, changed);
            host.pickLocalCoverImage();
        });
    }

    private void choose(PlayerSheet pane, MusicLibrary.Track track, boolean cover, boolean album,
                        MetadataRepository.MediaChoice option, Uri file, Runnable changed) {
        if (!live(pane) || !pane.body.isEnabled()) return;
        pane.body.setEnabled(false);
        if (loading != null) { loading.cancel(); loading = null; }
        Consumer<String> done = error -> {
            pane.body.setEnabled(true);
            if (!cover && !live(pane)) return;
            if (!error.isEmpty()) {
                if (live(pane)) host.toast(UiStrings.t(cover ? "无法保存封面选择" : "无法保存歌词选择"));
                return;
            }
            if (host.closed()) return;
            if (live(pane)) pane.dismiss();
            changed.run();
        };
        if (file != null) repository.importCover(track, album, file, done);
        else if (cover) repository.changeCover(track, album, option, done);
        else loading = repository.changeLyrics(track, option, done);
    }

    private boolean live(PlayerSheet pane) {
        return pane == active && pane.showing() && !host.closed() && valid.getAsBoolean();
    }

    private void previewLyrics(PlayerSheet pane, MusicLibrary.Track track, String label,
                               MetadataRepository.MediaChoice option, Runnable changed) {
        if (!live(pane)) return;
        PlayerSheet preview = new PlayerSheet(host, UiStrings.t("歌词预览"));
        lyricPreview = preview;
        PhysicalRemote.Anchor origin = PhysicalRemote.remember(pane.body, pane.body.findFocus());
        preview.onDismiss(() -> {
            if (lyricPreview == preview) lyricPreview = null;
            if (origin != null && live(pane)) origin.restore(pane.body);
        });
        LocalLyrics document = LocalLyrics.parse(option.lyrics());
        host.section(preview.body, track.title, null, null);
        host.hint(preview.body, label);
        host.hint(preview.body, lyricSummary(document));
        preview.keepOpenOption(UiStrings.t("使用这版歌词"), "", false, () -> {
            if (lyricPreview != preview || !live(pane)) return;
            preview.dismiss();
            choose(pane, track, false, false, option, null, changed);
        });
        host.hint(preview.body, excerpt(document, 12));
        preview.present();
    }

    static String lyricSummary(LocalLyrics document) {
        int rows = 0, stamped = 0;
        for (LocalLyrics.Line line : document.lines) {
            boolean body = false;
            for (String part : line.text.split("\n")) {
                if (!LocalLyrics.isBodyLine(part)) continue;
                rows++;
                body = true;
            }
            if (body && line.timeMs >= 0) stamped++;
        }
        String format = document.timed ? UiStrings.t("同步歌词") : UiStrings.t("纯文本歌词");
        return format + " · " + UiStrings.f("%1$d 行 · %2$d 个时间标签", rows, stamped);
    }

    private static String excerpt(LocalLyrics document, int maxLines) {
        StringBuilder text = new StringBuilder();
        int lines = 0;
        for (LocalLyrics.Line line : document.lines) {
            for (String part : line.text.split("\n")) {
                if (!LocalLyrics.isBodyLine(part)) continue;
                if (text.length() > 0) text.append('\n');
                if (line.timeMs >= 0) text.append('[').append(MainActivity.time(line.timeMs)).append('.')
                        .append(String.format(java.util.Locale.ROOT, "%03d", line.timeMs % 1000)).append("] ");
                text.append(part);
                if (++lines >= maxLines || text.length() > 600) return text.substring(0, Math.min(700, text.length()));
            }
        }
        return text.toString();
    }
}
