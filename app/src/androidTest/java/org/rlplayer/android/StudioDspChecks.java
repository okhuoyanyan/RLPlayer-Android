package org.rlplayer.android;

import android.app.Instrumentation;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

final class StudioDspChecks {
    static String run(Instrumentation instrumentation) throws Exception {
        var context = instrumentation.getTargetContext();
        File cache = Files.createTempDirectory(context.getCacheDir().toPath(), "studio-dsp-").toFile();
        try {
            File source = new File(cache, "source.wav");
            try (InputStream fixture = instrumentation.getContext().getAssets().open("check-16.wav")) {
                Files.copy(fixture, source.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            var audio = new LocalAudio(context.getContentResolver(), cache);
            var uri = Uri.fromFile(source);
            String filter = "poly-sinc-short-lp";
            JSONObject band = new JSONObject().put("type", "LS").put("hz", 400).put("db", 4).put("q", .707);
            JSONObject headphone = new JSONObject().put("enabled", false).put("eqPreampDb", .8)
                    .put("eq", new JSONArray().put(band));
            JSONObject off = new JSONObject().put("shaper", "NS9").put("dither", "none").put("noiseShaping", "none")
                    .put("sdmPreset", filter).put("twoStage", 0).put("headphoneEq", headphone);
            require(!StudioBank.requiresDsp(off), "Dormant effects should not require DSP");
            require(Arrays.equals(Files.readAllBytes(source.toPath()), output(audio.render(uri, 0, filter, off))),
                    "Dormant effects changed the source");

            headphone.put("enabled", true);
            require(StudioBank.requiresDsp(off), "Active headphone correction needs DSP");
            LocalAudio.Rendered corrected = audio.render(uri, 0, filter, off);
            require(corrected.facts.getInt("eqBands") == 1 && corrected.facts.getDouble("headphonePreampDb") == .8,
                    "Headphone shelf and preamp did not run");
            require(!Arrays.equals(Files.readAllBytes(source.toPath()), output(corrected)), "Headphone samples did not change");

            int sourceRate = corrected.facts.getInt("inputRate");
            int targetRate = 4 * sourceRate;
            JSONObject quantizer = new JSONObject().put("outputBits", 24).put("validBits", 16);
            LocalAudio.Rendered dither = audio.render(uri, targetRate, filter, quantizer.put("dither", "TPDF"));
            LocalAudio.Rendered shaping = audio.render(uri, targetRate, filter, quantizer.put("dither", "none")
                    .put("noiseShaping", "NS9"));
            LocalAudio.Rendered both = audio.render(uri, targetRate, filter, quantizer.put("dither", "TPDF"));
            require("TPDF".equals(dither.facts.getString("dither"))
                    && "none".equals(dither.facts.getString("noiseShaping"))
                    && "none".equals(shaping.facts.getString("dither")) && shaping.facts.getInt("noiseShapingOrder") == 9
                    && "TPDF".equals(both.facts.getString("dither")) && both.facts.getInt("noiseShapingOrder") == 9,
                    "Distinct dither and noise-shaping modes were not applied");
            require(!Arrays.equals(output(dither), output(both)) && !Arrays.equals(output(shaping), output(both)),
                    "Independent quantizer controls should change PCM");
            JSONObject automatic = new JSONObject().put("dither", "auto").put("noiseShaping", "NS1");
            require("auto+NS1".equals(StudioBank.pcmShaper(automatic)), "Auto dropped the selected shaping");
            var automaticPcm = audio.render(uri, sourceRate, filter, automatic);
            require("TPDF".equals(automaticPcm.facts.getString("dither"))
                    && automaticPcm.facts.getInt("noiseShapingOrder") == 1, "Auto dither plus NS1 did not run");
            for (int depth = 8; depth <= 32; ++depth) {
                var allowed = Arrays.asList(NativeDsp.supportedPcmShapers(depth));
                require(allowed.containsAll(Arrays.asList("none", "auto", "RPDF", "TPDF", "Gauss1", "shaped", "NS1", "NS4", "NS5"))
                        && allowed.contains("NS9") == (depth >= 16)
                        && allowed.contains("LNS15") == (depth >= 16), "Invalid quantizer menu at " + depth + " bits");
            }

            LocalAudio.Rendered baseline = audio.renderDsd(uri, 64);
            LocalAudio.Rendered selected = audio.renderDsd(uri, 64, off);
            require("poly-sinc-short-2s".equals(baseline.facts.getString("filter"))
                    && filter.equals(selected.facts.getString("filter"))
                    && selected.facts.getInt("eqBands") == 1 && !Arrays.equals(output(baseline), output(selected)),
                    "SDM filter and earphone EQ should change DSF output");
            var catalog = Arrays.asList(NativeDsp.supportedSdmPresetNamesForSource(sourceRate, 64, 2, 2));
            require(catalog.size() == 79 && catalog.contains("apod-20k") && catalog.contains("closed-form-fast"),
                    "Full two-stage PC catalog is not exposed");
            var expanded = audio.renderDsd(uri, 64, new JSONObject().put("sdmPreset", "apod-20k").put("twoStage", 2));
            require("apod-20k".equals(expanded.facts.getString("filter"))
                            && expanded.facts.getBoolean("filterApodizing") && expanded.facts.getInt("resamplerStages") == 2
                            && !Arrays.equals(output(baseline), output(expanded)),
                    "Expanded SDM preset did not affect actual DSF data");
            var sourceFormat = audio.sourcePcm(uri);
            var autoFilters = SdmCompatibility.filters(sourceFormat, 64, 0);
            String requiresTwo = catalog.stream().filter(name -> !autoFilters.contains(name)).findFirst().orElseThrow();
            var two = new StudioBank(1, filter, new JSONObject().put("sdmPreset", requiresTwo).put("twoStage", 2))
                    .withDsd(true, 64);
            require(SdmCompatibility.problem(sourceFormat, two).isEmpty(), "Actual two-stage candidate was rejected");
            var attempted = two.withPcm(two.multiplier, two.preset, new JSONObject().put("sdmPreset", requiresTwo));
            require(SdmCompatibility.problem(sourceFormat, attempted).contains(requiresTwo)
                            && StudioBank.dsdPreset(two.effects).equals(requiresTwo),
                    "Incompatible automatic transition did not retain and identify the original candidate");
            var replacement = attempted.withPcm(two.multiplier, two.preset, new JSONObject().put("sdmPreset", autoFilters.get(0)));
            require(SdmCompatibility.problem(sourceFormat, replacement).isEmpty(), "Explicit compatible substitute not accepted");
            int supported = 0;
            for (String name : NativeDsp.supportedSdmPresetNamesForLevel(1024)) {
                if (name.equals("poly-sinc-long-lp")) throw new AssertionError("DSP budget mismatch");
                supported++;
            }
            require(supported > 0, "Missing supported high DSD presets");
            try {
                audio.renderDsd(uri, 1024, new JSONObject().put("sdmPreset", "poly-sinc-long-lp"));
                throw new AssertionError("Unverified DSD combination should be refused");
            } catch (IOException expected) {
                require(expected.getMessage().contains("预算"), "Missing actionable SDM rejection");
            }
            LocalAudio.Rendered ec = audio.renderDsd(uri, 128, new JSONObject()
                    .put("sdmModulator", "ec7").put("sdmDither", "light"));
            require("ec7".equals(ec.facts.getString("sdmModulator")) && ec.facts.getInt("effectiveOrder") == 7
                    && ec.facts.getDouble("sdmDitherLsb") == .00025, "SDM modulator and light dither did not run");
            var dsdBank = new StudioBank(4, filter, new JSONObject().put("sdmPreset", "poly-sinc-long-lp")
                    .put("sdmModulator", "ec7").put("sdmDither", "light")).withDsd(true, 128);
            var lower = dsdBank.withDsd(true, 64).playbackEffects();
            require(!lower.has("sdmModulator") && lower.getString("sdmDither").equals("light")
                    && lower.getString("sdmPreset").equals("poly-sinc-long-lp"), "DSD64 did not normalize EC7");
            var higher = dsdBank.withDsd(true, 512).playbackEffects();
            require(!higher.has("sdmPreset") && higher.getString("sdmModulator").equals("ec7"),
                    "DSD512 did not normalize the unsupported FIR");
            return "Studio DSP · identity, headphone EQ, separate PCM quantizer controls, SDM filters, EC7/light";
        } finally {
            File[] files = cache.listFiles();
            if (files != null) for (File file : files) file.delete();
            cache.delete();
        }
    }

    private static byte[] output(LocalAudio.Rendered result) throws IOException {
        return Files.readAllBytes(result.wav.toPath());
    }

    private static void require(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
