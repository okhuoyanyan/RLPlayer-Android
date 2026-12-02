// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "audio/wav.h"
#include <functional>

namespace rlplayer::android {
struct AnalysisInput {
    unsigned rate, channels, bits;
    uint64_t frames;
    bool floating;
    std::function<void(size_t, size_t, rta::audio::AudioBuffer&)> read;
};
AnalysisInput analysis_wav(int fd);
}
