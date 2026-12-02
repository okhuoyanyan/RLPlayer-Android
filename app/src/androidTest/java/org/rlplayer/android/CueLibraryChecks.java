package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class CueLibraryChecks {
    private static final int GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;

    static String run(Instrumentation test) throws Exception {
        synthetic();
        Context context = test.getTargetContext();
        Uri tree = FixtureDocuments.cueTree();
        Uri source = DocumentsContract.buildDocumentUriUsingTree(tree, FixtureDocuments.CUE_WAV);
        String database = "cue-proof-" + UUID.randomUUID() + ".db";
        grant(test, 0);
        String ordinaryId = MusicLibrary.trackId(context, source);
        seedV5(context, database, tree, source, ordinaryId);
        MusicLibrary library = new MusicLibrary(context, database);
        MusicLibrary.Track ordinary = library.trackById(ordinaryId);
        require(ordinary != null && !ordinary.isCueTrack() && ordinary.cueStart75 == -1 && ordinary.cueEnd75 == -1,
                "v5 普通曲迁移保留 ID 和默认边界");
        require(library.favorites().get(0).id.equals(ordinaryId) && library.recent().get(0).id.equals(ordinaryId)
                && library.playlistTracks("old-playlist").get(0).id.equals(ordinaryId)
                && library.restoration().tracks.get(0).id.equals(ordinaryId), "v5 收藏、最近、歌单和队列保留");

        library.importDirectory(tree, GRANT);
        await(() -> !library.scanState().running, "首轮 SAF 目录导入");
        List<MusicLibrary.Track> tracks = library.tracks();
        require(tracks.size() == 5, "两首原曲及三首分轨，非法 CUE 无派生：" + library.scanState().message);
        MusicLibrary.Track first = tracks.stream().filter(t -> t.isCueTrack() && t.trackNumber == 1)
                .findFirst().orElseThrow(() -> new AssertionError("缺少第一分轨"));
        List<MusicLibrary.Track> album = library.albumTracks(first);
        require(album.size() == 3 && album.get(0).id.equals(first.id), "同张 CUE 专辑按顺序且无物理整曲混入");
        MusicLibrary.Track second = album.get(1), third = album.get(2);
        require(first.cueStart75 == 0 && first.cueEnd75 == 76 && first.durationMs == 1013
                && first.uri.equals(source) && "音乐一.wav".equals(first.sourceName), "WAV 75格精确边界和物理 SAF URI");
        require(second.cueStart75 == 76 && second.cueEnd75 == -1 && second.durationMs == 987
                && "独奏者".equals(second.artist), "同文件末轨以物理 WAV EOF 截止");
        require(third.cueStart75 == 15 && third.cueEnd75 == -1 && third.durationMs == 1800
                && "音乐二.flac".equals(third.sourceName) && !third.uri.equals(source), "跨文件 CUE 使用独立 FLAC 时轴");
        require("乐章甲".equals(first.title) && "整张专辑".equals(first.album)
                && "合奏团".equals(first.albumArtist) && first.discNumber == 2, "GB18030 的专辑与曲目标签");

        library.setFavorite(first.id, true);
        require(library.addToPlaylist("old-playlist", first.id), "收藏和歌单可以保存分轨");
        grant(test, 1);
        library.rescan();
        await(() -> !library.scanState().running, "SAF 修改后重扫");
        MusicLibrary reopened = new MusicLibrary(context, database);
        require(reopened.tracks().size() == 5 && reopened.trackById(ordinaryId) != null, "重扫普通曲与分轨数无重复");
        MusicLibrary.Track revised = reopened.trackById(first.id);
        require(revised != null && "修改的乐章".equals(revised.title) && revised.cueEnd75 == 85
                && reopened.trackById(second.id).cueStart75 == 85 && reopened.trackById(third.id) != null,
                "更新切点和标题，原派生 ID 保持");
        require(reopened.favorites().stream().anyMatch(t -> t.id.equals(first.id))
                && reopened.playlistTracks("old-playlist").stream().anyMatch(t -> t.id.equals(first.id))
                && reopened.restoration().tracks.get(0).id.equals(ordinaryId), "分轨收藏、歌单和原队列重启后可用");
        long revision = reopened.metadataRevision();
        reopened.removeTrack(ordinaryId);
        require(reopened.metadataRevision() == revision + 1 && reopened.trackById(ordinaryId) == null
                && reopened.tracks().size() == 4, "删除曲目同时递增元数据修订号并移除可见锚点");
        return "CUE_LIBRARY_PASS v5→6 SAF WAV + FLAC, GB18030, 75 Hz boundaries, EOF, invalid ignored, stable rescan, deletion revision";
    }

    private static void grant(Instrumentation test, int revision) throws Exception {
        String text = "am start -W -n " + BuildConfig.APPLICATION_ID + ".test/org.rlplayer.android.FixtureGrantActivity"
                + " --ez cue_only true --ei cue_revision " + revision;
        try (InputStream request = new ParcelFileDescriptor.AutoCloseInputStream(test.getUiAutomation().executeShellCommand(text))) {
            while (request.read() != -1) { /* The fixture owner has finished writing its private revision. */ }
        }
    }

    private static void seedV5(Context context, String name, Uri tree, Uri source, String id) {
        try (SQLiteDatabase db = context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null)) {
            db.execSQL("CREATE TABLE sources(uri TEXT PRIMARY KEY,kind INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE tracks(id TEXT PRIMARY KEY,uri TEXT NOT NULL,title TEXT NOT NULL,artist TEXT NOT NULL,"
                    + "album TEXT NOT NULL,duration INTEGER NOT NULL,rate INTEGER NOT NULL,bits INTEGER NOT NULL,mime TEXT NOT NULL,"
                    + "artwork TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0,"
                    + "album_artist TEXT NOT NULL DEFAULT '',track_number INTEGER NOT NULL DEFAULT 0,disc_number INTEGER NOT NULL DEFAULT 0,"
                    + "compilation INTEGER NOT NULL DEFAULT 0,dsd_rate INTEGER NOT NULL DEFAULT 0,dsd_level INTEGER NOT NULL DEFAULT 0,"
                    + "source_name TEXT NOT NULL DEFAULT '',wav_meta_version INTEGER NOT NULL DEFAULT 0,"
                    + "wav_meta_attempts INTEGER NOT NULL DEFAULT 0,wav_meta_after INTEGER NOT NULL DEFAULT 0)");
            db.execSQL("CREATE TABLE source_tracks(source TEXT NOT NULL,track TEXT NOT NULL,scan TEXT NOT NULL,uri TEXT NOT NULL,PRIMARY KEY(source,track))");
            db.execSQL("CREATE TABLE favorites(track TEXT PRIMARY KEY,added INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE recent(track TEXT PRIMARY KEY,played INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE playlists(id TEXT PRIMARY KEY,name TEXT NOT NULL,created INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE playlist_items(list TEXT NOT NULL,track TEXT NOT NULL,position INTEGER NOT NULL,PRIMARY KEY(list,track))");
            db.execSQL("CREATE TABLE playback_queue(slot INTEGER PRIMARY KEY,track TEXT NOT NULL,play_order INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE playback_session(id INTEGER PRIMARY KEY,selected INTEGER NOT NULL,position INTEGER NOT NULL,"
                    + "repeat_mode INTEGER NOT NULL,shuffle INTEGER NOT NULL,multiplier INTEGER NOT NULL,absolute_rate INTEGER NOT NULL,"
                    + "preset TEXT NOT NULL,effects TEXT NOT NULL)");
            db.execSQL("INSERT INTO sources VALUES(?,1)", new Object[]{tree.toString()});
            db.execSQL("INSERT INTO tracks(id,uri,title,artist,album,duration,rate,bits,mime,artwork,size,modified,source_name) "
                    + "VALUES(?,?,'原曲','','',2000,48000,24,'audio/wav','',-1,0,'音乐一.wav')", new Object[]{id, source.toString()});
            db.execSQL("INSERT INTO source_tracks VALUES(?,?,'seed',?)", new Object[]{tree.toString(), id, source.toString()});
            db.execSQL("INSERT INTO favorites VALUES(?,1)", new Object[]{id});
            db.execSQL("INSERT INTO recent VALUES(?,2)", new Object[]{id});
            db.execSQL("INSERT INTO playlists VALUES('old-playlist','原歌单',3)");
            db.execSQL("INSERT INTO playlist_items VALUES('old-playlist',?,0)", new Object[]{id});
            db.execSQL("INSERT INTO playback_queue VALUES(0,?,0)", new Object[]{id});
            db.execSQL("INSERT INTO playback_session VALUES(1,0,125,0,0,1,0,'','{}')");
            db.setVersion(5);
        }
    }

    static void synthetic() throws Exception {
        String text = "TITLE \"整張專輯\"\r\nPERFORMER \"樂團\"\r\n"
                + "FILE \"第一張.wav\" WAVE\r\n TRACK 01 AUDIO\r\n INDEX 00 00:00:02\r\n INDEX 01 00:00:03\r\n"
                + " TRACK 02 AUDIO\r\n INDEX 01 00:01:74\r\nFILE SECOND.FLAC WAVE\r\n TRACK 03 AUDIO\r\n INDEX 01 00:00:01\r\n";
        for (String encoding : new String[]{"UTF-8", "GB18030", "Big5"}) {
            CueSheet sheet = CueSheet.decode(text.getBytes(Charset.forName(encoding)), n -> n.equals("第一張.wav") || n.equals("SECOND.FLAC"));
            require(sheet.title.equals("整張專輯") && sheet.performer.equals("樂團") && sheet.sources.size() == 2,
                    "中文解码及跨文件 " + encoding);
            require(sheet.sources.get(0).valid(2300) && !sheet.sources.get(0).valid(1900)
                    && sheet.sources.get(0).tracks.get(1).start75 == 149
                    && sheet.sources.get(1).tracks.get(0).start75 == 1, "精确格、边界及新 FILE 零起点");
        }
        byte[] bom = ("\ufeff" + text).getBytes(StandardCharsets.UTF_16LE);
        require(CueSheet.decode(bom, n -> false).title.equals("整張專輯"), "UTF16 BOM");
        for (String bad : new String[]{"00:60:00", "00:00:75", "bad", "00:01:999"}) {
            CueSheet sheet = CueSheet.parse("FILE A.WAV WAVE\nTRACK 01 AUDIO\nINDEX 01 " + bad);
            require(!sheet.sources.get(0).valid(10000), "非法索引 " + bad);
        }
        require(CueSheet.parse("FILE \"../A.WAV\" WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00").sources.isEmpty(),
                "禁止跳出已授权同目录");
        require(!CueSheet.parse("FILE A.WAV WAVE\nTRACK 01 AUDIO\nINDEX 01 00:01:00\n"
                + "TRACK 02 AUDIO\nINDEX 01 00:00:01").sources.get(0).valid(3000), "拒绝倒序切点");
    }

    private static void await(BooleanSupplier accepted, String description) {
        long until = SystemClock.elapsedRealtime() + 10000;
        do {
            if (accepted.getAsBoolean()) return;
            SystemClock.sleep(40);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError(description);
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
