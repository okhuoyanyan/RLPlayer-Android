package org.rlplayer.android;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

final class LibraryScreen {
    private static final String[] CATEGORIES = {"我的最爱", "文件夹", "专辑", "歌曲", "艺人", "歌单"};
    private static final int CAT_FAVORITES = 0, CAT_FOLDERS = 1, CAT_ALBUMS = 2, CAT_TRACKS = 3, CAT_ARTISTS = 4, CAT_PLAYLISTS = 5;
    private final MainActivity activity;
    private final NetworkMusicFolders network;
    private int category = CAT_ALBUMS, detailType;
    private String detailKey = "", detailTitle = "";
    private String currentFolder = "";
    private String albumTrackId;
    private TextView scanMessage;
    private LinearLayout categoryBody;
    private final java.util.concurrent.ExecutorService browse=java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile long pageRequest, searchRequest;
    private volatile Catalog catalog;

    private static final class FolderView {
        final String path;
        final List<FolderEntry> subfolders;
        final List<MusicLibrary.Track> tracks;
        FolderView(String path, List<FolderEntry> subfolders, List<MusicLibrary.Track> tracks) {
            this.path = path; this.subfolders = subfolders; this.tracks = tracks;
        }
    }
    private record FolderEntry(String name, String fullPath, int count, MusicLibrary.Track preview) {}

    private static final class Catalog {
        final long revision;
        final Object scan;
        final String unknownArtist=UiStrings.t("未知艺人");
        final List<MusicLibrary.Track> tracks;
        List<MusicLibrary.Track> albums;
        Map<String,List<MusicLibrary.Track>> members;
        Map<String,Integer> artists;
        Map<String,List<MusicLibrary.Track>> byArtist;
        Map<String, List<MusicLibrary.Track>> byFolder;
        Catalog(MusicLibrary library) {
            revision=library.metadataRevision();scan=library.scanRevision();tracks=library.tracks();
        }
        boolean matches(MusicLibrary library){
            return revision==library.metadataRevision() && scan==library.scanRevision()
                    && unknownArtist.equals(UiStrings.t("未知艺人"));
        }
        void prepare(int category) {
            if(category==CAT_ALBUMS && albums==null){
                Map<String,MusicLibrary.Track> unique=new LinkedHashMap<>();
                members=new LinkedHashMap<>();
                java.util.Set<android.net.Uri> cueSources=new java.util.HashSet<>();
                for(var track:tracks)if(track.isCueTrack())cueSources.add(track.uri);
                for(var track:tracks){
                    String key=track.albumKey();
                    members.computeIfAbsent(key,album->new ArrayList<>()).add(track);
                    if(!track.isCueTrack() && cueSources.contains(track.uri))continue;
                    var old=unique.get(key);
                    if(old==null || (old.artwork==null && track.artwork!=null))unique.put(key,track);
                }
                albums=new ArrayList<>(unique.values());
            }else if(category==CAT_ARTISTS && artists==null){
                var counts=new LinkedHashMap<String,Integer>();
                byArtist=new LinkedHashMap<>();
                for(var t:tracks)for(String name:artistCredits(t)){
                    counts.merge(name,1,Integer::sum);
                    byArtist.computeIfAbsent(name,n->new ArrayList<>()).add(t);
                }
                artists=counts;
            }else if(category==CAT_FOLDERS && byFolder==null){
                Map<String, List<MusicLibrary.Track>> grouped = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                for (var t : tracks) {
                    String folder = trackFolderPath(t);
                    grouped.computeIfAbsent(folder, k -> new ArrayList<>()).add(t);
                }
                byFolder = grouped;
            }
        }
    }
    private Catalog snapshot() {
        Catalog data=catalog;
        if(data==null || !data.matches(library())) {
            catalog=null;
            data=new Catalog(library());
            catalog=data;
        }
        return data;
    }

    LibraryScreen(MainActivity activity) {
        this.activity = activity;
        network = new NetworkMusicFolders(activity);
    }
    void close() { network.close(); pageRequest++;searchRequest++;browse.shutdownNow();catalog=null; }
    private MusicLibrary library() { return activity.library(); }
    private PlayerUi ui() { return activity.ui(); }
    void openFavorites() { category = CAT_FAVORITES; activity.navigate(MainActivity.LIBRARY); }
    void openFolders() { category = CAT_FOLDERS; activity.navigate(MainActivity.LIBRARY); }
    void openPlaylists() { category = CAT_PLAYLISTS; activity.navigate(MainActivity.LIBRARY); }
    boolean navigateFolderBack() {
        if (category != CAT_FOLDERS || currentFolder.isEmpty()) return false;
        int slash = currentFolder.lastIndexOf('/');
        currentFolder = slash > 0 ? currentFolder.substring(0, slash) : "";
        if (categoryBody != null) {
            categoryBody.removeAllViews();
            renderCategory(categoryBody);
        }
        return true;
    }
    String detailTitle() { return detailTitle; }
    void detachScanMessage() { pageRequest++; scanMessage = null; categoryBody = null; }

    boolean updateScanMessage() {
        if (scanMessage == null) return false;
        MusicLibrary.ScanState status = library().scanState();
        scanMessage.setText(status.message);
        scanMessage.setVisibility(status.message == null || status.message.isEmpty() ? View.GONE : View.VISIBLE);
        return true;
    }

    void favorites(LinearLayout content) {
        PlayerUi ui = ui();
        List<MusicLibrary.Track> tracks = library().favorites();
        if (tracks.isEmpty()) {
            LinearLayout page = activity.scroll(content);
            activity.hint(page, UiStrings.t("点歌曲旁的红心，就能在这里找到它。"));
            page.addView(ui.chip(UiStrings.t("去浏览专辑"), false, () -> {
                category = CAT_ALBUMS;
                activity.navigate(MainActivity.LIBRARY);
            }));
        } else {
            boolean compact = activity.wide() && !activity.largeScreen();
            LinearLayout head = ui.row();
            head.setPaddingRelative(ui.dp(17), ui.dp(compact ? 2 : 6), ui.dp(17), ui.dp(compact ? 2 : 4));
            head.addView(ui.label(UiStrings.f("%1$s 首歌曲", tracks.size()), 13, ui.muted, false), ui.weight());
            TextView playAll = ui.chip(UiStrings.t("播放全部"), true, () -> activity.play(tracks, 0));
            playAll.setMinHeight(ui.dp(compact ? 40 : 48));
            LinearLayout.LayoutParams action = ui.size(-2, -2);
            action.setMarginStart(ui.dp(8));
            head.addView(playAll, action);
            content.addView(head);
            content.addView(list(tracks, i -> activity.playAlbumFrom(tracks.get(i)), i -> trackActions(tracks.get(i))),
                    new LinearLayout.LayoutParams(-1, 0, 1));
        }
    }

    View landscapeTabs(PlayerUi palette) {
        return categoryTabsView(palette, true);
    }

    private HorizontalScrollView categoryTabsView(PlayerUi palette, boolean inHeader) {
        HorizontalScrollView tabs = new HorizontalScrollView(activity);
        tabs.setHorizontalScrollBarEnabled(false);
        tabs.setFillViewport(!inHeader);
        LinearLayout choices = palette.row();
        choices.setPaddingRelative(palette.dp(inHeader ? 0 : 5), 0, palette.dp(5), 0);
        for (int index = 0; index < CATEGORIES.length; index++) {
            int target = index;
            TextView tab = categoryTab(palette, UiStrings.t(CATEGORIES[index]), inHeader);
            tab.setTag("library-category-" + index);
            tab.setSelected(category == index);
            palette.click(tab, null, () -> {
                if (category != target) {
                    choices.getChildAt(category).setSelected(false);
                    category = target;
                    tab.setSelected(true);
                    if (categoryBody != null) {
                        // MainActivity remembers the current page scroll for a full rebuild.
                        View previous = categoryBody.getChildAt(0);
                        if (previous instanceof ScrollView) previous.scrollTo(0, 0);
                        categoryBody.removeAllViews();
                        renderCategory(categoryBody);
                    }
                }
                revealTab(tab);
            });
            choices.addView(tab);
        }
        tabs.addView(choices, new HorizontalScrollView.LayoutParams(-2, -2));
        View selected = choices.getChildAt(category);
        tabs.post(() -> { if (selected.isSelected()) revealTab(selected); });
        return tabs;
    }

    void render(LinearLayout content) {
        PlayerUi ui = ui();
        LinearLayout body = categoryBody = ui.stack();
        if (!activity.wide() || !activity.hasShellHeader()) {
            HorizontalScrollView tabs = categoryTabsView(ui, false);
            LinearLayout controls = ui.row();
            controls.setPaddingRelative(0, 0, ui.dp(8), 0);
            controls.addView(tabs, ui.weight());
            int manageTarget = activity.largeScreen() ? 58 : 48;
            View manage = ui.iconButton("folder", UiStrings.t("管理曲库"), this::manage);
            manage.setTag("library-manage");
            controls.addView(manage, ui.size(manageTarget, manageTarget));
            content.addView(controls);
        }

        scanMessage = ui.label("", 12, ui.muted, false);
        scanMessage.setPaddingRelative(ui.dp(17), ui.dp(4), ui.dp(17), ui.dp(4));
        content.addView(scanMessage);
        updateScanMessage();
        content.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        renderCategory(body);
    }

    private TextView categoryTab(PlayerUi palette, String name, boolean inHeader) {
        int[] selected = {android.R.attr.state_selected};
        TextView tab = palette.label(name, inHeader && !activity.largeScreen() ? 14 : 14, palette.copy, true);
        tab.setTextColor(new ColorStateList(new int[][]{selected, {}}, new int[]{palette.accent, palette.copy}));
        tab.setGravity(Gravity.CENTER);
        tab.setSingleLine(true);
        tab.setMinWidth(palette.dp(48));
        tab.setMinHeight(palette.dp(inHeader ? activity.shellControlDp() : activity.largeScreen() ? 58 : 48));

        LayerDrawable underline = new LayerDrawable(new Drawable[]{palette.box(palette.accent, 2, false)});
        underline.setLayerSize(0, palette.dp(24), palette.dp(2));
        underline.setLayerGravity(0, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        StateListDrawable background = new StateListDrawable();
        background.addState(selected, underline);
        background.addState(new int[0], new ColorDrawable(android.graphics.Color.TRANSPARENT));
        tab.setBackground(background);
        tab.setPaddingRelative(palette.dp(inHeader ? 10 : 12), palette.dp(inHeader ? 6 : 8),
                palette.dp(inHeader ? 10 : 12), palette.dp(inHeader ? 7 : 9));
        return tab;
    }

    private void revealTab(View tab) {
        tab.requestRectangleOnScreen(new Rect(0, 0, tab.getWidth(), tab.getHeight()), true);
    }

    private void renderCategory(LinearLayout content) {
        int mode=category;
        long sequence=++pageRequest;
        if(mode==CAT_FAVORITES || mode==CAT_PLAYLISTS){renderCategory(content,null);return;}
        if(!library().largeCatalog()){
            catalog=null;
            Catalog small=new Catalog(library());
            small.prepare(mode);
            renderCategory(content,small);
            return;
        }
        activity.hint(content,UiStrings.t("正在读取曲库…"));
        browse.execute(()->{
            if(sequence!=pageRequest)return;
            Catalog data=snapshot();
            if(sequence!=pageRequest)return;
            data.prepare(mode);
            activity.runOnUiThread(()->{
                if(activity.closed() || categoryBody!=content || sequence!=pageRequest)return;
                content.removeAllViews();
                renderCategory(content,data);
            });
        });
    }

    private void renderCategory(LinearLayout content,Catalog data) {
        if (category == CAT_FAVORITES) {
            favorites(content);
            return;
        }
        if (category == CAT_FOLDERS) {
            renderFolders(content, data);
            return;
        }
        if (category == CAT_TRACKS) {
            List<MusicLibrary.Track> tracks = data.tracks;
            if (tracks.isEmpty()) emptyMusic(activity.scroll(content), UiStrings.t("从设备添加文件或文件夹。"), true);
            else content.addView(list(tracks, index -> activity.playAlbumFrom(tracks.get(index)), index -> trackActions(tracks.get(index))),
                    new LinearLayout.LayoutParams(-1, 0, 1));
            return;
        }
        if (category == CAT_PLAYLISTS) {
            LinearLayout page = activity.scroll(content);
            activity.listeningHeading(page, UiStrings.t("我的歌单"), null, UiStrings.t("新建歌单"), this::newPlaylist);
            List<MusicLibrary.Playlist> lists = library().playlists();
            if (lists.isEmpty()) activity.hint(page, UiStrings.t("暂无歌单"));
            for (MusicLibrary.Playlist entry : lists) {
                playlistRow(page, entry);
            }
        } else if (category == CAT_ALBUMS) {
            List<MusicLibrary.Track> albums = data.albums;
            if (albums.isEmpty()) emptyMusic(activity.scroll(content), UiStrings.t("导入文件后，可按专辑浏览本机音乐。"), true);
            else content.addView(albumGrid(albums, data.members), new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            Map<String, Integer> counts = data.artists;
            if (counts.isEmpty()) emptyMusic(activity.scroll(content), UiStrings.t("导入的音乐可按艺人浏览。"), true);
            else content.addView(artists(counts), new LinearLayout.LayoutParams(-1, 0, 1));
        }
    }

    private static String trackFolderPath(MusicLibrary.Track track) {
        if (track == null || track.uri == null) return UiStrings.t("其他位置");
        String folder = track.coverFolder();
        if (folder == null || folder.trim().isEmpty()) {
            String raw = android.net.Uri.decode(String.valueOf(track.uri));
            int lastColon = raw.lastIndexOf(':');
            if (lastColon >= 0 && lastColon + 1 < raw.length()) {
                folder = raw.substring(lastColon + 1);
                int lastSlash = folder.lastIndexOf('/');
                if (lastSlash > 0) folder = folder.substring(0, lastSlash);
            }
        }
        if (folder == null || folder.trim().isEmpty()) return UiStrings.t("单曲导入");
        String clean = android.net.Uri.decode(folder).replace('\\', '/').replaceAll("^/+", "").replaceAll("/+$", "");
        if (clean.startsWith("com.android.externalstorage.documents")) {
            clean = clean.substring("com.android.externalstorage.documents".length()).replaceAll("^[:/]+", "");
        }
        if (clean.regionMatches(true, 0, "primary:", 0, 8)) clean = clean.substring(8);
        else if (clean.regionMatches(true, 0, "primary/", 0, 8)) clean = clean.substring(8);
        else if ("primary".equalsIgnoreCase(clean)) clean = "";
        int colon = clean.indexOf(':');
        if (colon >= 0 && colon + 1 < clean.length() && !clean.contains("://")) {
            String volume = clean.substring(0, colon);
            String rest = clean.substring(colon + 1).replaceAll("^/+", "");
            if ("primary".equalsIgnoreCase(volume)) clean = rest;
            else clean = (volume.isEmpty() ? "" : volume + "/") + rest;
        }
        clean = clean.replaceAll("^/+", "").replaceAll("/+$", "");
        return clean.isEmpty() ? UiStrings.t("内部存储") : clean;
    }

    private void renderFolders(LinearLayout content, Catalog data) {
        PlayerUi ui = ui();
        Map<String, List<MusicLibrary.Track>> map = data.byFolder;
        if (map == null || map.isEmpty()) {
            emptyMusic(activity.scroll(content), UiStrings.t("导入音乐文件夹或单曲后，可按目录结构浏览。"), true);
            return;
        }
        String prefix = currentFolder == null ? "" : currentFolder.trim();
        if (!prefix.isEmpty() && !hasFolderContent(map, prefix)) {
            prefix = "";
            currentFolder = "";
        }
        Map<String, Integer> subCounts = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, MusicLibrary.Track> subPreview = new java.util.HashMap<>();
        List<MusicLibrary.Track> directTracks = new ArrayList<>();
        List<MusicLibrary.Track> recursiveTracks = new ArrayList<>();
        for (Map.Entry<String, List<MusicLibrary.Track>> entry : map.entrySet()) {
            String path = entry.getKey();
            if (prefix.isEmpty()) {
                int slash = path.indexOf('/');
                if (slash < 0) {
                    subCounts.merge(path, entry.getValue().size(), Integer::sum);
                    subPreview.putIfAbsent(path, entry.getValue().get(0));
                } else {
                    String top = path.substring(0, slash);
                    subCounts.merge(top, entry.getValue().size(), Integer::sum);
                    subPreview.putIfAbsent(top, entry.getValue().get(0));
                }
            } else if (path.equals(prefix)) {
                directTracks.addAll(entry.getValue());
                recursiveTracks.addAll(entry.getValue());
            } else if (path.startsWith(prefix + "/")) {
                recursiveTracks.addAll(entry.getValue());
                String rest = path.substring(prefix.length() + 1);
                int slash = rest.indexOf('/');
                String childName = slash < 0 ? rest : rest.substring(0, slash);
                String childFull = prefix + "/" + childName;
                subCounts.merge(childFull, entry.getValue().size(), Integer::sum);
                subPreview.putIfAbsent(childFull, entry.getValue().get(0));
            }
        }
        if (prefix.isEmpty() && subCounts.size() == 1) {
            // If only one root folder exists, stay at root or allow clicking into it cleanly.
        }
        LinearLayout headerBar = ui.row();
        headerBar.setPaddingRelative(ui.dp(17), ui.dp(4), ui.dp(17), ui.dp(6));
        if (!prefix.isEmpty()) {
            View back = ui.iconButton("back", UiStrings.t("返回上级目录"), this::navigateFolderBack);
            headerBar.addView(back, ui.size(40, 40));
            ui.gap(headerBar, 4);
        }
        TextView pathLabel = ui.oneLine(prefix.isEmpty() ? UiStrings.t("全部文件夹") : prefix, 13, prefix.isEmpty() ? ui.muted : ui.ink, !prefix.isEmpty());
        headerBar.addView(pathLabel, ui.weight());
        List<MusicLibrary.Track> playScope = prefix.isEmpty() ? data.tracks : recursiveTracks;
        if (!playScope.isEmpty()) {
            TextView playAll = ui.pill(UiStrings.t("播放全部"), true, () -> activity.play(playScope, 0));
            headerBar.addView(playAll, ui.size(-2, -2));
        }
        content.addView(headerBar);

        ArrayList<Object> rows = new ArrayList<>();
        for (Map.Entry<String, Integer> sub : subCounts.entrySet()) {
            String full = sub.getKey();
            int slash = full.lastIndexOf('/');
            String name = slash < 0 ? full : full.substring(slash + 1);
            rows.add(new FolderEntry(name, full, sub.getValue(), subPreview.get(full)));
        }
        rows.addAll(directTracks);

        ListView list = new ListView(activity);
        list.setTag("library-folders");
        ui.focusList(list);
        list.setDivider(new ColorDrawable(ui.line));
        list.setDividerHeight(1);
        list.setPadding(ui.dp(17), 0, ui.dp(17), 0);
        list.setClipToPadding(false);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return rows.size(); }
            @Override public Object getItem(int position) { return rows.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public int getItemViewType(int position) { return rows.get(position) instanceof FolderEntry ? 0 : 1; }
            @Override public int getViewTypeCount() { return 2; }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                Object item = rows.get(position);
                if (item instanceof FolderEntry folder) {
                    LinearLayout row = ui.row();
                    row.setMinimumHeight(ui.dp(activity.largeScreen() ? 70 : 58));
                    row.setPadding(0, ui.dp(6), 0, ui.dp(6));
                    View icon = ui.icon("folder", ui.accent);
                    icon.setBackground(ui.box(ui.tint, 10, false));
                    row.addView(icon, ui.size(40, 40));
                    ui.gap(row, 12);
                    LinearLayout words = ui.stack();
                    words.addView(ui.oneLine(folder.name(), 15, ui.ink, true));
                    ui.gap(words, 3);
                    words.addView(ui.label(UiStrings.f("%1$s 首歌曲", folder.count()), 12, ui.muted, false));
                    row.addView(words, ui.weight());
                    row.addView(ui.icon("forward", ui.muted), ui.size(28, 32));
                    return row;
                }
                MusicLibrary.Track track = (MusicLibrary.Track) item;
                return row(track, true, () -> trackActions(track), false, false);
            }
        });
        list.setOnItemClickListener((parent, view, position, id) -> {
            Object item = rows.get(position);
            if (item instanceof FolderEntry folder) {
                currentFolder = folder.fullPath();
                if (categoryBody != null) {
                    categoryBody.removeAllViews();
                    renderCategory(categoryBody);
                }
            } else if (item instanceof MusicLibrary.Track track) {
                int idx = directTracks.indexOf(track);
                activity.play(directTracks, Math.max(0, idx));
            }
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            Object item = rows.get(position);
            if (item instanceof MusicLibrary.Track track) {
                trackActions(track);
                return true;
            }
            return false;
        });
        content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private static boolean hasFolderContent(Map<String, List<MusicLibrary.Track>> map, String prefix) {
        if (map.containsKey(prefix)) return true;
        for (String key : map.keySet()) if (key.startsWith(prefix + "/")) return true;
        return false;
    }

    private ListView artists(Map<String, Integer> counts) {
        PlayerUi ui = ui();
        List<String> names = new ArrayList<>(counts.keySet());
        ListView list = new ListView(activity);
        list.setTag("library-artists");
        ui.focusList(list);
        list.setPadding(ui.dp(17), 0, ui.dp(17), 0);
        list.setDivider(new ColorDrawable(ui.line)); list.setDividerHeight(1);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return names.size(); }
            @Override public Object getItem(int position) { return names.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View previous, ViewGroup parent) {
                String name = names.get(position);
                LinearLayout row = ui.row();
                boolean large = activity.largeScreen();
                row.setMinimumHeight(ui.dp(large ? 82 : 68));
                int photo = large ? 60 : 48;
                row.addView(portrait(name, photo), ui.size(photo, photo)); ui.gap(row, 13);
                LinearLayout words = ui.stack();
                words.addView(ui.oneLine(name, 16, ui.ink, true)); ui.gap(words, 4);
                words.addView(ui.label(UiStrings.f("%1$s 首歌曲", counts.get(name)), 12, ui.muted, false));
                row.addView(words, ui.weight());
                row.addView(ui.icon("forward", ui.muted), ui.size(30, 36));
                return row;
            }
        });
        list.setOnItemClickListener((parent, view, position, id) -> open(2, names.get(position), names.get(position)));
        return list;
    }

    private static List<String> artistCredits(MusicLibrary.Track track) {
        List<String> credits = ArtistPortraits.credits(track.displayArtist());
        return credits.isEmpty() ? java.util.Collections.singletonList(UiStrings.t("未知艺人")) : credits;
    }

    private ImageView portrait(String name, int size) {
        ImageView image = new ImageView(activity);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setBackground(ui().box(ui().raised, size / 2, false));
        image.setClipToOutline(true);
        image.setContentDescription(UiStrings.f("艺人头像 · %1$s", name));
        ArtistPortraits.bind(image, name);
        return image;
    }

    static int albumColumns(int contentWidthDp, boolean wide, boolean large) {
        if (!wide) return 3;
        return large ? Math.max(2, Math.min(6, (contentWidthDp - 28) / 183))
                : Math.max(2, Math.min(8, (contentWidthDp - 26) / 132));
    }

    private GridView albumGrid(List<MusicLibrary.Track> albums, Map<String, List<MusicLibrary.Track>> members) {
        PlayerUi ui = ui();
        boolean wide = activity.wide(), large = activity.largeScreen();
        int available = activity.contentWidthDp();
        int columns = albumColumns(available, wide, large);
        int gutter = large ? 16 : 8;
        int paddingH = 17;
        int paddingTop = large ? 6 : wide ? 4 : 6;
        int paddingBottom = large ? 12 : wide ? 6 : 12;
        int verticalSpacing = large ? 19 : wide ? 7 : 13;
        int titleGap = large ? 9 : wide ? 4 : 6;
        int artistGap = large ? 4 : wide ? 2 : 4;
        int textAllowance = large ? 46 : wide ? 34 : 40;
        int columnWidth = Math.max(58, (available - paddingH * 2 - (columns - 1) * gutter) / columns);
        int maxCover = large ? 206 : 150;
        if (wide) {
            int availHeight = Math.max(180, activity.contentHeightDp());
            int twoRowCover = (availHeight - paddingTop - paddingBottom - verticalSpacing) / 2 - textAllowance - (large ? 4 : 2);
            maxCover = Math.min(large ? 206 : 152, Math.max(64, twoRowCover));
        }
        int imageSide = Math.min(maxCover, columnWidth);
        GridView grid = new GridView(activity);
        grid.setTag("local-album-grid");
        ui.focusList(grid);
        grid.setNumColumns(columns);
        grid.setHorizontalSpacing(ui.dp(gutter)); grid.setVerticalSpacing(ui.dp(verticalSpacing));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setPadding(ui.dp(paddingH), ui.dp(paddingTop), ui.dp(paddingH), ui.dp(paddingBottom)); grid.setClipToPadding(false);
        grid.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return albums.size(); }
            @Override public Object getItem(int index) { return albums.get(index); }
            @Override public long getItemId(int index) { return index; }
            @Override public View getView(int index, View previous, ViewGroup parent) {
                MusicLibrary.Track track = albums.get(index);
                LinearLayout tile = ui.stack();
                LinearLayout.LayoutParams coverSize = ui.size(imageSide, imageSide);
                coverSize.gravity = Gravity.CENTER_HORIZONTAL;
                tile.addView(activity.albumArtwork(members.get(track.albumKey()), track.displayAlbum()), coverSize);
                ui.gap(tile, titleGap);
                tile.addView(ui.oneLine(track.displayAlbum(), large ? 16 : 13, ui.ink, true));
                ui.gap(tile, artistGap);
                tile.addView(ui.oneLine(track.albumArtist.isEmpty() ? track.artist : track.albumArtist, large ? 13 : 11, ui.muted, false));
                return tile;
            }
        });
        grid.setOnItemClickListener((parent, row, index, id) -> openAlbum(albums.get(index)));
        return grid;
    }

    void detail(LinearLayout content) {
        PlayerUi ui = ui();
        List<MusicLibrary.Track> tracks = detailTracks();
        boolean playlist = detailType == 4;
        boolean sideBySide = activity.wide() && activity.contentWidthDp() >= 540;
        boolean large = activity.largeScreen();
        int artSize = large ? 176 : activity.wide() ? Math.min(112, Math.max(60, activity.contentHeightDp() - 112))
                : detailType == 2 ? 96 : 101;
        LinearLayout head = sideBySide ? ui.stack() : ui.row();
        head.setPadding(ui.dp(17), ui.dp(13), ui.dp(17), ui.dp(17));
        if (detailType == 2 || !tracks.isEmpty()) {
            ImageView image = detailType == 2 ? portrait(detailKey, artSize)
                    : detailType == 0 ? activity.albumArtwork(tracks, detailTitle) : activity.artwork(tracks.get(0), false);
            head.addView(image, ui.size(artSize, artSize));
            ui.gap(head, sideBySide ? 8 : 16);
        }
        LinearLayout words = ui.stack();
        words.addView(ui.label(detailTitle, large ? 24 : activity.wide() ? 19 : 23, ui.ink, true));
        ui.gap(words, 6); words.addView(ui.label(UiStrings.f("%1$s 首", tracks.size()), 13, ui.muted, false));
        ui.gap(words, 8);
        if (!tracks.isEmpty() && detailType != 2) words.addView(ui.chip(UiStrings.t("播放全部"), true, () -> {
            if (playlist) activity.play(tracks, 0);
            else activity.playAlbumFrom(tracks.get(0));
        }));
        if (detailType == 4) {
            ui.gap(words, 5); words.addView(ui.chip(UiStrings.t("添加歌曲"), tracks.isEmpty(), () -> chooseTrackForPlaylist(detailKey)));
            ui.gap(words, 5); words.addView(ui.chip(UiStrings.t("管理歌单"), false, () -> playlistActions(detailKey, detailTitle, true)));
        } else if (detailType == 2) {
            ui.gap(words, 5); words.addView(ui.chip(UiStrings.t("艺人资料"), false, () -> activity.showArtist(detailKey)));
        } else if (detailType == 0 && !tracks.isEmpty() && !detailTitle.isEmpty()) {
            String name = detailTitle;
            ui.gap(words, 5);
            words.addView(ui.chip(UiStrings.t("专辑资料"), false, () -> activity.showAlbumMetadata(tracks.get(0))));
            ui.gap(words, 5);
            words.addView(ui.chip(UiStrings.t("继承封面"), false, () -> activity.confirm(UiStrings.t("继承专辑封面？"),
                    UiStrings.f("使用《%1$s》的专辑封面覆盖这 %2$s 首曲目的当前封面。", name, tracks.size()),
                    () -> MetadataRepository.get(activity).inheritAlbumCover(tracks, error -> {
                        if (activity.closed()) return;
                        if (error.isEmpty()) {
                            activity.localArtworkChanged();
                            activity.toast(UiStrings.t("已继承专辑封面"));
                        } else activity.toast(error);
                    }))));
        }
        head.addView(words, sideBySide ? ui.size(-1, -2) : ui.weight());
        LinearLayout trackPane = content;
        if (sideBySide) {
            LinearLayout columns = ui.row();
            columns.setTag("local-library-detail-landscape");
            ScrollView details = new ScrollView(activity);
            details.setFillViewport(false);
            details.addView(head, new ScrollView.LayoutParams(-1, -2));
            int panelWidth = Math.min(large ? 310 : 244, Math.max(180, activity.contentWidthDp() / 3));
            columns.addView(details, ui.size(panelWidth, -1));
            View divider = new View(activity);
            divider.setBackgroundColor(ui.line);
            columns.addView(divider, new LinearLayout.LayoutParams(1, -1));
            trackPane = ui.stack();
            columns.addView(trackPane, new LinearLayout.LayoutParams(0, -1, 1));
            content.addView(columns, new LinearLayout.LayoutParams(-1, 0, 1));
        } else content.addView(head);
        if (tracks.isEmpty()) activity.hint(activity.scroll(trackPane), UiStrings.t("这里暂时没有曲目。"));
        else trackPane.addView(list(tracks, i -> {
            if (playlist) activity.play(tracks, i);
            else activity.playAlbumFrom(tracks.get(i));
        }, i -> {
            if (detailType == 4) playlistTrackActions(tracks.get(i), i, tracks.size());
            else trackActions(tracks.get(i));
        }), new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private List<MusicLibrary.Track> detailTracks() {
        if (detailType == 4) return library().playlistTracks(detailKey);
        if (detailType == 0) {
            MusicLibrary.Track seed = albumTrackId == null ? null : library().trackById(albumTrackId);
            return seed == null ? java.util.Collections.emptyList() : library().albumTracks(seed);
        }
        Catalog data=catalog;
        if(detailType==2 && data!=null && data.matches(library()) && data.artists!=null)
            return new ArrayList<>(data.byArtist.getOrDefault(detailKey,java.util.Collections.emptyList()));
        List<MusicLibrary.Track> result = new ArrayList<>();
        for (MusicLibrary.Track track : library().tracks()) {
            if (detailType == 2 && artistCredits(track).contains(detailKey)) result.add(track);
        }
        return result;
    }

    void openAlbum(MusicLibrary.Track track) {
        albumTrackId = track.id;
        open(0, track.albumKey(), track.displayAlbum());
    }

    void newPlaylist() {
        playlistName(null, "", name -> open(4, library().createPlaylist(name), name));
    }

    void playlistRow(LinearLayout parent, MusicLibrary.Playlist playlist) {
        View row = activity.line(parent, "queue", playlist.name, UiStrings.f("%1$s 首", playlist.count),
                () -> open(4, playlist.id, playlist.name));
        row.setContentDescription(playlist.name);
        row.setOnLongClickListener(view -> {
                    playlistActions(playlist.id, playlist.name, false);
                    return true;
                });
    }

    void showRecent() {
        List<MusicLibrary.Track> tracks = library().recent();
        if (tracks.isEmpty()) return;
        ListView rows = list(tracks, null, null);
        int height = Math.min(510, Math.max(150, activity.getResources().getConfiguration().screenHeightDp - 140));
        rows.setLayoutParams(ui().size(-1, height));
        PlayerDialog dialog = activity.dialog().setTitle(UiStrings.t("最近播放")).setView(rows)
                .setNegativeButton(UiStrings.t("关闭"), null).create();
        rows.setOnItemClickListener((parent, row, index, id) -> {
            dialog.dismiss();
            activity.playAlbumFrom(tracks.get(index));
        });
        dialog.show();
    }

    void refreshOpenAlbum() {
        if (detailType != 0 || albumTrackId == null) return;
        MusicLibrary.Track track = library().trackById(albumTrackId);
        if (track != null) {
            detailKey = track.albumKey();
            detailTitle = track.displayAlbum();
        }
    }
    private void open(int type, String key, String title) {
        detailType = type; detailKey = key; detailTitle = title; activity.navigate(MainActivity.DETAIL);
    }
    private void emptyMusic(LinearLayout parent, String message, boolean add) {
        activity.hint(parent, message);
        if (add) parent.addView(ui().chip(UiStrings.t("添加音乐"), true, this::manage));
    }

    void manageLocalMedia() {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("本地媒体位置设置"));
        sheet.option(UiStrings.t("添加音乐文件"), "", false, () -> activity.pickAudio(MainActivity.FILES, true));
        sheet.option(UiStrings.t("授权本地音乐文件夹"), UiStrings.t("将 CUE 曲目表和整轨音频放在同一目录即可自动分轨"), false,
                () -> activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                        MainActivity.DIRECTORY));
        sheet.option(UiStrings.t("重新扫描本机曲库"), "", false, () -> { library().rescan(); activity.navigate(MainActivity.LIBRARY); });
        if (library().scanState().running) sheet.option(UiStrings.t("取消当前扫描"), "", false, () -> library().cancelScan());
        sheet.present();
    }

    void manageStreaming() {
        network.chooseStreaming();
    }

    void manageCloudStorage() {
        network.chooseCloudStorage();
    }

    void manage() {
        PlayerSheet sheet = new PlayerSheet(activity, UiStrings.t("管理曲库"));
        sheet.option(UiStrings.t("添加音乐文件"), "", false, () -> activity.pickAudio(MainActivity.FILES, true));
        sheet.option(UiStrings.t("授权新的音乐文件夹"), UiStrings.t("将 CUE 曲目表和整轨音频放在同一目录即可自动分轨"), false,
                () -> activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                        MainActivity.DIRECTORY));
        sheet.option(UiStrings.t("添加网络目录"), UiStrings.t("百度网盘、Emby、Navidrome、SMB 和 WebDAV"), false, network::choose);
        sheet.option(UiStrings.t("已添加的网络目录"), "", false, network::saved);
        sheet.option(UiStrings.t("重新扫描曲库"), "", false, () -> { library().rescan(); activity.navigate(MainActivity.LIBRARY); });
        if (library().scanState().running) sheet.option(UiStrings.t("取消当前扫描"), "", false, () -> library().cancelScan());
        sheet.present();
    }

    void search() {
        PlayerUi ui = ui();
        LinearLayout sheet = ui.stack(); sheet.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        EditText input = ui.input(UiStrings.t("输入歌曲、专辑或艺人"));
        input.setSingleLine(true); input.setHint(UiStrings.t("输入歌曲、专辑或艺人")); input.setContentDescription(UiStrings.t("搜索音乐"));
        sheet.addView(input, ui.size(-1, -2));
        TextView status = ui.label("", 12, ui.muted, false); sheet.addView(status);
        ArrayList<MusicLibrary.Track> result = new ArrayList<>();
        ListView rows = list(result, null, index -> trackActions(result.get(index)));
        int height = Math.min(285, Math.max(100, activity.getResources().getConfiguration().screenHeightDp / 2));
        sheet.addView(rows, ui.size(-1, height));
        PlayerDialog dialog = activity.dialog().setTitle(UiStrings.t("搜索音乐")).setView(sheet).setNegativeButton(UiStrings.t("关闭"), null).create();
        rows.setOnItemClickListener((parent, view, index, id) -> {
            if (index < result.size()) activity.playAlbumFrom(result.get(index)); dialog.dismiss();
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                String query = value.toString().trim().toLowerCase(Locale.ROOT);
                result.clear();
                long request=++searchRequest;
                status.setText(query.isEmpty() ? "" : UiStrings.t("正在搜索…"));
                ((BaseAdapter) rows.getAdapter()).notifyDataSetChanged();
                if(query.isEmpty() || activity.closed())return;
                browse.execute(()->{
                    if(searchRequest!=request)return;
                    List<MusicLibrary.Track> matches=new ArrayList<>();
                    for(var track:snapshot().tracks){
                        if(searchRequest!=request)return;
                        String text=(track.title+" "+track.artist+" "+track.album+" "+track.sourceName).toLowerCase(Locale.ROOT);
                        if(text.contains(query))matches.add(track);
                    }
                    activity.runOnUiThread(()->{
                        if(activity.closed()||!dialog.isShowing()||searchRequest!=request)return;
                        result.addAll(matches);
                        status.setText(result.isEmpty()?UiStrings.t("没有匹配的歌曲。"):UiStrings.f("%1$s 首",result.size()));
                        ((BaseAdapter)rows.getAdapter()).notifyDataSetChanged();
                    });
                });
            }
            @Override public void afterTextChanged(Editable value) {}
        });
        dialog.show();
    }

    void trackActions(MusicLibrary.Track track) {
        trackActions(track, () -> !activity.closed() && !activity.remoteMode());
    }

    void trackActions(MusicLibrary.Track track, BooleanSupplier valid) {
        boolean favorite = library().isFavorite(track.id);
        String[] options = {favorite ? UiStrings.t("取消收藏") : UiStrings.t("收藏歌曲"), UiStrings.t("加入歌单"),
                UiStrings.t("更换本曲封面"), UiStrings.t("更换歌词"), UiStrings.t("查看专辑"), UiStrings.t("歌词"),
                UiStrings.t("曲目信息"), UiStrings.t("艺人资料"), UiStrings.t("从本机曲库移除")};
        if (NetworkMusicSource.owns(activity,track.uri)) {
            options=java.util.Arrays.copyOf(options,10);
            options[9]=UiStrings.t("离线缓存");
        }
        int reading = options.length;
        options = java.util.Arrays.copyOf(options, reading+1);
        options[reading] = "歌词读音与繁简";
        int extra = options.length;
        options = java.util.Arrays.copyOf(options, extra + (activity.castActive() ? 1 : 4));
        options[extra] = UiStrings.t("歌词字号与同步");
        if (options.length > extra + 1) {
            options[extra + 1] = UiStrings.t("下一首播放");
            options[extra + 2] = UiStrings.t("加入播放队列");
            options[extra + 3] = UiStrings.t("播放队列");
        }
        activity.dialog().setTitle(track.title).setItems(options, (dialog, index) -> {
            if (index == reading) { if (valid.getAsBoolean()) activity.lyricReading(track); return; }
            if (index >= extra) {
                if (!valid.getAsBoolean()) return;
                if (index == extra) { activity.adjustLyrics(track); return; }
                PlaybackService p = activity.outputService();
                if (p == null || activity.castActive()) return;
                if (index == extra + 3) { localQueue(-1); return; }
                if (index == extra + 1) p.playNext(track); else p.enqueue(track);
                activity.toast(UiStrings.t("已加入播放队列"));
                return;
            }
            switch (index) {
                case 0: library().toggleFavorite(track.id); break;
                case 1: addToPlaylist(track); break;
                case 2: activity.chooseLocalCover(track, false, valid); break;
                case 3:
                    if (valid.getAsBoolean()) activity.chooseLocalLyrics(track, valid, () -> {
                        PlaybackService player = activity.outputService();
                        if (player != null) player.reloadPlaybackLyrics(track.id);
                    });
                    break;
                case 4: openAlbum(track); break;
                case 5: activity.showLyrics(track); break;
                case 6: activity.showTrackMetadata(track); break;
                case 7: activity.showArtist(track.displayArtist()); break;
                case 9: network.offline(track); break;
                default: activity.confirm(UiStrings.t("从本机曲库移除"), UiStrings.t("保留设备上的原始文件。"), () -> library().removeTrack(track.id));
            }
        }).show();
    }

    void localQueue(int focus) {
        PlaybackService p = activity.outputService();
        if (p == null || activity.closed() || activity.remoteMode() || activity.castActive()) return;
        PlaybackService.State s = p.state();
        if (s.queue.isEmpty()) { activity.toast(UiStrings.t("播放队列为空")); return; }
        BooleanSupplier current = () -> {
            if (p != activity.outputService() || activity.closed() || activity.remoteMode() || activity.castActive()) return false;
            PlaybackService.State now = p.state();
            if (now.queue == s.queue && now.index == s.index) return true;
            activity.toast(UiStrings.t("队列已变化，请重新选择"));
            localQueue(-1);
            return false;
        };
        PlayerDialog[] pane = new PlayerDialog[1];
        ListView rows = list(s.queue, i -> {
            pane[0].dismiss();
            if (current.getAsBoolean()) activity.playLocalQueueItem(i);
        }, i -> {
            pane[0].dismiss();
            if (!current.getAsBoolean()) return;
            String[] edits = {UiStrings.t("上移"), UiStrings.t("下移"), UiStrings.t("移到开头"), UiStrings.t("移到末尾"),
                    UiStrings.t("从队列移除")};
            activity.dialog().setTitle(s.queue.get(i).title).setItems(edits, (d, which) -> {
                if (!current.getAsBoolean()) return;
                if (which == 4) {
                    Runnable remove = () -> {
                        if (current.getAsBoolean()) { p.removeQueueItem(i); localQueue(i); }
                    };
                    if (i == s.index) activity.confirm(edits[4], UiStrings.t("将结束当前曲目的播放。"), remove);
                    else remove.run();
                } else {
                    int to = which == 0 ? Math.max(0,i-1) : which == 1 ? Math.min(i+1,s.queue.size()-1)
                            : which == 2 ? 0 : s.queue.size()-1;
                    p.moveQueueItem(i, to);
                    localQueue(to);
                }
            }).setNegativeButton(UiStrings.t("返回"), (d, ignored) -> localQueue(i)).show();
        }, s.index);
        pane[0] = activity.dialog().setTitle(UiStrings.t("播放队列") + " · " + s.queue.size()).setView(rows)
                .setNeutralButton(UiStrings.t("清空队列"), (d, ignored) -> activity.confirm(UiStrings.t("清空队列"),
                        UiStrings.t("停止播放并清空本机队列，保留歌曲和歌单。"), () -> {
                            if (current.getAsBoolean()) p.clearQueue();
                        }))
                .setPositiveButton(UiStrings.t("关闭"), null).show();
        rows.setSelection(Math.min(focus < 0 ? s.index : focus, s.queue.size()-1));
    }

    void addToPlaylist(MusicLibrary.Track track) {
        List<MusicLibrary.Playlist> lists = library().playlists();
        List<String> labels = new ArrayList<>();
        for (MusicLibrary.Playlist list : lists) labels.add(list.name);
        labels.add(UiStrings.t("新建歌单"));
        activity.dialog().setTitle(UiStrings.t("加入歌单")).setItems(labels.toArray(new String[0]), (dialog, index) -> {
            if (index < lists.size()) {
                addTrack(lists.get(index).id, track);
            } else playlistName(null, "", name -> {
                library().createPlaylistWithTrack(name, track.id);
                activity.toast(UiStrings.t("已新建歌单并添加歌曲"));
            });
        }).show();
    }

    private void addTrack(String playlist, MusicLibrary.Track track) {
        activity.toast(library().addToPlaylist(playlist, track.id) ? UiStrings.t("已加入歌单") : UiStrings.t("歌曲已在歌单中，或曲目不可用"));
    }

    private void chooseTrackForPlaylist(String playlist) {
        new PlaylistTrackPicker(activity, library(), playlist).show();
    }

    private void playlistName(String id, String previous, Consumer<String> action) {
        EditText name = ui().input(UiStrings.t("歌单名称")); name.setText(previous);
        PlayerDialog dialog = activity.dialog().setTitle(id == null ? UiStrings.t("新建歌单") : UiStrings.t("重命名歌单"))
                .setView(name).setPositiveButton(UiStrings.t("保存"), null).setNegativeButton(UiStrings.t("取消"), null).create();
        dialog.setOnShowListener(d -> dialog.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = name.getText().toString().trim();
            if (value.isEmpty()) { ui().inputError(name, UiStrings.t("请输入歌单名称")); return; }
            try { action.accept(value); dialog.dismiss(); }
            catch (RuntimeException error) { ui().inputError(name, MainActivity.message(error)); }
        }));
        dialog.show();
    }

    private void playlistActions(String id, String name, boolean fromDetail) {
        activity.dialog().setTitle(name).setItems(new String[]{UiStrings.t("重命名"), UiStrings.t("删除歌单")}, (dialog, choice) -> {
            if (choice == 0) {
                playlistName(id, name, next -> {
                    library().renamePlaylist(id, next);
                    if (fromDetail && detailType == 4 && id.equals(detailKey)) detailTitle = next;
                });
            } else {
                activity.confirm(UiStrings.t("删除歌单"), UiStrings.t("原始音乐文件会保留。"), () -> {
                    library().deletePlaylist(id);
                    if (fromDetail && detailType == 4 && id.equals(detailKey)) activity.onBackPressed();
                });
            }
        }).show();
    }

    private void playlistTrackActions(MusicLibrary.Track track, int index, int size) {
        List<String> options = new ArrayList<>();
        if (index > 0) options.add(UiStrings.t("上移"));
        if (index + 1 < size) options.add(UiStrings.t("下移"));
        options.add(UiStrings.t("从歌单移除")); options.add(UiStrings.t("歌曲选项"));
        activity.dialog().setTitle(track.title).setItems(options.toArray(new String[0]), (dialog, action) -> {
            switch (options.get(action)) {
                case "上移": library().moveInPlaylist(detailKey, index, index - 1); break;
                case "下移": library().moveInPlaylist(detailKey, index, index + 1); break;
                case "从歌单移除": library().removeFromPlaylist(detailKey, track.id); break;
                default: trackActions(track);
            }
        }).show();
    }

    ListView list(List<MusicLibrary.Track> tracks, IntConsumer selected, IntConsumer more) {
        return list(tracks, selected, more, -1);
    }

    ListView list(List<MusicLibrary.Track> tracks, IntConsumer selected, IntConsumer more, int queueIndex) {
        PlayerUi ui = ui();
        ListView list = new ListView(activity);
        list.setTag("library-tracks");
        ui.focusList(list);
        list.setDivider(new ColorDrawable(ui.line)); list.setDividerHeight(1);
        list.setPadding(ui.dp(17), 0, ui.dp(17), 0); list.setClipToPadding(false);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return tracks.size(); }
            @Override public Object getItem(int index) { return tracks.get(index); }
            @Override public long getItemId(int index) { return index; }
            @Override public View getView(int index, View previous, ViewGroup parent) {
                return row(tracks.get(index), true, more == null ? null : () -> more.accept(index), queueIndex >= 0, index == queueIndex);
            }
        });
        if (selected != null) list.setOnItemClickListener((parent, view, index, id) -> selected.accept(index));
        if (more != null) {
            list.setOnItemLongClickListener((parent, view, index, id) -> {
                more.accept(index); return true;
            });
            list.setOnKeyListener((view, keyCode, event) -> {
                if (keyCode != android.view.KeyEvent.KEYCODE_MENU || event.getAction() != android.view.KeyEvent.ACTION_UP)
                    return false;
                int index = list.getSelectedItemPosition();
                if (index < 0 || index >= tracks.size()) return false;
                more.accept(index);
                return true;
            });
        }
        return list;
    }

    View row(MusicLibrary.Track track, boolean compact, Runnable more) {
        return row(track, compact, more, false, false);
    }

    private View row(MusicLibrary.Track track, boolean compact, Runnable more, boolean queued, boolean active) {
        PlayerUi ui = ui();
        boolean large = activity.largeScreen();
        LinearLayout row = ui.row(); row.setMinimumHeight(ui.dp(large ? 72 : compact ? 58 : 55));
        row.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        int photo = large ? 50 : 40;
        row.addView(activity.artwork(track, false), ui.size(photo, photo)); ui.gap(row, large ? 14 : 10);
        boolean spread = compact && activity.wide() && activity.contentWidthDp() >= 660;
        LinearLayout words = spread ? ui.row() : ui.stack();
        MusicLibrary.Track current = activity.current();
        boolean currentRow = queued ? active : current != null && current.id.equals(track.id);
        TextView title = ui.oneLine((queued && active ? "● " : "") + track.title, large ? 17 : 14, currentRow ? ui.accent : ui.ink, true);
        words.addView(title, spread ? new LinearLayout.LayoutParams(0, -2, 3) : ui.size(-1, -2));
        String credit = MainActivity.credit(track);
        if (track.isCueTrack()) {
            String number = String.format(Locale.ROOT, "CUE %02d", track.trackNumber);
            credit = credit.isEmpty() ? number : number + " · " + credit;
        }
        ui.gap(words, spread ? 12 : 4);
        TextView credits = ui.oneLine(credit, large ? 13 : 11, ui.muted, false);
        words.addView(credits, spread ? new LinearLayout.LayoutParams(0, -2, 2) : ui.size(-1, -2));
        row.addView(words, ui.weight());
        if (track.durationMs > 0) {
            TextView length = ui.label(MainActivity.time(track.durationMs), 11, ui.muted, false); length.setTypeface(Typeface.MONOSPACE);
            row.addView(length);
        }
        if (!queued && compact && more != null) {
            boolean marked = library().isFavorite(track.id);
            int heartColor = 0xffd96066;
            PlayerUi.Icon heart = ui.icon(marked ? "heartFill" : "heart", marked ? heartColor : ui.copy);
            ui.click(heart, (marked ? UiStrings.t("取消喜欢 · ") : UiStrings.t("喜欢 · ")) + track.title, () -> {
                boolean next = library().toggleFavorite(track.id);
                heart.change(next ? "heartFill" : "heart", next ? heartColor : ui.copy);
                heart.setContentDescription((next ? UiStrings.t("取消喜欢 · ") : UiStrings.t("喜欢 · ")) + track.title);
            });
            heart.setFocusable(false);
            row.addView(heart, ui.size(large ? 54 : 42, large ? 60 : 48));
        }
        if (more != null) {
            View extra = ui.iconButton("more", UiStrings.f("曲目选项 · %1$s", track.title), more); extra.setFocusable(false);
            row.addView(extra, ui.size(large ? 54 : 42, large ? 60 : 48));
        }
        return row;
    }

    void tiles(LinearLayout parent, List<MusicLibrary.Track> items, int columns, boolean album, Consumer<MusicLibrary.Track> selected) {
        PlayerUi ui = ui();
        LinearLayout row = ui.row(); row.setGravity(Gravity.TOP);
        int width = activity.getResources().getConfiguration().screenWidthDp;
        int cap = activity.wide() && !album ? Math.min(106, Math.max(52, (width - 140) / 7))
                : Math.min(150, Math.max(55, (width - (activity.wide() ? 140 : 54)) / columns));
        for (int index = 0; index < columns; index++) {
            if (index > 0) ui.gap(row, 8);
            LinearLayout tile = ui.stack(); row.addView(tile, ui.weight());
            if (index >= items.size()) continue;
            MusicLibrary.Track track = items.get(index);
            tile.addView(activity.artwork(track, false), ui.size(-1, cap));
            ui.gap(tile, 5); tile.addView(ui.oneLine(album ? track.album : track.title, 13, ui.ink, true));
            String artist = album && !track.albumArtist.isEmpty() ? track.albumArtist : track.displayArtist();
            ui.gap(tile, 3); tile.addView(ui.oneLine(artist, 11, ui.muted, false));
            ui.click(tile, album ? track.album : track.title, () -> selected.accept(track));
        }
        parent.addView(row);
    }
}
