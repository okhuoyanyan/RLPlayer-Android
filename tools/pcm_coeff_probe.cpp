// SPDX-License-Identifier: GPL-3.0-or-later
// Diagnostic only. Export the actual mono prototype of a 4x stereo PCM pipeline.
#include "engine/pipeline.h"

#include <fstream>
#include <iostream>

int main(int argc, char* argv[]) {
    try {
        if (argc != 5) {
            throw std::invalid_argument("usage: pcm_coeff_probe preset rate linear.bin prototype.bin");
        }
        const auto in_rate = static_cast<uint32_t>(std::stoul(argv[2]));
        const auto* preset = rta::dsp::find_preset(argv[1]);
        if (!preset || (in_rate != 44100 && in_rate != 48000)) {
            throw std::invalid_argument("unknown preset or input rate");
        }
        rta::engine::PipelineConfig config;
        config.outRate = in_rate * 4;
        config.outBits = config.sourceBits = 24;
        config.autoTaps = config.useFixed = true;
        config.gpuResample = false;
        rta::engine::apply_filter_preset(config, *preset);
        rta::audio::AudioBuffer pcm;
        pcm.rate = in_rate;
        pcm.bits = 24;
        pcm.raw = {0, 0};

        for (int arg = 3; arg < argc; ++arg) {
            auto selected = config;
            if (arg == 3) selected.filterPhase = rta::dsp::PhaseKind::Linear;
            rta::engine::Pipeline pipeline(selected);
            pipeline.process(pcm);
            std::vector<double> coeffs;
            pipeline.prepared_resampler()->prototype_into(coeffs);
            std::ofstream file(argv[arg], std::ios::binary | std::ios::trunc);
            file.write(reinterpret_cast<const char*>(coeffs.data()),
                       static_cast<std::streamsize>(coeffs.size() * sizeof(double)));
            if (!file) throw std::runtime_error("prototype write failed");
        }
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
