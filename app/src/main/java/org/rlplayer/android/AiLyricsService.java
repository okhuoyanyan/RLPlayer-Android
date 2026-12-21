package org.rlplayer.android;

import android.content.Context;
import android.util.Pair;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AI Lyrics Processing replicated from PC RLPlayer 3.6.23 (lyrics_ai.h):
 * - Translate (翻译), Transliterate (音译), Furigana (日语假名标注), TradChinese (繁简转换)
 * - Strict line-count conservation & persistent per-track JSON disk cache
 * - Bilingual line splitter (lyricSplitPair)
 */
final class AiLyricsService {
    enum Task {
        NONE("none", "原词"),
        TRANSLATE("translate", "AI 翻译中文"),
        TRANSLITERATE("transliterate", "AI 音译 (拼音/罗马字)"),
        FURIGANA("furigana", "AI 日语假名标注"),
        TRAD_CHINESE("tradchinese", "AI 简体转繁体");

        final String tag, label;
        Task(String tag, String label) { this.tag = tag; this.label = label; }

        static Task fromTag(String tag) {
            if (tag == null) return NONE;
            for (Task t : values()) if (t.tag.equals(tag)) return t;
            return NONE;
        }
    }

    private static final int CACHE_VERSION = 1;
    private static final int CHUNK_LIGHT = 20;
    private static final int CHUNK_HEAVY = 14;

    private AiLyricsService() {}

    static Pair<String, String> splitBilingualLine(String raw) {
        if (raw == null) return new Pair<>("", "");
        String trimmed = raw.trim();
        int nl = trimmed.indexOf('\n');
        if (nl >= 0) {
            return new Pair<>(trimmed.substring(0, nl).trim(), trimmed.substring(nl + 1).trim());
        }
        for (String sep : new String[]{" // ", " ｜ ", " | ", " / "}) {
            int idx = trimmed.indexOf(sep);
            if (idx > 0 && idx + sep.length() < trimmed.length()) {
                return new Pair<>(trimmed.substring(0, idx).trim(), trimmed.substring(idx + sep.length()).trim());
            }
        }
        return new Pair<>(trimmed, "");
    }

    static Map<String, String> cached(Context context, String trackId, Task task, String targetLang) {
        if (context == null || trackId == null || trackId.isEmpty() || task == null || task == Task.NONE) {
            return Collections.emptyMap();
        }
        File file = cacheFile(context, trackId, task, targetLang);
        if (!file.isFile()) return Collections.emptyMap();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) Math.min(file.length(), 1024 * 1024)];
            int read = in.read(data);
            if (read <= 0) return Collections.emptyMap();
            JSONObject obj = new JSONObject(new String(data, 0, read, StandardCharsets.UTF_8));
            JSONObject mapObj = obj.optJSONObject("lines");
            if (mapObj == null) return Collections.emptyMap();
            Map<String, String> out = new HashMap<>();
            var keys = mapObj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String v = mapObj.optString(k, "");
                if (!v.isEmpty()) out.put(k, v);
            }
            return out;
        } catch (Exception ignored) {
            return Collections.emptyMap();
        }
    }

    static Map<String, String> generate(Context context, String trackId, List<String> rawLines,
                                        Task task, String targetLang) throws Exception {
        if (task == null || task == Task.NONE) return Collections.emptyMap();
        Map<String, String> existing = cached(context, trackId, task, targetLang);
        if (!existing.isEmpty() && containsAllNonEmpty(existing, rawLines)) return existing;

        String rawConfig = MetadataVault.read(context, "organizer");
        if (rawConfig == null || rawConfig.isEmpty()) {
            throw new IOException(UiStrings.t("请先在「设置 → AI 接入」配置大模型 API"));
        }
        JSONObject cfg = new JSONObject(rawConfig);
        TagOrganizer.Service service = new TagOrganizer.Service(
                cfg.getString("url"), cfg.getString("model"), cfg.optString("key", ""));

        List<String> uniqueNonEmpty = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String line : rawLines) {
            if (line == null) continue;
            String clean = line.trim();
            if (!clean.isEmpty() && seen.add(clean)) uniqueNonEmpty.add(clean);
        }
        if (uniqueNonEmpty.isEmpty()) return Collections.emptyMap();

        boolean heavy = task == Task.TRANSLITERATE || task == Task.FURIGANA;
        int chunkSize = heavy ? CHUNK_HEAVY : CHUNK_LIGHT;
        Map<String, String> result = new HashMap<>(existing);

        for (int start = 0; start < uniqueNonEmpty.size(); start += chunkSize) {
            int end = Math.min(uniqueNonEmpty.size(), start + chunkSize);
            List<String> chunk = uniqueNonEmpty.subList(start, end);
            List<String> translated = requestChunk(service, task, chunk, targetLang, heavy);
            for (int i = 0; i < chunk.size(); i++) {
                String out = translated.get(i).trim();
                if (!out.isEmpty()) result.put(chunk.get(i), out);
            }
        }
        saveCache(context, trackId, task, targetLang, result);
        return result;
    }

    private static List<String> requestChunk(TagOrganizer.Service service, Task task,
                                             List<String> payload, String targetLang, boolean heavy) throws Exception {
        String sys = "你是歌词处理引擎，只做逐行的机械改写，不创作、不解释。\n"
                + "输出格式（必须严格遵守）：\n"
                + "- 只输出一个 JSON 数组，元素个数必须等于 " + payload.size() + "；\n"
                + "- 不要输出任何解释、前言或结语，不要给元素编号，不要使用 Markdown 代码围栏；\n"
                + "- 数组第 i 个元素对应输入的第 i 行，不要合并、拆分、增删或调换顺序；\n"
                + "- 每个元素必须是字符串；输入已剔除空行，所以不要输出空字符串。\n"
                + "任务：" + task.label + "。";

        StringBuilder user = new StringBuilder();
        user.append("任务：").append(instruction(task, targetLang)).append('\n');
        user.append("目标语言：").append(targetDesc(task, targetLang)).append('\n');
        user.append("共 ").append(payload.size()).append(" 行（编号只为对齐，输出里不要带编号）：\n");
        for (int i = 0; i < payload.size(); i++) {
            String flat = payload.get(i).replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
            user.append(i + 1).append(". ").append(flat).append('\n');
        }
        user.append("请输出 JSON 数组，共 ").append(payload.size()).append(" 个元素。");

        int perLine = heavy ? 500 : 300;
        int maxTokens = Math.min(8000, payload.size() * perLine + 800);
        JSONArray messages = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", sys))
                .put(new JSONObject().put("role", "user").put("content", user.toString()));
        JSONObject body = new JSONObject()
                .put("model", service.model())
                .put("messages", messages)
                .put("max_tokens", maxTokens)
                .put("stream", false);

        String auth = service.key().isEmpty() ? "" : "Bearer " + service.key();
        JSONObject reply = PrivateLookup.json(service.url(), auth, body);
        JSONArray choices = reply.optJSONArray("choices");
        if (choices == null || choices.length() == 0) throw new IOException(UiStrings.t("模型未返回歌词结果"));
        JSONObject first = choices.getJSONObject(0);
        if ("length".equalsIgnoreCase(first.optString("finish_reason", ""))) {
            throw new IOException(UiStrings.t("模型响应被截断，请重试"));
        }
        String content = first.getJSONObject("message").getString("content").trim();
        if (content.startsWith("```")) {
            int firstNl = content.indexOf('\n');
            int lastFence = content.lastIndexOf("```");
            if (firstNl >= 0 && lastFence > firstNl) {
                content = content.substring(firstNl + 1, lastFence).trim();
            }
        }
        int bracket = content.indexOf('[');
        int endBracket = content.lastIndexOf(']');
        if (bracket > 0 && endBracket > bracket) content = content.substring(bracket, endBracket + 1);
        JSONArray arr = new JSONArray(content);
        if (arr.length() != payload.size()) {
            throw new IOException(UiStrings.f("AI 歌词行数不匹配（期望 %1$s 行，收到 %2$s 行）", payload.size(), arr.length()));
        }
        List<String> out = new ArrayList<>(payload.size());
        for (int i = 0; i < arr.length(); i++) {
            out.add(arr.optString(i, ""));
        }
        return out;
    }

    private static String instruction(Task task, String targetLang) {
        return switch (task) {
            case TRANSLATE -> "把每一行歌词翻译成" + langName(targetLang)
                    + "：保持原意、语气与分行，不要合并或拆分句子，不要添加原文没有的内容。";
            case TRANSLITERATE -> "把每一行歌词转写成拉丁字母（音译，不翻译语义）：中文转汉语拼音，"
                    + "日文转罗马字（Hepburn），俄文转拉丁字母；保留原有标点与语气词。";
            case FURIGANA -> "给每一行歌词里的日语汉字标注平假名读音，写成「漢字(かんじ)」的行内形式；"
                    + "假名与拉丁字母原样保留，不要翻译成中文或英文，不要加注释。";
            case TRAD_CHINESE -> "把每一行歌词从简体中文转成繁体中文（台湾/香港通行写法）：只换字形，"
                    + "不改词句、不翻译、不改标点；一简对多繁按词义选字。本来就是繁体的行原样返回。";
            default -> "";
        };
    }

    private static String targetDesc(Task task, String targetLang) {
        return switch (task) {
            case TRANSLATE -> langName(targetLang);
            case TRANSLITERATE -> "拉丁字母转写（拼音 / 罗马字 / 拉丁化）";
            case FURIGANA -> "日语假名（平假名行内注音）";
            case TRAD_CHINESE -> "繁体中文（正体字）";
            default -> "";
        };
    }

    private static String langName(String code) {
        String c = code == null ? "" : code.trim().toLowerCase(Locale.ROOT);
        if (c.isEmpty() || c.startsWith("zh")) return "中文";
        if (c.startsWith("ja")) return "日语";
        if (c.startsWith("en")) return "英语";
        if (c.startsWith("ko")) return "韩语";
        return code;
    }

    private static boolean containsAllNonEmpty(Map<String, String> cache, List<String> lines) {
        for (String line : lines) {
            if (line == null) continue;
            String clean = line.trim();
            if (!clean.isEmpty() && !cache.containsKey(clean)) return false;
        }
        return true;
    }

    private static File cacheFile(Context context, String trackId, Task task, String targetLang) {
        File dir = new File(context.getCacheDir(), "lyrics-ai");
        if (!dir.isDirectory()) dir.mkdirs();
        String safeTrack = Integer.toHexString(trackId.hashCode()) + "_" + Math.abs(trackId.length());
        String normLang = targetLang == null ? "zh" : targetLang.trim().toLowerCase(Locale.ROOT);
        return new File(dir, "v" + CACHE_VERSION + "_" + task.tag + "_" + normLang + "_" + safeTrack + ".json");
    }

    private static void saveCache(Context context, String trackId, Task task, String targetLang, Map<String, String> map) {
        try {
            File file = cacheFile(context, trackId, task, targetLang);
            JSONObject obj = new JSONObject();
            obj.put("version", CACHE_VERSION);
            obj.put("task", task.tag);
            JSONObject linesObj = new JSONObject();
            for (Map.Entry<String, String> e : map.entrySet()) {
                linesObj.put(e.getKey(), e.getValue());
            }
            obj.put("lines", linesObj);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }
}
