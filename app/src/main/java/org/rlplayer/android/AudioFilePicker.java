package org.rlplayer.android;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.view.View;
import android.view.ViewGroup;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/** Chooses music already accessible to the application without asking for broader access. */
public final class AudioFilePicker {
    private static final ThreadPoolExecutor FILES = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(8), new ThreadPoolExecutor.AbortPolicy());
    private static final int MAX_DIRECTORY_ENTRIES = 4096;
    private final MainActivity host;
    private final String title;
    private final boolean multiple, pcmOnly;
    private final Predicate<MusicLibrary.Track> compatible;
    private final BiConsumer<List<Uri>, MusicLibrary.Track> selected;
    private final Runnable systemPicker, follow;
    private final Set<Uri> checked = new LinkedHashSet<>();
    private int revision;

    private AudioFilePicker(MainActivity host, String title, boolean multiple, boolean pcmOnly,
                            Predicate<MusicLibrary.Track> compatible, BiConsumer<List<Uri>, MusicLibrary.Track> selected,
                            Runnable systemPicker, Runnable follow) {
        this.host = host; this.title = title; this.multiple = multiple; this.pcmOnly = pcmOnly;
        this.compatible = compatible; this.selected = selected; this.systemPicker = systemPicker; this.follow = follow;
        FILES.allowCoreThreadTimeOut(true);
    }

    static void show(MainActivity host, String title, boolean multiple, boolean pcmOnly,
                     Predicate<MusicLibrary.Track> compatible, BiConsumer<List<Uri>, MusicLibrary.Track> selected,
                     Runnable systemPicker, Runnable follow) {
        new AudioFilePicker(host, title, multiple, pcmOnly, compatible, selected, systemPicker, follow).menu();
    }

    private void menu() {
        PlayerSheet pane = new PlayerSheet(host, title);
        if (!multiple) {
            pane.option(UiStrings.t("曲库歌曲"), UiStrings.t("从已导入的曲目中选择"), false, this::library);
            pane.option(UiStrings.t("最近播放"), UiStrings.t("只显示仍可用的曲目"), false, () -> library(true));
        }
        pane.option(UiStrings.t("浏览已授权目录"), UiStrings.t("在应用内选择音乐文件"), false, this::roots);
        if (!checked.isEmpty()) pane.option(UiStrings.f("导入已选 %1$s 个文件", checked.size()), "", false, this::deliver);
        pane.option(multiple ? UiStrings.t("从其他位置添加文件") : UiStrings.t("从其他位置选择文件"), UiStrings.t("打开 Android 文件选择器并授权"), false, systemPicker);
        if (follow != null) pane.option(UiStrings.t("跟随正在播放"), UiStrings.t("使用正在播放的曲目"), false, follow);
        pane.present();
    }

    private void library() { library(false); }

    private void library(boolean recent) {
        PlayerSheet pane = new PlayerSheet(host, recent ? UiStrings.t("最近播放") : UiStrings.t("曲库歌曲"), false);
        pane.option(UiStrings.t("返回选曲方式"), "", false, this::menu);
        List<MusicLibrary.Track> tracks = new ArrayList<>();
        for (MusicLibrary.Track track : recent ? host.library().recent() : host.library().tracks()) {
            if (compatible.test(track)) tracks.add(track);
        }
        MusicLibrary.Track reference = host.pcmStudioSource();
        if (!recent && reference != null) {
            String directory = folderKey(reference.uri);
            if (!directory.isEmpty()) tracks.sort(java.util.Comparator.comparing(track -> !directory.equals(folderKey(track.uri))));
        }
        if (tracks.isEmpty()) host.hint(pane.body, UiStrings.t("这里还没有可选音源，可返回浏览目录或选择其他位置。"));
        else {
            List<FileRow> texts = new ArrayList<>();
            for (MusicLibrary.Track track : tracks)
                texts.add(trackRow(track));
            ListView list = list(host, host.ui(), new Rows(host.ui(), texts));
            pane.body.addView(list, host.ui().size(-1, listHeight()));
            list.setOnItemClickListener((parent, view, position, id) -> {
                MusicLibrary.Track track = tracks.get(position);
                pane.dismiss();
                selected.accept(java.util.Collections.singletonList(track.uri), track);
            });
        }
        pane.present();
    }

    private void roots() {
        PlayerSheet pane = new PlayerSheet(host, UiStrings.t("已授权目录"));
        pane.option(UiStrings.t("返回选曲方式"), "", false, this::menu);
        pane.present();
        fetch(pane, () -> {
            List<Entry> dirs = new ArrayList<>();
            ContentResolver resolver = host.getContentResolver();
            for (UriPermission permission : resolver.getPersistedUriPermissions()) {
                Uri tree = permission.getUri();
                if (!permission.isReadPermission() || !DocumentsContract.isTreeUri(tree)) continue;
                String id = DocumentsContract.getTreeDocumentId(tree);
                String name = id;
                Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                try (Cursor result = resolver.query(root, new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                    if (result != null && result.moveToFirst() && !result.isNull(0)) name = result.getString(0);
                } catch (RuntimeException unavailable) { /* An unmounted directory can still be re-authorized. */ }
                dirs.add(new Entry(name, id, tree, true));
            }
            return dirs;
        }, dirs -> {
            for (Entry root : dirs) pane.option(root.name, UiStrings.t("已授权目录"), false, () ->
                    directory(root.uri, new ArrayList<>(java.util.Collections.singletonList(root))));
            if (dirs.isEmpty()) host.hint(pane.body, UiStrings.t("尚无可浏览的已授权目录。"));
            pane.option(UiStrings.t("从其他位置选择文件"), UiStrings.t("打开 Android 文件选择器并授权"), false, systemPicker);
        });
    }

    private void directory(Uri tree, List<Entry> ancestry) {
        Entry current = ancestry.get(ancestry.size() - 1);
        PlayerSheet pane = new PlayerSheet(host, current.name, false);
        pane.option(UiStrings.t("上一级"), ancestry.size() == 1 ? UiStrings.t("已授权目录") : ancestry.get(ancestry.size() - 2).name, false, () -> {
            if (ancestry.size() == 1) roots();
            else directory(tree, new ArrayList<>(ancestry.subList(0, ancestry.size() - 1)));
        });
        android.widget.TextView badge = host.ui().chip(UiStrings.f("导入已选 %1$s 个文件", checked.size()), true, () -> {
            if (checked.isEmpty()) return;
            pane.dismiss();
            deliver();
        });
        if (multiple) {
            badge.setEnabled(!checked.isEmpty()); badge.setAlpha(checked.isEmpty() ? .45f : 1f);
            pane.body.addView(badge);
        }
        pane.present();
        fetch(pane, () -> children(tree, current.id, ancestry), entries -> {
            List<FileRow> names = new ArrayList<>();
            for (Entry entry : entries) names.add(rowName(entry));
            if (names.isEmpty()) host.hint(pane.body, UiStrings.t("此目录没有可选择的音乐文件。"));
            else {
                Rows rows = new Rows(host.ui(), names);
                ListView list = list(host, host.ui(), rows);
                pane.body.addView(list, host.ui().size(-1, listHeight()));
                list.setOnItemClickListener((parent, view, position, id) -> {
                    Entry entry = entries.get(position);
                    if (entry.directory) {
                        pane.dismiss();
                        List<Entry> next = new ArrayList<>(ancestry); next.add(entry);
                        directory(tree, next);
                    } else if (multiple) {
                        if (!checked.remove(entry.uri)) {
                            if (checked.size() >= 500) { host.toast(UiStrings.t("每次最多导入 500 个文件。")); return; }
                            checked.add(entry.uri);
                        }
                        names.set(position, rowName(entry));
                        rows.notifyDataSetChanged();
                        badge.setText(UiStrings.f("导入已选 %1$s 个文件", checked.size()));
                        badge.setEnabled(!checked.isEmpty());
                        badge.setAlpha(checked.isEmpty() ? .45f : 1f);
                    } else {
                        pane.dismiss();
                        selected.accept(java.util.Collections.singletonList(entry.uri), null);
                    }
                });
            }
        });
    }

    private FileRow rowName(Entry entry) {
        return new FileRow(entry.name, entry.directory ? UiStrings.t("文件夹") : "", entry.directory, multiple && !entry.directory,
                checked.contains(entry.uri));
    }

    private List<Entry> children(Uri tree, String parent, List<Entry> ancestry) throws IOException {
        Uri childList = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent);
        String[] fields = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE};
        Set<String> ancestors = new HashSet<>();
        for (Entry entry : ancestry) ancestors.add(entry.id);
        List<Entry> items = new ArrayList<>();
        try (Cursor cursor = host.getContentResolver().query(childList, fields, null, null, null)) {
            if (cursor == null) throw new IOException(UiStrings.t("目录无法读取"));
            int visited = 0;
            while (cursor.moveToNext()) {
                if (++visited > MAX_DIRECTORY_ENTRIES) throw new IOException(UiStrings.t("目录条目过多"));
                String id = cursor.getString(0), name = cursor.getString(1), mime = cursor.getString(2);
                if (id == null || name == null || ancestors.contains(id)) continue;
                boolean directory = Document.MIME_TYPE_DIR.equals(mime);
                if (!directory && !AudioMetadata.candidate(name, mime == null ? "" : mime)) continue;
                if (pcmOnly && !directory && !name.toLowerCase(java.util.Locale.ROOT).matches(".*\\.(wav|wave|flac)$")
                        && !"audio/flac".equals(mime) && !"audio/wav".equals(mime)) continue;
                items.add(new Entry(name, id, DocumentsContract.buildDocumentUriUsingTree(tree, id), directory));
            }
        }
        items.sort(java.util.Comparator.comparing((Entry item) -> !item.directory)
                .thenComparing(item -> item.name, String.CASE_INSENSITIVE_ORDER));
        return items;
    }

    private void deliver() { selected.accept(new ArrayList<>(checked), null); }

    private static String folderKey(Uri uri) {
        if (uri == null || !"com.android.externalstorage.documents".equals(uri.getAuthority())) return "";
        try {
            String id = DocumentsContract.getDocumentId(uri);
            int separator = Math.max(id.lastIndexOf('/'), id.lastIndexOf(':'));
            return separator < 0 ? "" : id.substring(0, separator + 1);
        } catch (IllegalArgumentException missing) { return ""; }
    }

    private int listHeight() {
        return Math.max(100, Math.min(375, host.getResources().getConfiguration().screenHeightDp - (multiple ? 165 : 130)));
    }

    private static FileRow trackRow(MusicLibrary.Track track) {
        return new FileRow(track.title, track.artist, false, false, false);
    }

    private static ListView list(Activity host, PlayerUi ui, Rows adapter) {
        ListView rows = new ListView(host);
        rows.setDivider(new android.graphics.drawable.ColorDrawable(ui.line));
        rows.setDividerHeight(ui.dp(1));
        rows.setAdapter(adapter);
        return rows;
    }

    public static void chooseLibrary(Activity host, PlayerUi ui, String title, Predicate<MusicLibrary.Track> accept,
                                     java.util.function.Consumer<MusicLibrary.Track> chosen, Runnable other) {
        List<MusicLibrary.Track> tracks = new ArrayList<>();
        List<FileRow> names = new ArrayList<>();
        for (MusicLibrary.Track track : MusicLibrary.get(host).tracks()) {
            if (!accept.test(track)) continue;
            tracks.add(track); names.add(trackRow(track));
        }
        PlayerDialog.Builder dialog = new PlayerDialog.Builder(host, ui).setTitle(title)
                .setNegativeButton(UiStrings.t("关闭"), null).setNeutralButton(UiStrings.t("从其他位置选择"), (d, button) -> other.run());
        if (tracks.isEmpty()) {
            dialog.setMessage(UiStrings.t("曲库还没有接收端可用的原文件，可从其他位置授权读取。")).show();
            return;
        }
        ListView list = list(host, ui, new Rows(ui, names));
        int maxHeight = Math.max(110, Math.min(390, host.getResources().getConfiguration().screenHeightDp - 140));
        list.setLayoutParams(ui.size(-1, maxHeight));
        PlayerDialog shared = dialog.setView(list).create();
        list.setOnItemClickListener((parent, view, position, id) -> {
            shared.dismiss();
            chosen.accept(tracks.get(position));
        });
        shared.show();
    }

    private static final class FileRow {
        final String title, subtitle;
        final boolean directory, checkable, checked;
        FileRow(String title, String subtitle, boolean directory, boolean checkable, boolean checked) {
            this.title = title; this.subtitle = subtitle; this.directory = directory; this.checkable = checkable; this.checked = checked;
        }
    }

    private static final class Rows extends BaseAdapter {
        private final PlayerUi ui;
        private final List<FileRow> items;
        Rows(PlayerUi ui, List<FileRow> items) { this.ui = ui; this.items = items; }
        @Override public int getCount() { return items.size(); }
        @Override public FileRow getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View previous, ViewGroup parent) {
            FileRow item = getItem(position);
            LinearLayout row = ui.row();
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(ui.dp(49)); row.setPadding(ui.dp(5), ui.dp(6), ui.dp(5), ui.dp(6));
            LinearLayout words = ui.stack();
            words.addView(ui.oneLine(item.title, 15, item.checked ? ui.accent : ui.ink, true));
            if (!item.subtitle.isEmpty()) words.addView(ui.oneLine(item.subtitle, 12, ui.muted, false));
            row.addView(words, ui.weight());
            if (item.checkable || item.directory) {
                View indicator;
                if (item.checked || item.directory) indicator = ui.icon(item.checked ? "check" : "forward",
                        item.checked ? ui.accent : ui.muted);
                else {
                    TextView empty = ui.label("○", 17, ui.muted, false);
                    empty.setGravity(android.view.Gravity.CENTER);
                    indicator = empty;
                }
                indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                row.addView(indicator, ui.size(32, 30));
            }
            if (item.checkable) {
                row.setContentDescription(item.title + (item.checked ? UiStrings.t(" · 已选择") : UiStrings.t(" · 未选择")));
                row.setSelected(item.checked);
                if (item.checked) row.setBackground(ui.box(ui.tint, 6, false));
            }
            return row;
        }
    }

    private interface Query { List<Entry> read() throws Exception; }

    private void fetch(PlayerSheet pane, Query query, java.util.function.Consumer<List<Entry>> loaded) {
        int ticket = ++revision;
        android.widget.TextView status = host.ui().label(UiStrings.t("读取已授权内容…"), 13, host.ui().muted, false);
        pane.body.addView(status);
        try {
            FILES.execute(() -> {
                try {
                    List<Entry> entries = query.read();
                    host.runOnUiThread(() -> {
                        if (host.closed() || ticket != revision || !pane.showing()) return;
                        pane.body.removeView(status);
                        loaded.accept(entries);
                    });
                } catch (Exception unavailable) {
                    host.runOnUiThread(() -> {
                        if (pane.showing() && !host.closed()) status.setText(UiStrings.t("无法浏览此目录。可返回，或用 Android 文件选择器重新授权。"));
                    });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            status.setText(UiStrings.t("正在读取其他目录，请返回后重试。"));
        }
    }

    private static final class Entry {
        final String name, id;
        final Uri uri;
        final boolean directory;
        Entry(String name, String id, Uri uri, boolean directory) {
            this.name = name; this.id = id; this.uri = uri; this.directory = directory;
        }
    }
}
