package org.rlplayer.android;

import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

final class EqImportChecks {
    static void run(Instrumentation test) throws Exception {
        Context target = test.getTargetContext();
        File directory = Files.createTempDirectory(target.getCacheDir().toPath(), "eq-import-check-").toFile();
        try {
            File wav = new File(directory, "check.wav");
            try (InputStream input = test.getContext().getAssets().open("check-16.wav")) {
                Files.copy(input, wav.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            EqImport.Result imported = new EqImport.Result("review.txt",
                    EqPresetText.parse("Preamp: -6 dB\nFilter 1: ON PK Fc 500 Hz Gain +3 dB Q 1.3"));
            JSONObject effects = new JSONObject().put("volumeDb", -3).put("headroomDb", 2);
            EqImport.validateGain(effects, imported);
            effects.put("eqPreampDb", imported.preampDb).put("eq", imported.bands);
            LocalAudio.Rendered rendered = new LocalAudio(target.getContentResolver(), directory)
                    .render(Uri.fromFile(wav), 0, "", effects);
            if (rendered.facts.getInt("eqBands") != 1 || rendered.facts.getDouble("appliedVolumeDb") != -11
                    || effects.getDouble("volumeDb") != -3 || effects.getDouble("headroomDb") != 2) {
                throw new AssertionError("REW/AutoEQ import did not apply one PEQ and −11 dB while retaining the existing bank gain");
            }
            EqImport.Result headphone = new EqImport.Result("shelf-review.txt",
                    EqPresetText.parse("Preamp: +0.8 dB\nFilter 1: ON LSC Fc 180 Hz Gain -4 dB Q 0.707"
                            + "\nFilter 2: ON HS Fc 3800 Hz Gain +2 dB Q 0.8"));
            JSONObject headphoneEffects = headphone.headphoneEffects(effects);
            LocalAudio audio = new LocalAudio(target.getContentResolver(), directory);
            LocalAudio.Rendered combined = audio.render(Uri.fromFile(wav), 0, "", headphoneEffects);
            if (combined.facts.getInt("eqBands") != 3
                    || combined.facts.getDouble("headphonePreampDb") != 0.8
                    || combined.facts.getDouble("appliedVolumeDb") != -11
                    || java.util.Arrays.equals(Files.readAllBytes(rendered.wav.toPath()),
                            Files.readAllBytes(combined.wav.toPath()))) {
                throw new AssertionError("Imported shelf filters and independent headphone preamp did not affect PCM");
            }
            headphoneEffects.put("sdmPreset", "poly-sinc-gauss-medium");
            LocalAudio.Rendered dsd = audio.renderDsd(Uri.fromFile(wav), 64, headphoneEffects);
            if (dsd.facts.getInt("eqBands") != 3 || dsd.facts.getDouble("headphonePreampDb") != 0.8
                    || !"poly-sinc-gauss-medium".equals(dsd.facts.getString("filter"))) {
                throw new AssertionError("Selected SDM filter and headphone EQ were not applied to DSF");
            }
        } finally {
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) file.delete();
            directory.delete();
        }
    }
}
