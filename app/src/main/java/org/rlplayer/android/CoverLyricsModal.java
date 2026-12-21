package org.rlplayer.android;

import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified "封面与歌词" (Cover & Lyrics) modal synced with PC RLPlayer 3.6.23:
 * - Triggered by tapping the album cover in Now Playing
 * - Two tabs: 封面 (single/album cover candidates, local image import, restore auto)
 *            & 歌词 (timed/plain lyric candidates with live preview, local .lrc import, restore auto)
 */
final class CoverLyricsModal {
    private static int activeTab = 0; // 0 = 封面, 1 = 歌词
    private static CoverLyricsModal activeInstance;

    private final MainActivity host;
    private final MusicLibrary.Track track;
    private final MetadataRepository repo;
    private final PlayerSheet sheet;
    private int tab;
    private boolean albumScope;
    private MetadataRepository.Request request;
    private MetadataRepository.MediaChoices coverOptions;
    private MetadataRepository.MediaChoices lyricOptions;
    private boolean loadingCovers, loadingLyrics;

    private CoverLyricsModal(MainActivity host, MusicLibrary.Track track, int initialTab) {
        this.host = host;
        this.track = host.currentMetadata(track);
        this.repo = MetadataRepository.get(host);
        this.tab = initialTab;
        this.sheet = new PlayerSheet(host, UiStrings.t("封面与歌词"));
    }

    static void show(MainActivity host, MusicLibrary.Track track) {
        show(host, track, activeTab);
    }

    static void show(MainActivity host, MusicLibrary.Track track, int initialTab) {
        if (host == null || track == null) return;
        dismissActive();
        activeTab = initialTab;
        CoverLyricsModal modal = new CoverLyricsModal(host, track, initialTab);
        activeInstance = modal;
        modal.open();
    }

    static void dismissActive() {
        if (activeInstance != null) {
            activeInstance.close();
            activeInstance = null;
        }
    }

    static boolean handleCoverPicked(Uri uri) {
        if (activeInstance == null || !activeInstance.sheet.showing() || uri == null) return false;
        activeInstance.applyCoverFile(uri);
        return true;
    }

    private void close() {
        if (request != null) { request.cancel(); request = null; }
        if (sheet.showing()) sheet.dismiss();
    }

    private void open() {
        sheet.onDismiss(() -> {
            if (request != null) { request.cancel(); request = null; }
            if (activeInstance == this) activeInstance = null;
        });
        loadTab();
        sheet.present();
    }

    private void loadTab() {
        if (request != null) { request.cancel(); request = null; }
        if (tab == 0) {
            loadingCovers = true;
            render();
            request = repo.coverChoices(track, albumScope, choices -> {
                if (activeInstance != this || !sheet.showing() || host.closed()) return;
                loadingCovers = false;
                coverOptions = choices;
                render();
            });
        } else {
            loadingLyrics = true;
            render();
            request = repo.lyricsChoices(track,
                    partial -> {
                        if (activeInstance != this || !sheet.showing() || host.closed()) return;
                        lyricOptions = partial;
                        render();
                    },
                    done -> {
                        if (activeInstance != this || !sheet.showing() || host.closed()) return;
                        loadingLyrics = false;
                        lyricOptions = done;
                        render();
                    });
        }
    }

    private void render() {
        sheet.updateBody(() -> {
            PlayerUi ui = host.ui();
            LinearLayout body = sheet.body;
            body.removeAllViews();

            // Track identity header
            LinearLayout head = ui.row();
            head.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
            head.setBackground(ui.box(ui.field, 12, true));
            head.addView(host.artwork(track, false), ui.size(52, 52));
            ui.gap(head, 12);
            LinearLayout meta = ui.stack();
            meta.addView(ui.oneLine(track.title, 15, ui.ink, true));
            String credit = MainActivity.credit(track);
            if (!credit.isEmpty()) meta.addView(ui.oneLine(credit, 12, ui.muted, false));
            head.addView(meta, ui.weight());
            body.addView(head);
            ui.gap(body, 10);

            // Top tabs: 封面 | 歌词
            LinearLayout tabs = ui.row();
            tabs.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
            tabs.setBackground(ui.box(ui.field, 12, true));
            TextView coverTab = ui.pill(UiStrings.t("封面"), tab == 0, () -> {
                if (tab == 0) return;
                tab = activeTab = 0;
                loadTab();
            });
            coverTab.setTag("modal-tab-cover");
            TextView lyricTab = ui.pill(UiStrings.t("歌词"), tab == 1, () -> {
                if (tab == 1) return;
                tab = activeTab = 1;
                loadTab();
            });
            lyricTab.setTag("modal-tab-lyrics");
            tabs.addView(coverTab, ui.weight());
            ui.gap(tabs, 6);
            tabs.addView(lyricTab, ui.weight());
            body.addView(tabs);
            ui.gap(body, 10);

            if (tab == 0) renderCoverTab(body, ui);
            else renderLyricsTab(body, ui);
        });
    }

    private void renderCoverTab(LinearLayout body, PlayerUi ui) {
        if (!track.album.isEmpty()) {
            LinearLayout scopeRow = ui.row();
            TextView singleBtn = ui.pill(UiStrings.t("仅应用到本曲"), !albumScope, () -> {
                if (!albumScope) return;
                albumScope = false;
                loadTab();
            });
            TextView albumBtn = ui.pill(UiStrings.t("应用到整张专辑"), albumScope, () -> {
                if (albumScope) return;
                albumScope = true;
                loadTab();
            });
            scopeRow.addView(singleBtn, ui.weight());
            ui.gap(scopeRow, 6);
            scopeRow.addView(albumBtn, ui.weight());
            body.addView(scopeRow);
            ui.gap(body, 8);
        }

        boolean isAuto = coverOptions == null || coverOptions.selected().isEmpty();
        sheet.keepOpenOption(UiStrings.t("恢复自动匹配封面"), UiStrings.t("使用曲库内嵌或自动刮削的首选封面"), isAuto,
                () -> applyCoverChoice(null));
        sheet.keepOpenOption(UiStrings.t("从本机选择图片"), UiStrings.t("导入 PNG / JPG / WebP 作为自定义封面"), false,
                host::pickLocalCoverImage);

        if (loadingCovers) {
            host.hint(body, UiStrings.t("正在在线搜索并对比可选封面…"));
            return;
        }
        if (coverOptions == null || coverOptions.items().isEmpty()) {
            host.hint(body, UiStrings.t("暂无其他在线候选封面，可点击上方从本机相册导入。"));
            return;
        }

        Map<String, Integer> labels = new LinkedHashMap<>();
        List<MetadataRepository.MediaChoice> ordered = new ArrayList<>(coverOptions.items());
        for (MetadataRepository.MediaChoice c : ordered) labels.computeIfAbsent(c.id(), k -> labels.size() + 1);
        ordered.sort(Comparator.comparingInt(c -> labels.get(c.id())));

        for (MetadataRepository.MediaChoice option : ordered) {
            int idx = labels.get(option.id());
            boolean selected = option.id().equals(coverOptions.selected());
            String label = UiStrings.f("候选封面 %1$d", idx);
            if (option.image() != null) {
                ImageView preview = new ImageView(host);
                preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
                preview.setBackground(ui.box(ui.field, 10, false));
                body.addView(preview, ui.size(-1, 128));
                host.loadImage(preview, option.image());
                ui.gap(body, 4);
            }
            sheet.keepOpenOption(label, selected ? UiStrings.t("当前已选用") : UiStrings.t("点击设为封面"),
                    selected, () -> applyCoverChoice(option));
        }
    }

    private void renderLyricsTab(LinearLayout body, PlayerUi ui) {
        boolean isAuto = lyricOptions == null || lyricOptions.selected().isEmpty();
        sheet.keepOpenOption(UiStrings.t("恢复自动匹配歌词"), UiStrings.t("使用曲库内嵌或自动刮削的歌词"), isAuto,
                () -> applyLyricChoice(null));
        sheet.keepOpenOption(UiStrings.t("导入本机歌词文件 (.lrc / .txt)"), UiStrings.t("绑定本地歌词文件并覆盖在线歌词"), false, () -> {
            sheet.dismiss();
            host.importLocalLyricsFor(track);
        });
        sheet.keepOpenOption(UiStrings.t("AI 歌词翻译与音译"), UiStrings.t("翻译成中文 / 拼音罗马字音译 / 日语假名"), false, () -> {
            sheet.dismiss();
            host.openLyricsAiFor(track);
        });

        if (loadingLyrics) host.hint(body, UiStrings.t("正在查找各来源候选歌词…"));
        if (lyricOptions == null || lyricOptions.items().isEmpty()) {
            if (!loadingLyrics) host.hint(body, UiStrings.t("暂无其他在线候选歌词。"));
            return;
        }

        Map<String, Integer> labels = new LinkedHashMap<>();
        List<MetadataRepository.MediaChoice> ordered = new ArrayList<>(lyricOptions.items());
        for (MetadataRepository.MediaChoice c : ordered) labels.computeIfAbsent(c.id(), k -> labels.size() + 1);
        ordered.sort(Comparator.comparingInt(c -> labels.get(c.id())));

        for (MetadataRepository.MediaChoice option : ordered) {
            int idx = labels.get(option.id());
            boolean selected = option.id().equals(lyricOptions.selected());
            LocalLyrics doc = LocalLyrics.parse(option.lyrics());
            String summary = doc == null ? UiStrings.t("文本歌词") : LocalMediaChoices.lyricSummary(doc);
            sheet.keepOpenOption(UiStrings.f("候选歌词 %1$d", idx), summary, selected,
                    () -> applyLyricChoice(option));
        }
    }

    private void applyCoverChoice(MetadataRepository.MediaChoice option) {
        sheet.body.setEnabled(false);
        repo.changeCover(track, albumScope, option, error -> {
            sheet.body.setEnabled(true);
            if (!error.isEmpty()) {
                host.toast(UiStrings.t("保存封面选择失败"));
                return;
            }
            host.toast(UiStrings.t(option == null ? "已恢复自动封面" : "已更换封面"));
            sheet.dismiss();
            host.rebuild();
        });
    }

    private void applyCoverFile(Uri file) {
        sheet.body.setEnabled(false);
        repo.importCover(track, albumScope, file, error -> {
            sheet.body.setEnabled(true);
            if (!error.isEmpty()) {
                host.toast(UiStrings.t("导入封面图片失败"));
                return;
            }
            host.toast(UiStrings.t("已导入本机封面"));
            sheet.dismiss();
            host.rebuild();
        });
    }

    private void applyLyricChoice(MetadataRepository.MediaChoice option) {
        sheet.body.setEnabled(false);
        repo.changeLyrics(track, option, error -> {
            sheet.body.setEnabled(true);
            if (!error.isEmpty()) {
                host.toast(UiStrings.t("更换歌词失败"));
                return;
            }
            host.toast(UiStrings.t(option == null ? "已恢复自动歌词" : "已更换歌词"));
            sheet.dismiss();
            host.reloadLyricsFor(track.id);
        });
    }
}
