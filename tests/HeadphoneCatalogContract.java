package org.rlplayer.android;

import org.json.JSONObject;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class HeadphoneCatalogContract {
    public static void main(String[] args) throws Exception {
        Path assets = Path.of(args[0]);
        List<HeadphoneCatalogData.Model> models =
                HeadphoneCatalogData.readIndex(Files.newInputStream(assets.resolve("index.json")));
        int available = 0, supported = 0, blocked = 0;
        HeadphoneCatalogData.Model hd600 = null;
        HeadphoneCatalogData.Profile filk = null;
        boolean unsupportedFilter = false;
        Map<String, JSONObject> buckets = new HashMap<>();
        for (HeadphoneCatalogData.Model model : models) {
            String resource = HeadphoneCatalogData.asset(model);
            JSONObject bucket = buckets.get(resource);
            if (bucket == null) {
                Path file = assets.resolve(resource.substring(HeadphoneCatalogData.ASSET.length()));
                try (InputStream stream = Files.newInputStream(file)) {
                    bucket = new JSONObject(HeadphoneCatalogData.utf8(stream));
                }
                buckets.put(resource, bucket);
            }
            List<HeadphoneCatalogData.Profile> presets = HeadphoneCatalogData.profiles(bucket, model);
            if (!presets.isEmpty()) available++;
            for (HeadphoneCatalogData.Profile profile : presets) {
                if (profile.supported()) supported++; else blocked++;
                if (profile.id.equals("sennheiser:hd_600::autoeq_filk")) {
                    hd600 = model;
                    filk = profile;
                }
                if (profile.id.equals("tin_hifi:p1::oratory1990_harman_target")) {
                    require(!profile.supported() && profile.unavailable.contains("滤波类型"), "unsupported low-pass is blocked");
                    unsupportedFilter = true;
                }
            }
        }
        require(models.size() == 6230 && available == 6229 && supported + blocked == 12594, "exact catalog coverage");
        require(unsupportedFilter && hd600 != null && filk != null, "reference profiles found");
        require(hd600.matches(HeadphoneCatalogData.folded("HD600")), "matching ignores spaces");
        JSONObject user = new JSONObject("{\"volumeDb\":-3,\"eqPreampDb\":-1,\"other\":true}");
        JSONObject updated = filk.into(hd600, user);
        JSONObject headphone = updated.getJSONObject("headphoneEq");
        require(!user.has("headphoneEq") && updated.getBoolean("other") && updated.getInt("eqPreampDb") == -1,
                "snapshot preserves the existing independent EQ and preferences");
        require(headphone.optBoolean("enabled") && headphone.optString("author").equals("AutoEQ")
                && headphone.optDouble("eqPreampDb") == -6.2 && headphone.getJSONArray("eq").length() == 10,
                "AutoEQ / Filk HD600 original preamp and band count");
        JSONObject band = headphone.getJSONArray("eq").getJSONObject(0);
        require(band.optString("type").equals("LS") && band.optDouble("hz") == 105
                && band.optDouble("db") == 6.3 && band.optDouble("q") == .7, "original first shelf");
        JSONObject attenuated = filk.into(hd600, new JSONObject("{\"volumeDb\":-60,\"headroomDb\":24}"));
        require(attenuated.getInt("volumeDb") == -60 && attenuated.getInt("headroomDb") == 24
                && attenuated.getJSONObject("headphoneEq").getDouble("eqPreampDb") == -6.2, "independent headphone gain");
        System.out.println("HEADPHONE_CATALOG_PASS models=" + models.size() + " withProfiles=" + available
                + " compatible=" + supported + " blocked=" + blocked + " exact_HD600=AutoEQ/Filk offline");
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
