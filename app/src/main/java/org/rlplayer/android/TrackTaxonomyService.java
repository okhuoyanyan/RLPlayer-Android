package org.rlplayer.android;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 10-Category Track Knowledge Taxonomy replicated from PC RLPlayer 3.6.23 (src_meta_prompt_profiles.h):
 * Fixed 10 Categories:
 * 曲目 (track), 人物 (person), 时代 (era), 风格 (style), 体裁 (genre),
 * 乐器 (instrument), 机构 (organization), 地域 (region), 技法 (technique), 专辑 (album)
 */
final class TrackTaxonomyService {
    static final class Slot {
        final String key, label, guide;
        Slot(String key, String label, String guide) {
            this.key = key;
            this.label = label;
            this.guide = guide;
        }
    }

    static final Slot[] SLOTS = {
            new Slot("track", "曲目", "曲名（含副题/原文/译名）、作品编号、调性或版本说明"),
            new Slot("person", "人物", "与本曲直接相关的演唱、作词、作曲、编曲、演奏、指挥、制作人等"),
            new Slot("era", "时代", "发行年份/首发日期、录制年代、创作时期"),
            new Slot("style", "风格", "音乐风格与子流派特征（如 J-Pop、浪漫主义、爵士等）"),
            new Slot("genre", "体裁", "音乐体裁或功能形态（如插曲、交响曲、奏鸣曲、OST、单曲）"),
            new Slot("instrument", "乐器", "编曲与演奏涉及的主要乐器、人声声部或合成器编制"),
            new Slot("organization", "机构", "唱片厂牌、发行商、出版方、同人社团、乐团或录音室"),
            new Slot("region", "地域", "国家、地区、文化归属与语言语境"),
            new Slot("technique", "技法", "作曲、编曲、演奏、演唱或录音制作技法"),
            new Slot("album", "专辑", "所属专辑/原声集名称、发行形态与目录编号")
    };

    static final class Result {
        final Map<String, String> fields;
        final boolean fromAi;
        final long updatedAt;

        Result(Map<String, String> fields, boolean fromAi, long updatedAt) {
            this.fields = Collections.unmodifiableMap(fields);
            this.fromAi = fromAi;
            this.updatedAt = updatedAt;
        }

        boolean isEmpty() {
            for (String v : fields.values()) {
                if (v != null && !v.trim().isEmpty()) return false;
            }
            return true;
        }
    }

    private static final String[] PLACEHOLDERS = {"未知", "暂无", "无", "不详", "资料有限", "待考", "unknown", "n/a", "none"};

    private TrackTaxonomyService() {}

    static Result baseline(MusicLibrary.Track track, MetadataProvider.EditionFacts local, MetadataProvider.EditionFacts remote) {
        LinkedHashMap<String, String> map = emptyOrderedMap();
        if (track == null) return new Result(map, false, 0);
        if (!track.title.isEmpty()) map.put("曲目", track.title);
        String artist = track.displayArtist();
        if (!artist.isEmpty()) map.put("人物", artist);
        if (!track.album.isEmpty()) map.put("专辑", track.displayAlbum());

        MetadataProvider.EditionFacts chosen = remote != null ? remote : local;
        if (local != null && !local.year().isEmpty()) map.put("时代", local.year());
        else if (remote != null && !remote.year().isEmpty()) map.put("时代", remote.year());

        if (local != null && !local.genre().isEmpty()) map.put("风格", local.genre());
        else if (remote != null && !remote.genre().isEmpty()) map.put("风格", remote.genre());

        if (chosen != null && !chosen.label().isEmpty()) map.put("机构", chosen.label());
        return new Result(map, false, 0);
    }

    static Result cached(Context context, String trackId) {
        if (context == null || trackId == null || trackId.isEmpty()) return null;
        File file = cacheFile(context, trackId);
        if (!file.isFile()) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) Math.min(file.length(), 256 * 1024)];
            int read = in.read(data);
            if (read <= 0) return null;
            JSONObject obj = new JSONObject(new String(data, 0, read, StandardCharsets.UTF_8));
            JSONObject fieldsObj = obj.optJSONObject("fields");
            if (fieldsObj == null) return null;
            LinkedHashMap<String, String> map = emptyOrderedMap();
            for (Slot slot : SLOTS) {
                String v = sanitizeValue(fieldsObj.optString(slot.label, fieldsObj.optString(slot.key, "")));
                map.put(slot.label, v);
            }
            return new Result(map, obj.optBoolean("fromAi", true), obj.optLong("updatedAt", 0));
        } catch (Exception ignored) {
            return null;
        }
    }

    static Result enrichWithAi(Context context, MusicLibrary.Track track,
                               MetadataProvider.EditionFacts local, MetadataProvider.EditionFacts remote) throws Exception {
        if (track == null) throw new IllegalArgumentException();
        String rawConfig = MetadataVault.read(context, "organizer");
        if (rawConfig == null || rawConfig.isEmpty()) {
            throw new IOException(UiStrings.t("请先在「设置 → AI 接入」配置大模型 API"));
        }
        JSONObject cfg = new JSONObject(rawConfig);
        TagOrganizer.Service service = new TagOrganizer.Service(
                cfg.getString("url"), cfg.getString("model"), cfg.optString("key", ""));

        StringBuilder sys = new StringBuilder();
        sys.append("你是严谨的音乐资料整理员。请结合【已知本地标签与检索资料】，为当前曲目整理结构化信息，并严格归类到以下【仅有的 10 个大类】：\n");
        for (int i = 0; i < SLOTS.length; i++) {
            sys.append(i + 1).append(". ").append(SLOTS[i].label).append("（").append(SLOTS[i].key).append("）：").append(SLOTS[i].guide).append('\n');
        }
        sys.append("\n【严格输出规则】\n"
                + "1. 只输出严格合法的 JSON 对象（不要 ```json 围栏或解释文字）：\n"
                + "   {\"fields\":{\"曲目\":\"\",\"人物\":\"\",\"时代\":\"\",\"风格\":\"\",\"体裁\":\"\",\"乐器\":\"\",\"机构\":\"\",\"地域\":\"\",\"技法\":\"\",\"专辑\":\"\"}}\n"
                + "2. fields 对象内【只允许】使用上述 10 个中文键名，严禁新增第 11 个键名。\n"
                + "3. 无法确证的类别必须留空字符串 \"\"；严禁猜测或写「未知」「暂无」「不详」「资料有限」。\n");

        StringBuilder user = new StringBuilder();
        user.append("曲目：【").append(track.title).append("】\n");
        if (!track.displayArtist().isEmpty()) user.append("艺术家：").append(track.displayArtist()).append('\n');
        if (!track.album.isEmpty()) user.append("所属专辑：").append(track.displayAlbum()).append('\n');
        Result base = baseline(track, local, remote);
        user.append("\n【已知本地标签与检索资料】：\n");
        for (Map.Entry<String, String> e : base.fields.entrySet()) {
            if (!e.getValue().isEmpty()) user.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        }
        user.append("\n请直接输出严格 JSON。");

        JSONArray messages = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", sys.toString()))
                .put(new JSONObject().put("role", "user").put("content", user.toString()));
        JSONObject body = new JSONObject()
                .put("model", service.model())
                .put("messages", messages)
                .put("stream", false);

        String auth = service.key().isEmpty() ? "" : "Bearer " + service.key();
        JSONObject reply = PrivateLookup.json(service.url(), auth, body);
        String content = reply.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim();
        if (content.startsWith("```")) {
            int nl = content.indexOf('\n');
            int end = content.lastIndexOf("```");
            if (nl >= 0 && end > nl) content = content.substring(nl + 1, end).trim();
        }
        int brace = content.indexOf('{');
        int endBrace = content.lastIndexOf('}');
        if (brace > 0 && endBrace > brace) content = content.substring(brace, endBrace + 1);
        JSONObject parsed = new JSONObject(content);
        JSONObject fieldsObj = parsed.has("fields") ? parsed.getJSONObject("fields") : parsed;

        LinkedHashMap<String, String> resultMap = emptyOrderedMap();
        for (Slot slot : SLOTS) {
            String val = sanitizeValue(fieldsObj.optString(slot.label, fieldsObj.optString(slot.key, "")));
            if (val.isEmpty()) val = base.fields.getOrDefault(slot.label, "");
            resultMap.put(slot.label, val);
        }
        long now = System.currentTimeMillis();
        saveCache(context, track.id, resultMap, now);
        return new Result(resultMap, true, now);
    }

    private static LinkedHashMap<String, String> emptyOrderedMap() {
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        for (Slot s : SLOTS) map.put(s.label, "");
        return map;
    }

    private static String sanitizeValue(String raw) {
        if (raw == null) return "";
        String t = raw.trim().replaceAll("\\s+", " ");
        for (String ph : PLACEHOLDERS) {
            if (t.equalsIgnoreCase(ph)) return "";
        }
        return t;
    }

    private static File cacheFile(Context context, String trackId) {
        File dir = new File(context.getCacheDir(), "track-taxonomy");
        if (!dir.isDirectory()) dir.mkdirs();
        String safe = Integer.toHexString(trackId.hashCode()) + "_" + Math.abs(trackId.length());
        return new File(dir, safe + ".json");
    }

    private static void saveCache(Context context, String trackId, Map<String, String> fields, long now) {
        try {
            JSONObject root = new JSONObject();
            root.put("fromAi", true);
            root.put("updatedAt", now);
            JSONObject f = new JSONObject();
            for (Map.Entry<String, String> e : fields.entrySet()) f.put(e.getKey(), e.getValue());
            root.put("fields", f);
            try (FileOutputStream out = new FileOutputStream(cacheFile(context, trackId))) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }
}
