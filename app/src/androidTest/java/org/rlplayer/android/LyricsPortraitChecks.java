package org.rlplayer.android;

import android.app.Instrumentation;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ListView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Callable;

final class LyricsPortraitChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        require(ArtistPortraits.credits("陈彼得/游戏科学/8082Audio").size() == 3, "split independent Chinese collaborators");
        require(ArtistPortraits.credits("AC/DC").equals(Arrays.asList("AC/DC"))
                && ArtistPortraits.credits("AC/DC / 陈彼得").equals(Arrays.asList("AC/DC", "陈彼得")), "preserve a legal slash in a band name");
        require(MetadataLocalLyrics.rank("real name", "track tag", "Real Name.LRC")
                > MetadataLocalLyrics.rank("real name", "track tag", "Track Tag.LRC"), "real filename sidecar takes precedence");
        require(MetadataLocalLyrics.rank("x", "track tag", "another.lrc") == 0, "avoid another track's sidecar");
        MetadataProvider instrumental = new MetadataProvider((url, limit) -> {
            if (url.contains("/api/get")) return bytes(new JSONObject()
                    .put("trackName", "Instrumental track").put("artistName", "Test performer").put("albumName", "Test album")
                    .put("duration", 120).put("instrumental", true));
            if (url.contains("lrclib.net/api/search")) return bytes(new JSONArray());
            if (url.contains(MetadataQqLyrics.CATALOG_PATH)) return MetadataChecks.emptyQqCatalog();
            return null;
        });
        MetadataProvider.Hit pure = instrumental.lyrics("Instrumental track", "Test performer", "Test album", 120000);
        require(pure != null && pure.instrumental && pure.text.isEmpty(), "only explicitly confirmed instrumentals get that status");
        AtomicInteger networks = new AtomicInteger();
        MetadataProvider provider = new MetadataProvider((url, limit) -> {
            networks.incrementAndGet();
            if (url.contains(MetadataQqLyrics.CATALOG_PATH)) return MetadataChecks.emptyQqCatalog();
            if (url.contains("/api/get")) return null;
            if (url.contains("lrclib.net/api/search")) {
                require(url.contains("artist_name=%E9%99%88%E5%BD%BC%E5%BE%97"), "multi-credit searches the verified main performer");
                return bytes(new JSONArray()
                        .put(lyric("陈彼得", "不由己 (现场版)", 284, "wrong performance"))
                        .put(lyric("Other singer", "不由己", 284, "wrong artist"))
                        .put(lyric("陈彼得", "不由己（《黑神话：悟空》火焰山片尾曲）（Destiny）", 284, "first\nsecond")));
            }
            if (url.contains("music.163.com/api/search/get")) return bytes(new JSONObject().put("code", 200));
            throw new IOException("unexpected source " + url);
        });
        String storage = "lyric-portrait-check-" + UUID.randomUUID();
        MetadataRepository repository = new MetadataRepository(context, provider, storage);
        MusicLibrary.Track track = new MusicLibrary.Track(storage,
                Uri.fromFile(new File(context.getCacheDir(), storage + ".wav")), "不由己", "陈彼得/游戏科学/8082Audio",
                "《黑神话：悟空》游戏音乐精选集", 284408, 44100, 16, "audio/wav", null);
        android.util.AtomicFile bound = MetadataLocalLyrics.boundFile(context, track);
        try {
            File parent = bound.getBaseFile().getParentFile();
            require(parent.isDirectory() || parent.mkdirs(), "private lyric fixture parent");
            FileOutputStream out = bound.startWrite();
            out.write("\uFEFF[offset:100]\n[00:01.50]本地手动覆盖\n[00:04.50]下一句".getBytes(StandardCharsets.UTF_8));
            bound.finishWrite(out);
            MetadataRepository.TrackResult local = lyrics(repository, track, true);
            require(local.lyricsSource.equals(MetadataLocalLyrics.BOUND) && local.lyrics.timed
                    && local.lyrics.active(1400) == 0 && networks.get() == 0, "manual local overrides automatic and explicit network lookup");
            bound.delete();
            MetadataRepository.TrackResult remote = lyrics(repository, track, false);
            require(remote.lyricsSource.equals(MetadataProvider.LRCLIB) && !remote.lyrics.timed
                    && remote.lyrics.lines.get(0).text.equals("first"), "exact duration/credit/album; plain stays plain");
            int before = networks.get();
            require(lyrics(repository, track, false).lyrics != null && networks.get() == before, "offline cache reused");
        } finally {
            bound.delete();
            cleanup(context, storage);
        }
        return "LYRICS_PORTRAITS_PASS hand-bound first; sidecar precedence; exact multi-artist runtime match; instrumental and plain modes remain distinct; online cache reused";
    }

    static String live(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        String storage = "lyric-portrait-live-" + UUID.randomUUID();
        MetadataRepository repository = new MetadataRepository(app, new MetadataProvider(MetadataProvider::fetch), storage);
        StringBuilder report = new StringBuilder("LYRICS_PORTRAITS_TF");
        try {
            for (String title : new String[]{"不由己", "恋文", "Hotel California"}) {
                MusicLibrary.Track selected = null;
                for (MusicLibrary.Track track : MusicLibrary.get(app).tracks()) {
                    if (titleMatches(track, title)) { selected = track; break; }
                }
                if (selected == null) { report.append("\n").append(title).append(" | 实际曲库未找到"); continue; }
                MetadataRepository.TrackResult data = lyrics(repository, selected, true);
                if (data == null) { report.append("\n").append(selected.title).append(" | 查询超时"); continue; }
                report.append("\n").append(selected.title).append(" | ").append(selected.durationMs).append("ms | ");
                if (data.lyrics == null) report.append(data.message);
                else report.append(data.lyricsSource).append(data.lyrics.timed ? " 同步" : " 纯文本")
                        .append(" lines=").append(data.lyrics.lines.size());
            }
            for (String artist : new String[]{"陈彼得", "やなぎなぎ", "Eagles"}) {
                CountDownLatch ready = new CountDownLatch(1);
                AtomicReference<MetadataRepository.ArtistResult> result = new AtomicReference<>();
                MetadataRepository.Request request = repository.lookupArtist(artist, true, value -> { result.set(value); ready.countDown(); });
                if (!ready.await(35, TimeUnit.SECONDS)) request.cancel();
                MetadataRepository.ArtistResult value = result.get();
                report.append("\n").append(artist).append(" | ");
                if (value == null) report.append("查询超时");
                else if (value.image == null) report.append(value.message);
                else try (InputStream input = app.getContentResolver().openInputStream(value.image)) {
                    Bitmap image = input == null ? null : BitmapFactory.decodeStream(input);
                    if (image == null) report.append("已下载但图像无法解码");
                    else try {
                        report.append("真人/团体条目独立图像 ")
                                .append(image.getWidth()).append("×").append(image.getHeight())
                                .append(" bio=").append(!value.description.isEmpty());
                    } finally { image.recycle(); }
                }
            }
            return report.toString();
        } finally { cleanup(app, storage); }
    }

    static String artist(Instrumentation test, String name, boolean catalogueOnly) throws Exception {
        Context app = test.getTargetContext();
        long expected = switch (name) {
            case "Duca" -> 16260;
            case "ZARD" -> 18349;
            case "Eagles" -> 91725;
            case "陈彼得" -> 2168;
            case "Czech National Symphony Orchestra" -> 149442;
            default -> 0;
        };
        String title = switch (name) {
            case "Duca" -> "たいせつなきみのために、ぼくにできるいちばんのこと (Live)";
            case "ZARD" -> "負けないで";
            case "陈彼得" -> "不由己";
            case "Eagles" -> "Hotel California";
            case "Czech National Symphony Orchestra" -> "Ma Vlast: II. Vltava";
            case "Libor Pešek" -> "Vltava";
            default -> "";
        };
        require(expected > 0 || !title.isEmpty(), "选择交接验收范围内的艺人");
        boolean knownQq = name.equals("Duca") || name.equals("ZARD");
        MusicLibrary.Track anchor = new MusicLibrary.Track("portrait-" + UUID.randomUUID(),
                Uri.parse("file:///portrait-anchor.wav"), title, name, "", 180000, 44100, 16, "audio/wav", null);
        String storage = "portrait-proof-" + UUID.randomUUID();
        java.util.List<String> endpoints = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.atomic.AtomicBoolean credited = new java.util.concurrent.atomic.AtomicBoolean();
        MetadataRepository repository = new MetadataRepository(app, new MetadataProvider((url, limit) -> {
            java.net.URL target = new java.net.URL(url);
            if (target.getPath().equals("/api/search/get") && target.getQuery().contains("&type=1&")) credited.set(true);
            try {
                byte[] payload = MetadataProvider.fetch(url, limit);
                endpoints.add(target.getHost() + target.getPath() + ":" + (payload == null ? "empty" : payload.length));
                return payload;
            } catch (Exception failure) {
                endpoints.add(target.getHost() + target.getPath() + ":" + failure.getClass().getSimpleName());
                throw failure;
            }
        }), storage);
        try {
            CountDownLatch ready = new CountDownLatch(1);
            AtomicReference<MetadataRepository.ArtistResult> found = new AtomicReference<>();
            MetadataRepository.Request lookup = repository.lookupArtist(name, true, anchor, value -> { found.set(value); ready.countDown(); });
            if (!ready.await(45, TimeUnit.SECONDS)) lookup.cancel();
            MetadataRepository.ArtistResult result = found.get();
            require(result != null && result.image != null, name + " 真人头像失败 " + (result == null ? "超时" : result.message) + " " + endpoints);
            boolean usedQq = result.source.equals("artist-catalogue");
            if (catalogueOnly) require(MetadataChina.SOURCE.equals(result.source) && credited.get()
                    && result.sourceUrl.endsWith("id=" + expected), "指定目录使用曲目信用与资料 ID " + result.sourceUrl);
            require(usedQq && knownQq || expected > 0 && result.sourceUrl.endsWith("id=" + expected)
                            || !catalogueOnly && result.source.startsWith("Wikipedia"),
                    "可信独立艺人实体 " + result.sourceUrl);
            Bitmap bitmap;
            try (InputStream input = app.getContentResolver().openInputStream(result.image)) {
                bitmap = input == null ? null : BitmapFactory.decodeStream(input);
            }
            require(bitmap != null, "独立头像缓存解码 " + endpoints);
            try {
                require(usedQq ? bitmap.getWidth() == 300 && bitmap.getHeight() == 300
                        : bitmap.getWidth() > 100 && bitmap.getHeight() > 100, "独立头像尺寸");
                return "ARTIST_PORTRAIT_PASS " + name + " source=" + result.source + " page=" + result.sourceUrl
                        + " bitmap=" + bitmap.getWidth() + "×" + bitmap.getHeight() + " credit=" + credited.get() + " endpoints=" + endpoints;
            } finally { bitmap.recycle(); }
        } finally { cleanup(app, storage); }
    }

    static String artistUi(Instrumentation test, String name) throws Exception {
        Context app = test.getTargetContext();
        MusicLibrary.Track selected = null;
        for (MusicLibrary.Track track : MusicLibrary.get(app).tracks()) {
            if (ArtistPortraits.credits(track.displayArtist()).contains(name)) { selected = track; break; }
        }
        require(selected != null, "真实曲库包含 " + name);
        MusicLibrary.Track track = selected;
        String storage = "portrait-ui-" + UUID.randomUUID();
        java.util.List<String> endpoints = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        String mid = "002OUIDk2T63l5", base = track.title.replaceFirst("(?i)\\s*\\(live\\)$", "");
        byte[] portrait = portraitJpeg();
        MetadataRepository original = MetadataRepository.get(app);
        MetadataRepository isolated = new MetadataRepository(app, new MetadataProvider((url, limit) -> {
            String query = java.net.URLDecoder.decode(url, StandardCharsets.UTF_8);
            if (url.contains("u.y.qq.com")) {
                endpoints.add(query.contains("\"search_type\":0") ? "verified-song" : "verified-singer");
                if (query.contains("\"search_type\":0")) {
                    JSONArray songs = new JSONArray();
                    if (query.contains(base)) songs.put(new JSONObject().put("name", base).put("singer", new JSONArray()
                            .put(new JSONObject().put("name", name).put("mid", mid).put("id", 18).put("uin", 0))));
                    return bytes(new JSONObject().put("req", new JSONObject().put("code", 0).put("data", new JSONObject()
                            .put("body", new JSONObject().put("song", new JSONObject().put("list", songs))))));
                }
                JSONArray singers = new JSONArray();
                if (query.contains(name)) singers.put(new JSONObject().put("singerName", name).put("singerMID", mid)
                        .put("singerPic", "https://y.gtimg.cn/music/photo_new/T001R300x300M000" + mid + ".jpg"));
                return bytes(new JSONObject().put("req", new JSONObject().put("code", 0).put("data", new JSONObject()
                        .put("body", new JSONObject().put("singer", new JSONObject().put("list", singers))))));
            }
            if (url.contains("y.gtimg.cn")) return portrait;
            if (url.contains("wikipedia.org")) return bytes(new JSONObject().put("query", new JSONObject().put("pages", new JSONArray())));
            if (url.contains("musicbrainz.org")) return bytes(new JSONObject().put("count", 0).put("artists", new JSONArray()));
            return null;
        }), storage);
        java.lang.reflect.Field instance = MetadataRepository.class.getDeclaredField("instance");
        instance.setAccessible(true);
        MainActivity activity = null;
        boolean swapped = false;
        try {
            instance.set(null, isolated);
            swapped = true;
            activity = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            MainActivity screen = activity;
            test.runOnMainSync(() -> {
                screen.navigate(MainActivity.LIBRARY);
                if (!ExperienceUiChecks.clickMain(screen, "艺人")) throw new AssertionError("打开艺人列表");
            });
            ListView list = main(test, () -> artistList(screen.getWindow().getDecorView(), name));
            require(list != null, "艺人列表包含 " + name);
            int row = artistRow(list, name);
            test.runOnMainSync(() -> list.setSelection(row));
            try {
                waitFor(() -> main(test, () -> {
                    MetadataRepository.ArtistResult cached = isolated.cachedArtist(name);
                    return cached.image != null && cached.source.equals("artist-catalogue") && visiblePortrait(list, cached.image) != null;
                }), "艺人列表通过真实曲库曲名自动补图");
            } catch (AssertionError failure) {
                MetadataRepository.ArtistResult cached = isolated.cachedArtist(name);
                throw new AssertionError(failure.getMessage() + " track=" + track.title + " source=" + cached.source
                        + " cached=" + (cached.image != null) + " endpoints=" + endpoints + " screen="
                        + capture(test, app, "duca-artist-list-debug"), failure);
            }
            String listImage = capture(test, app, "duca-artist-list-qq");
            test.runOnMainSync(() -> {
                int index = row - list.getFirstVisiblePosition();
                View selectedRow = index < 0 ? null : list.getChildAt(index);
                if (selectedRow == null || !list.performItemClick(selectedRow, row, list.getItemIdAtPosition(row)))
                    throw new AssertionError("打开艺人作品");
            });
            waitFor(() -> main(test, () -> ExperienceUiChecks.clickMain(screen, "艺人资料")), "打开列表艺人详情");
            String detailImage = capture(test, app, "duca-artist-detail-qq");
            test.runOnMainSync(() -> {
                try {
                    MetadataPanel panel = (MetadataPanel) reflected(screen, "metadataPanel");
                    panel.close();
                    screen.showTrackMetadata(track);
                } catch (Exception error) { throw new AssertionError(error); }
            });
            waitFor(() -> ExperienceUiChecks.has(test, "曲目资料"), "当前曲目资料弹层");
            String metadataImage = capture(test, app, "duca-track-metadata-qq");
            try { ExperienceUiChecks.selectSheetOption(test, "艺人"); }
            catch (AssertionError failure) {
                throw new AssertionError(failure.getMessage() + " screen=" + capture(test, app, "duca-current-track-debug"), failure);
            }
            MetadataPanel panel = (MetadataPanel) reflected(activity, "metadataPanel");
            waitFor(() -> main(test, () -> {
                Object sheet = reflected(panel, "sheet");
                if (sheet == null) return false;
                Dialog dialog = (Dialog) reflected(sheet, "dialog");
                return dialog.isShowing() && visiblePortrait(dialog.getWindow().getDecorView(), isolated.cachedArtist(name, track).image) != null;
            }), "当前曲目资料入口显示独立头像");
            String trackImage = capture(test, app, "duca-current-track-artist-qq");
            return "ARTIST_UI_PASS " + name + " track=" + track.title + " source=" + isolated.cachedArtist(name, track).source
                    + " fixture=verified-local-track-credit"
                    + "\nARTIST_LIST_SCREEN=" + listImage + "\nARTIST_DETAIL_SCREEN=" + detailImage
                    + "\nTRACK_METADATA_SCREEN=" + metadataImage + "\nCURRENT_TRACK_ARTIST_SCREEN=" + trackImage;
        } finally {
            if (activity != null) {
                MainActivity screen = activity;
                test.runOnMainSync(screen::finish);
                test.waitForIdleSync();
            }
            if (swapped) instance.set(null, original);
            cleanup(app, storage);
        }
    }

    static String saf(Instrumentation test) throws Exception {
        Context app = test.getTargetContext();
        Uri tree = FixtureDocuments.lyricTree();
        boolean already = app.getContentResolver().getPersistedUriPermissions().stream()
                .anyMatch(permission -> tree.equals(permission.getUri()) && permission.isReadPermission());
        try (InputStream launch = new ParcelFileDescriptor.AutoCloseInputStream(test.getUiAutomation().executeShellCommand(
                "am start -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity --ez lyrics_only true"))) {
            while (launch.read() != -1) { /* Wait for the fixture provider grant. */ }
        }
        int grant = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        waitFor(() -> app.checkUriPermission(tree, android.os.Process.myPid(), android.os.Process.myUid(), grant)
                == android.content.pm.PackageManager.PERMISSION_GRANTED, "同目录歌词 SAF 测试授权");
        if (!already) app.getContentResolver().takePersistableUriPermission(tree, grant);
        String storage = "lyric-saf-proof-" + UUID.randomUUID();
        try {
            AtomicInteger networks = new AtomicInteger();
            MetadataRepository repository = new MetadataRepository(app, new MetadataProvider((url, limit) -> {
                networks.incrementAndGet(); throw new IOException("local lyric must bypass network");
            }), storage);
            Uri media = DocumentsContract.buildDocumentUriUsingTree(tree, FixtureDocuments.LYRICS_AUDIO);
            MusicLibrary.Track track = new MusicLibrary.Track(storage, media, "Alternate Tag", "Test Artist", "Test Album",
                    180000, 44100, 16, "audio/mpeg", null, "", 0, 0, false, 0, 0, "Imported Filename.mp3");
            MetadataRepository.TrackResult result = lyrics(repository, track, true);
            require(result != null && result.lyrics != null && result.lyrics.timed
                            && MetadataLocalLyrics.SIDECAR.equals(result.lyricsSource) && networks.get() == 0
                            && result.lyrics.lines.size() == 2 && result.lyrics.lines.get(0).text.equals("原始文件名匹配"),
                    "真实 SAF 父目录、不透明文档 ID、原文件名优先、无需手绑或联网");
            return "LYRICS_SAF_PASS persisted-tree, opaque document IDs, source filename wins over title, 2 timed lines, zero network";
        } finally {
            try { if (!already) app.getContentResolver().releasePersistableUriPermission(tree, grant); }
            finally { cleanup(app, storage); }
        }
    }

    static String ui(Instrumentation test, Bundle args) throws Exception {
        Context app = test.getTargetContext();
        String requested = args == null ? null : args.getString("lyrics_ui_title");
        String wanted = requested == null || requested.isEmpty() ? "不由己" : requested;
        MusicLibrary.Track song = null;
        for (MusicLibrary.Track candidate : MusicLibrary.get(app).tracks()) {
            if (titleMatches(candidate, wanted)) { song = candidate; break; }
        }
        require(song != null, "实际曲库包含指定歌曲");
        MusicLibrary.Track track = song;
        String artist = ArtistPortraits.credits(track.artist).get(0);
        MetadataRepository repo = MetadataRepository.get(app);
        MainActivity activity = (MainActivity) test.startActivitySync(new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try {
            // Use the real song information entry. No transport or network buttons are used.
            test.runOnMainSync(() -> activity.showTrackMetadata(track));
            ExperienceUiChecks.selectSheetOption(test, "歌词");
            LyricsScreen lyrics = (LyricsScreen) reflected(activity, "lyrics");
            waitFor(() -> main(test, () -> {
                LocalLyrics document = (LocalLyrics) reflected(lyrics, "document");
                return document != null && document.lines.size() >= 4
                        && ((Dialog) reflected(lyrics, "dialog")).isShowing();
            }), "打开歌词页后自动显示真实歌词");
            LocalLyrics document = main(test, () -> (LocalLyrics) reflected(lyrics, "document"));
            String source = main(test, () -> (String) reflected(lyrics, "source"));
            String lyricImage = capture(test, app, "lyrics-auto");

            test.runOnMainSync(() -> {
                try { ((Dialog) reflected(lyrics, "dialog")).dismiss(); }
                catch (Exception error) { throw new AssertionError(error); }
                activity.navigate(MainActivity.LIBRARY);
                if (!ExperienceUiChecks.clickMain(activity, "艺人")) throw new AssertionError("打开艺人列表");
            });
            ListView list = main(test, () -> artistList(activity.getWindow().getDecorView(), artist));
            require(list != null, "艺人列表有独立署名 " + artist);
            int row = artistRow(list, artist);
            test.runOnMainSync(() -> list.setSelection(row));
            try {
                waitFor(() -> main(test, () -> {
                    Uri portrait = repo.cachedArtist(artist).image;
                    return portrait != null && !portrait.equals(repo.cover(track))
                            && visiblePortrait(list, portrait) != null;
                }), "艺人列表自动显示独立肖像像素");
            } catch (AssertionError missing) {
                String detail = main(test, () -> "artist=" + artist + " row=" + row + " visibleRows="
                        + list.getFirstVisiblePosition() + ".." + list.getLastVisiblePosition()
                        + " portraitCached=" + (repo.cachedArtist(artist).image != null));
                throw new AssertionError(missing.getMessage() + " " + detail + " screen=" + capture(test, app, "artist-list-debug"), missing);
            }
            MetadataRepository.ArtistResult portrait = repo.cachedArtist(artist);
            String listImage = capture(test, app, "artist-list");
            test.runOnMainSync(() -> {
                int index = row - list.getFirstVisiblePosition();
                View selected = index < 0 ? null : list.getChildAt(index);
                if (selected == null || !list.performItemClick(selected, row, list.getItemIdAtPosition(row)))
                    throw new AssertionError("打开艺人作品");
            });
            waitFor(() -> main(test, () -> ExperienceUiChecks.clickMain(activity, "艺人资料")), "打开真实艺人资料");
            MetadataPanel panel = (MetadataPanel) reflected(activity, "metadataPanel");
            waitFor(() -> main(test, () -> {
                Object sheet = reflected(panel, "sheet");
                if (sheet == null) return false;
                Dialog window = (Dialog) reflected(sheet, "dialog");
                return window.isShowing() && visiblePortrait(window.getWindow().getDecorView(), portrait.image) != null;
            }), "艺人资料自动显示独立肖像像素");
            String detailImage = capture(test, app, "artist-detail");
            return "LYRICS_PORTRAITS_UI_PASS title=" + track.title + " source=" + source + " lines=" + document.lines.size()
                    + " timed=" + document.timed + " artist=" + artist + " portraitSource=" + portrait.source
                    + "\nLYRICS_UI_SCREEN=" + lyricImage + "\nARTIST_LIST_SCREEN=" + listImage + "\nARTIST_DETAIL_SCREEN=" + detailImage;
        } finally {
            test.runOnMainSync(activity::finish);
            test.waitForIdleSync();
        }
    }

    private static Object reflected(Object owner, String name) throws Exception {
        java.lang.reflect.Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static ListView artistList(View root, String name) {
        if (root instanceof ListView && artistRow((ListView) root, name) >= 0) return (ListView) root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                ListView found = artistList(group.getChildAt(i), name);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static int artistRow(ListView list, String name) {
        if (list.getAdapter() != null) for (int i = 0; i < list.getAdapter().getCount(); i++)
            if (name.equals(list.getAdapter().getItem(i))) return i;
        return -1;
    }

    private static ImageView visiblePortrait(View root, Uri uri) {
        if (root instanceof ImageView && uri.equals(root.getTag()) && root.getGlobalVisibleRect(new Rect())
                && ((ImageView) root).getDrawable() instanceof BitmapDrawable) {
            Bitmap bitmap = ((BitmapDrawable) ((ImageView) root).getDrawable()).getBitmap();
            if (bitmap != null && bitmap.getWidth() > 20 && bitmap.getHeight() > 20) return (ImageView) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                ImageView found = visiblePortrait(group.getChildAt(i), uri);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String capture(Instrumentation test, Context context, String label) throws Exception {
        try { test.getUiAutomation().waitForIdle(250, 2000); } catch (java.util.concurrent.TimeoutException ignored) {}
        SystemClock.sleep(400);
        Bitmap bitmap = test.getUiAutomation().takeScreenshot();
        require(bitmap != null, "设备截图 " + label);
        File path = File.createTempFile(label + "-", ".png", context.getCacheDir());
        try (FileOutputStream output = new FileOutputStream(path)) {
            require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output), "设备截图写入 " + label);
        } finally { bitmap.recycle(); }
        Bundle info = new Bundle();
        info.putString("stream", "\n" + label + "=" + path.getAbsolutePath() + "\n");
        test.sendStatus(0, info);
        return path.getAbsolutePath();
    }

    private static <T> T main(Instrumentation test, Callable<T> job) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Exception> error = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { result.set(job.call()); }
            catch (Exception problem) { error.set(problem); }
        });
        if (error.get() != null) throw error.get();
        return result.get();
    }

    private static void waitFor(Callable<Boolean> check, String label) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 40000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check.call()) return;
            SystemClock.sleep(110);
        }
        throw new AssertionError(label);
    }

    private static boolean titleMatches(MusicLibrary.Track track, String name) {
        String title = track.title.toLowerCase(Locale.ROOT);
        return title.startsWith(name.toLowerCase(Locale.ROOT))
                && (name.equals("不由己") ? track.artist.contains("陈彼得") : name.equals("恋文")
                    ? track.album.toLowerCase(Locale.ROOT).contains("rewrite original")
                    : track.durationMs >= 429000 && track.durationMs <= 435000);
    }

    private static JSONObject lyric(String artist, String title, int duration, String text) throws Exception {
        return new JSONObject().put("artistName", artist).put("trackName", title).put("duration", duration)
                .put("albumName", "《黑神话：悟空》游戏音乐精选集（Black Myth: Wukong Soundtrack Selection）")
                .put("plainLyrics", text).put("syncedLyrics", JSONObject.NULL);
    }

    private static MetadataRepository.TrackResult lyrics(MetadataRepository repository, MusicLibrary.Track track,
                                                          boolean refresh) throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<MetadataRepository.TrackResult> result = new AtomicReference<>();
        MetadataRepository.Request request = repository.lookupTrack(track, false, true, refresh, value -> {
            result.set(value); ready.countDown();
        });
        if (!ready.await(40, TimeUnit.SECONDS)) request.cancel();
        return result.get();
    }

    private static void cleanup(Context context, String storage) throws Exception {
        File dir = new File(context.getCacheDir(), storage);
        File[] files = dir.listFiles();
        if (files != null) for (File file : files) Files.deleteIfExists(file.toPath());
        Files.deleteIfExists(dir.toPath());
        context.deleteSharedPreferences(storage);
    }

    private static byte[] portraitJpeg() {
        Bitmap bitmap = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xff8b5e83);
        try {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            require(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes), "头像夹具编码");
            require(bytes.size() >= 1024, "头像夹具满足生产最低大小");
            return bytes.toByteArray();
        } finally { bitmap.recycle(); }
    }

    private static byte[] bytes(Object content) { return content.toString().getBytes(StandardCharsets.UTF_8); }
    private static void require(boolean condition, String description) { if (!condition) throw new AssertionError(description); }
}
