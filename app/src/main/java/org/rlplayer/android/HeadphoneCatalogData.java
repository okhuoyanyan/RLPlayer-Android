package org.rlplayer.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class HeadphoneCatalogData {
    static final String ASSET = "headphone-opra/";
    private static final int MAX_ASSET = 720000;

    static final class Model {
        final String id, manufacturer, name, search;
        Model(JSONArray row) throws Exception {
            id = row.getString(0);
            manufacturer = row.getString(1);
            name = row.getString(2);
            search = folded(manufacturer + " " + name);
        }
        String label() { return manufacturer + " · " + name; }
        boolean matches(String query) { return search.contains(query); }
    }

    static final class Profile {
        final String id, author, details, sourceLink, unavailable;
        private final double preamp;
        private final JSONArray filters;
        Profile(JSONObject record, String model) {
            id = record.optString("id");
            author = record.optString("author");
            details = record.optString("details");
            sourceLink = record.isNull("link") ? "" : record.optString("link");
            JSONObject params = record.optJSONObject("parameters");
            preamp = params == null ? Double.NaN : params.optDouble("gain_db", params.optDouble("gainDb"));
            boolean identity = !id.isEmpty() && model.equals(record.optString("product_id", record.optString("productId")));
            JSONArray source = params == null ? null : params.optJSONArray("bands");
            JSONArray checked = new JSONArray();
            String issue = "";
            if (!identity || !record.optString("type").equals("parametric_eq")) issue = "配置格式或型号无法确认";
            else if (source == null || source.length() == 0 || source.length() > 20) issue = "需要 1–20 段滤波";
            else if (!between(preamp, -60, 24)) issue = "耳机配置增益超出 −60 至 +24 dB";
            else {
                try {
                    for (int i = 0; i < source.length(); ++i) {
                        JSONObject band = source.getJSONObject(i);
                        String type = type(band.optString("type"));
                        double hz = band.optDouble("frequency", band.optDouble("freq"));
                        double db = band.optDouble("gain_db", band.optDouble("gainDb"));
                        double q = band.optDouble("q", band.optDouble("Q"));
                        if (type.isEmpty()) { issue = "第 " + (i + 1) + " 段滤波类型暂不支持"; break; }
                        if (!between(hz, 10, 20000) || !between(db, -24, 24) || !between(q, .1, 20)) {
                            issue = "第 " + (i + 1) + " 段超出本机参数范围"; break;
                        }
                        checked.put(new JSONObject().put("enabled", true).put("type", type)
                                .put("hz", hz).put("db", db).put("q", q));
                    }
                } catch (Exception error) { issue = "配置中有无法读取的滤波段"; }
            }
            unavailable = issue;
            filters = checked;
        }

        boolean supported() { return unavailable.isEmpty(); }
        JSONArray bands() throws Exception { return new JSONArray(filters.toString()); }
        double gain() { return preamp; }
        String label() {
            if (author.isEmpty()) return details.isEmpty() ? id : details;
            return details.isEmpty() ? author : author + " · " + details;
        }
        JSONObject into(Model model, JSONObject prior) throws Exception {
            if (!supported()) throw new IllegalArgumentException(unavailable);
            JSONObject snapshot = new JSONObject().put("enabled", true).put("name", model.label() + " · " + label())
                    .put("eqPreampDb", preamp).put("eq", bands())
                    .put("source", "OPRA").put("productId", model.id).put("profileId", id)
                    .put("author", author).put("details", details).put("sourceUrl", sourceLink);
            return new JSONObject(prior.toString()).put("headphoneEq", snapshot);
        }
    }

    static List<Model> readIndex(InputStream input) throws Exception {
        JSONArray rows = new JSONArray(utf8(input));
        ArrayList<Model> models = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); ++i) models.add(new Model(rows.getJSONArray(i)));
        return Collections.unmodifiableList(models);
    }

    static List<Profile> readProfiles(InputStream input, Model model) throws Exception {
        return profiles(new JSONObject(utf8(input)), model);
    }

    static List<Profile> profiles(JSONObject bucket, Model model) throws Exception {
        JSONArray records = bucket.optJSONArray(model.id);
        if (records == null) return Collections.emptyList();
        ArrayList<Profile> profiles = new ArrayList<>(records.length());
        for (int i = 0; i < records.length(); ++i) profiles.add(new Profile(records.getJSONObject(i), model.id));
        return profiles;
    }

    static String asset(Model model) {
        try {
            byte first = MessageDigest.getInstance("SHA-256").digest(model.id.getBytes(StandardCharsets.UTF_8))[0];
            return ASSET + String.format(Locale.ROOT, "presets-%02d.json", (first & 255) % 32);
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static String folded(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    static String utf8(InputStream input) throws IOException {
        try (InputStream source = input; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int n; (n = source.read(buffer)) >= 0;) {
                if (bytes.size() + n > MAX_ASSET) throw new IOException(UiStrings.t("内置耳机目录过大"));
                bytes.write(buffer, 0, n);
            }
            String value = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            return value.startsWith("\uFEFF") ? value.substring(1) : value;
        }
    }

    private static boolean between(double value, double low, double high) {
        return Double.isFinite(value) && value >= low && value <= high;
    }

    private static String type(String value) {
        switch (value.toLowerCase(Locale.ROOT)) {
            case "peak_dip": case "peak": case "pk": return "PK";
            case "low_shelf": case "lowshelf": case "ls": return "LS";
            case "high_shelf": case "highshelf": case "hs": return "HS";
            default: return "";
        }
    }
}
