package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;

final class HeadphoneCatalogChecks {
    static String run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        HeadphoneCatalogData.Model hd600 = null;
        for (HeadphoneCatalogData.Model model : HeadphoneCatalogData.readIndex(
                context.getAssets().open(HeadphoneCatalogData.ASSET + "index.json"))) {
            if ("sennheiser::hd_600".equals(model.id)) hd600 = model;
        }
        require(hd600 != null, "packaged Sennheiser HD 600");
        HeadphoneCatalogData.Profile filk = null;
        for (HeadphoneCatalogData.Profile profile : HeadphoneCatalogData.readProfiles(
                context.getAssets().open(HeadphoneCatalogData.asset(hd600)), hd600)) {
            if (profile.id.endsWith("::autoeq_filk")) filk = profile;
        }
        require(filk != null && filk.supported() && filk.gain() == -6.2 && filk.bands().length() == 10, "packaged AutoEQ Filk");
        JSONObject active = filk.into(hd600, new JSONObject());
        File input = File.createTempFile("headphone-catalog-", ".wav", context.getCacheDir());
        LocalAudio.Rendered baseline = null, applied = null;
        try {
            Files.write(input.toPath(), fixture());
            LocalAudio audio = new LocalAudio(context.getContentResolver(), context.getCacheDir());
            baseline = audio.render(Uri.fromFile(input), 0, "", new JSONObject());
            applied = audio.render(Uri.fromFile(input), 0, "", active);
            require(applied.facts.getInt("eqBands") == 10 && Math.abs(applied.facts.getDouble("headphonePreampDb") + 6.2) < 1e-6,
                    "render applied all ten profile bands and original preamp");
            require(!Arrays.equals(Files.readAllBytes(baseline.wav.toPath()), Files.readAllBytes(applied.wav.toPath())),
                    "catalog profile changes actual rendered PCM");
            return "HEADPHONE_CATALOG_DSP_PASS Sennheiser HD 600 · AutoEQ / Filk · 10 bands · -6.2 dB · 44.1 kHz offline";
        } finally {
            if (baseline != null) Files.deleteIfExists(baseline.wav.toPath());
            if (applied != null) Files.deleteIfExists(applied.wav.toPath());
            Files.deleteIfExists(input.toPath());
        }
    }

    private static byte[] fixture() {
        int rate = 44100, frames = rate / 2, size = frames * 4;
        ByteBuffer audio = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN);
        audio.putInt(0x46464952).putInt(36 + size).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(rate).putInt(rate * 4).putShort((short) 4).putShort((short) 16)
                .putInt(0x61746164).putInt(size);
        for (int i = 0; i < frames; i++) {
            short amplitude = (short) (2200 * Math.sin(2 * Math.PI * 150 * i / rate)
                    + 550 * Math.sin(2 * Math.PI * 9478 * i / rate));
            audio.putShort(amplitude).putShort(amplitude);
        }
        return audio.array();
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
