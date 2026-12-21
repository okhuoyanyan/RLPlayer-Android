package org.rlplayer.android;

import android.net.Uri;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

final class MetadataPanel {
    private final MainActivity host;
    private final MetadataRepository repo;
    private PlayerSheet sheet;
    private MetadataRepository.Request lookup;
    private MetadataRepository.Request tagLookup;
    private MusicLibrary.Track displayedTrack;
    private MetadataProvider.EditionFacts edition;
    private MetadataProvider.EditionFacts fileEdition;
    private boolean findingEdition;

    MetadataPanel(MainActivity host) {
        this.host = host;
        repo = MetadataRepository.get(host);
    }

    void close() {
        displayedTrack = null;
        edition = null;
        fileEdition = null;
        findingEdition = false;
        if (lookup != null) { lookup.cancel(); lookup = null; }
        if (tagLookup != null) { tagLookup.cancel(); tagLookup = null; }
        if (sheet != null) { sheet.dismiss(); sheet = null; }
    }

    private PlayerSheet open(String title) {
        close();
        PlayerSheet next = new PlayerSheet(host, title);
        sheet = next;
        next.onDismiss(() -> {
            if (sheet != next) return;
            sheet = null;
            displayedTrack = null;
            if (lookup != null) { lookup.cancel(); lookup = null; }
            if (tagLookup != null) { tagLookup.cancel(); tagLookup = null; }
        });
        return next;
    }

    void track(MusicLibrary.Track track) {
        PlayerSheet next = open(UiStrings.t("曲目资料"));
        displayedTrack = host.currentMetadata(track);
        loadTrackEdition(next, displayedTrack);
        next.present();
    }

    private void loadTrackEdition(PlayerSheet next, MusicLibrary.Track track) {
        if (lookup != null) lookup.cancel();
        if (tagLookup != null) tagLookup.cancel();
        edition = repo.cachedEdition(displayedTrack, false);
        fileEdition = null;
        findingEdition = edition == null;
        displayTrack(next, displayedTrack, repo.cachedTrack(displayedTrack));
        lookup = repo.lookupEdition(track, false, facts -> {
            if (sheet != next || !sameEditionTrack(track, displayedTrack)) return;
            lookup = null;
            edition = facts;
            findingEdition = false;
            displayTrack(next, displayedTrack, repo.cachedTrack(displayedTrack));
        });
        tagLookup = repo.lookupEditionTags(track, tags -> {
            if (sheet != next || !sameEditionTrack(track, displayedTrack)) return;
            tagLookup = null;
            fileEdition = tags;
            displayTrack(next, displayedTrack, repo.cachedTrack(displayedTrack));
        });
    }

    void album(MusicLibrary.Track track) {
        PlayerSheet next = open(UiStrings.t("专辑资料"));
        next.body.addView(host.ui().label(track.displayAlbum(), 19, host.ui().ink, true));
        LinearLayout fields = host.ui().stack();
        next.body.addView(fields);
        edition = repo.cachedEdition(track, true);
        findingEdition = edition == null;
        Runnable show = () -> {
            fields.removeAllViews();
            displayEdition(fields, edition, findingEdition);
        };
        show.run();
        next.present();
        lookup = repo.lookupEdition(track, true, facts -> {
            if (sheet != next) return;
            lookup = null;
            edition = facts;
            findingEdition = false;
            show.run();
        });
        tagLookup = repo.lookupEditionTags(track, tags -> {
            if (sheet != next) return;
            tagLookup = null;
            fileEdition = tags;
            show.run();
        });
    }

    void libraryUpdated() {
        if (sheet == null || displayedTrack == null) return;
        MusicLibrary.Track previous = displayedTrack;
        displayedTrack = host.currentMetadata(previous);
        if (sameEditionTrack(previous, displayedTrack)) displayTrack(sheet, displayedTrack, repo.cachedTrack(displayedTrack));
        else loadTrackEdition(sheet, displayedTrack);
    }

    private static boolean sameEditionTrack(MusicLibrary.Track previous, MusicLibrary.Track current) {
        return current != null && previous.id.equals(current.id) && previous.title.equals(current.title)
                && previous.displayArtist().equals(current.displayArtist()) && previous.displayAlbum().equals(current.displayAlbum())
                && previous.albumArtist.equals(current.albumArtist) && previous.durationMs == current.durationMs;
    }

    private void displayTrack(PlayerSheet pane, MusicLibrary.Track track, MetadataRepository.TrackResult result) {
        PlayerUi ui = host.ui();
        LinearLayout box = pane.body;
        box.removeAllViews();
        ui.gap(box, 8);
        LinearLayout identity = ui.row();
        identity.addView(host.artwork(track, false), ui.size(71, 71));
        ui.gap(identity, 14);
        LinearLayout names = ui.stack();
        names.addView(ui.label(track.title, 19, ui.ink, true)); ui.gap(names, 5);
        names.addView(ui.label(track.displayAlbum(), 13, ui.muted, false)); identity.addView(names, ui.weight());
        identity.addView(ui.iconButton("more", UiStrings.t("更多"), () -> trackMediaActions(pane, track)), ui.size(48, 48));
        box.addView(identity);
        if (track.isCueTrack()) {
            host.line(box, "queue", UiStrings.f("CUE 分轨 %1$s", track.trackNumber), MainActivity.cueRange(track), null);
            host.line(box, "folder", UiStrings.t("整轨文件"), track.sourceName, null);
        }
        host.line(box, "artist", UiStrings.t("艺人"), track.displayArtist(), () -> { pane.dismiss(); artist(track.displayArtist(), track); });
        host.line(box,"edit","整理曲目资料","手动编辑、AI 辅助和恢复原始资料",
                () -> {pane.dismiss();new TagOrganizer(host,track).show();});
        host.line(box,"album","古典作品与其他演绎","按作品或乐章查不同录音",
                () -> {pane.dismiss();new WorkRecordings(host).search(track.title);});
        host.line(box,"studio","音质分析与版本比较","动态、位深、频谱及同曲对齐",
                () -> { pane.dismiss(); new TrackAnalysis(host,track).select(); });
        host.line(box, "lyrics", UiStrings.t("歌词"), result.lyrics == null ? UiStrings.t("查看歌词") : UiStrings.t("已匹配歌词"),
                () -> { pane.dismiss(); host.showLyrics(track); });
        displayTaxonomySection(box, pane, track);
        displayEdition(box, edition, findingEdition);
    }

    private void displayTaxonomySection(LinearLayout box, PlayerSheet pane, MusicLibrary.Track track) {
        TrackTaxonomyService.Result aiResult = TrackTaxonomyService.cached(host, track.id);
        TrackTaxonomyService.Result merged = aiResult != null ? aiResult
                : TrackTaxonomyService.baseline(track, fileEdition, edition);
        host.section(box, aiResult != null ? UiStrings.t("曲目 10 大类资料（AI 已补完）") : UiStrings.t("曲目 10 大类资料"), null, null);
        PlayerUi ui = host.ui();
        LinearLayout grid = ui.card();
        int shown = 0;
        for (TrackTaxonomyService.Slot slot : TrackTaxonomyService.SLOTS) {
            String value = merged.fields.getOrDefault(slot.label, "");
            if (value.isEmpty()) continue;
            if (shown > 0) ui.rule(grid);
            LinearLayout row = ui.row();
            row.setPadding(0, ui.dp(5), 0, ui.dp(5));
            row.addView(ui.label(slot.label, 12, ui.muted, true), ui.size(54, -2));
            row.addView(ui.label(value, 13, ui.ink, false), ui.weight());
            grid.addView(row);
            shown++;
        }
        if (shown == 0) grid.addView(ui.label(UiStrings.t("暂无结构化 10 大类资料，可点击下方按钮由 AI 补完。"), 12, ui.muted, false));
        ui.gap(grid, 8);
        grid.addView(ui.chip(aiResult != null ? UiStrings.t("重新执行 AI 10 大类补完") : UiStrings.t("AI 智能补完 10 大类资料"),
                true, () -> enrichTaxonomy(pane, track)), ui.size(-1, -2));
        box.addView(grid);
    }

    private void enrichTaxonomy(PlayerSheet pane, MusicLibrary.Track track) {
        host.toast(UiStrings.t("正在调用 AI 梳理 10 大类曲目资料…"));
        host.analysisWorker().execute(() -> {
            try {
                TrackTaxonomyService.enrichWithAi(host, track, fileEdition, edition);
                host.runOnUiThread(() -> {
                    if (host.closed()) return;
                    if (sheet == pane && displayedTrack != null && track.id.equals(displayedTrack.id)) {
                        displayTrack(pane, displayedTrack, repo.cachedTrack(displayedTrack));
                    }
                    host.rebuild();
                    host.toast(UiStrings.t("10 大类曲目资料已补完并缓存"));
                });
            } catch (Exception e) {
                host.runOnUiThread(() -> {
                    if (!host.closed()) host.toast(UiStrings.f("AI 补完失败：%1$s", String.valueOf(e.getMessage())));
                });
            }
        });
    }

    private void trackMediaActions(PlayerSheet pane, MusicLibrary.Track track) {
        java.util.function.BooleanSupplier valid = () -> sheet == pane && displayedTrack != null
                && displayedTrack.id.equals(track.id);
        PlayerSheet more = new PlayerSheet(host, UiStrings.t("更多"));
        more.option(UiStrings.t("更换本曲封面"), "", false, () -> host.chooseLocalCover(track, false, valid));
        if (!track.album.isEmpty())
            more.option(UiStrings.t("更换整张专辑封面"), "", false, () -> host.chooseLocalCover(track, true, valid));
        more.option(UiStrings.t("更换歌词"), "", false, () -> {
            if (valid.getAsBoolean()) host.chooseLocalLyrics(track, valid, this::libraryUpdated);
        });
        more.present();
    }

    private void displayEdition(LinearLayout body, MetadataProvider.EditionFacts facts, boolean loading) {
        boolean localYear = fileEdition != null && !fileEdition.year().isEmpty();
        boolean localGenre = fileEdition != null && !fileEdition.genre().isEmpty();
        if (fileEdition != null) {
            host.section(body, UiStrings.t("文件标签"), null, null);
            if (localYear) host.line(body, null, UiStrings.t("年份"), fileEdition.year(), null);
            if (localGenre) host.line(body, null, UiStrings.t("音乐类型"), fileEdition.genre(), null);
        }
        if (loading) host.hint(body, UiStrings.t("正在查找发行资料…"));
        if (facts == null) return;
        boolean remoteYear = !localYear && !facts.year().isEmpty();
        boolean remoteGenre = !localGenre && !facts.genre().isEmpty();
        if (remoteYear) host.line(body, null, UiStrings.t("发行年份"), facts.year(), null);
        if (remoteGenre) host.line(body, null, UiStrings.t("音乐类型"), facts.genre(), null);
        if (!facts.label().isEmpty()) host.line(body, null, UiStrings.t("厂牌"), facts.label(), null);
        if (remoteYear || remoteGenre || !facts.label().isEmpty()) linkSource(body, facts.source(), facts.url());
    }

    void artist(String credit) { artist(credit, host.current()); }

    private void artist(String credit, MusicLibrary.Track track) {
        java.util.List<String> artists = MetadataProvider.creditedArtists(credit);
        if (artists.isEmpty() || artists.size() == 1 && artists.get(0).equals("未知艺人")) {
            host.toast(UiStrings.t("这首曲目没有可查询的艺人名。")); return;
        }
        if (artists.size() == 1) { artistProfile(artists.get(0), track); return; }
        PlayerSheet picker = open(UiStrings.t("艺人资料"));
        for (String name : artists) picker.option(name, "", false, () -> artistProfile(name, track));
        picker.present();
    }

    private void artistProfile(String name, MusicLibrary.Track track) {
        PlayerSheet pane = open(UiStrings.t("艺人资料"));
        MetadataRepository.ArtistResult cached = repo.cachedArtist(name, track);
        boolean incomplete = cached.image == null || cached.description.trim().isEmpty();
        displayArtist(pane, name, cached, incomplete);
        pane.present();
        if (incomplete) {
            lookup = repo.lookupArtist(name, true, track, result -> {
                if (sheet != pane || !name.equals(result.requestedName)) return;
                lookup = null;
                if (result.image != null) host.invalidateArtwork(result.image);
                displayArtist(pane, name, result, false);
            });
        }
    }

    private void displayArtist(PlayerSheet pane, String name, MetadataRepository.ArtistResult data, boolean busy) {
        PlayerUi ui = host.ui();
        LinearLayout box = pane.body;
        box.removeAllViews(); ui.gap(box, 10);
        LinearLayout identity = ui.row();
        if (data.image != null) {
            ImageView portrait = new ImageView(host);
            portrait.setBackground(ui.box(ui.raised, 32, false)); portrait.setClipToOutline(true);
            portrait.setScaleType(ImageView.ScaleType.CENTER_CROP); host.loadImage(portrait, data.image);
            identity.addView(portrait, ui.size(64, 64));
        } else {
            PlayerUi.Icon portrait = ui.icon("artist", ui.accent);
            portrait.setBackground(ui.box(ui.tint, 32, false)); identity.addView(portrait, ui.size(64, 64));
        }
        ui.gap(identity, 13); identity.addView(ui.label(name, 23, ui.ink, true), ui.weight()); box.addView(identity);
        ui.gap(box, 14);
        if (!data.description.isEmpty()) {
            TextView bio = ui.label(data.description, 15, ui.copy, false);
            bio.setLineSpacing(ui.dp(4), 1); bio.setTextIsSelectable(true); box.addView(bio);
        }
        linkSource(box, data.source, data.sourceUrl);
        if (busy) host.hint(box, UiStrings.t("正在查找艺人资料…"));
        else if (data.description.isEmpty() && data.image == null) host.hint(box, UiStrings.t("暂未找到艺人资料"));
    }

    private void linkSource(LinearLayout body, String name, String url) {
        Uri source = Uri.parse(url);
        if (name.isEmpty() || !"https".equals(source.getScheme()) || source.getHost() == null || source.getUserInfo() != null) return;
        host.line(body, null, name, "", () -> {
            try { host.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, source)); }
            catch (android.content.ActivityNotFoundException unavailable) { host.toast(url); }
        });
    }
}
