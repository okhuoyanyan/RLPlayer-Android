// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <bit>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace rlplayer::android::fixed_fir {

struct Block {
    const std::vector<std::vector<int64_t>>& phases;
    const std::vector<std::vector<int64_t>>& history;
    const std::vector<int>& bases;
    const std::vector<int>& phases_for_output;
    int up, down, taps;
};

struct Accumulator { uint64_t lo, hi; };
using Dispatch = bool (*)(void*, const Block&, std::vector<Accumulator>&);

struct Usage {
    uint64_t attempted_blocks = 0;
    uint64_t completed_blocks = 0;
    uint64_t completed_samples = 0;
};

class Scope {
public:
    Scope(Dispatch dispatch, void* owner) : dispatch_(dispatch), owner_(owner), previous_(current_) {
        current_ = this;
    }
    ~Scope() { current_ = previous_; }
    Scope(const Scope&) = delete;
    Scope& operator=(const Scope&) = delete;
    const Usage& usage() const { return usage_; }

    static bool calculate(const Block& block, double* const* output, double (*convert)(__int128)) {
        auto* scope = current_;
        if (!scope || !scope->dispatch_ || block.down != 1) return false;
        ++scope->usage_.attempted_blocks;
        const size_t frames = block.bases.size();
        const size_t channels = block.history.size();
        auto& acc = scope->acc_;
        acc.clear();
        try {
            if (!scope->dispatch_(scope->owner_, block, acc) || acc.size() != frames * channels)
                return false;
        } catch (...) {
            return false;
        }
        for (size_t frame = 0; frame < frames; ++frame) {
            for (size_t channel = 0; channel < channels; ++channel) {
                const auto& bits = acc[frame * channels + channel];
                const auto wide = (static_cast<unsigned __int128>(bits.hi) << 64) | bits.lo;
                output[channel][frame] = convert(std::bit_cast<__int128>(wide));
            }
        }
        ++scope->usage_.completed_blocks;
        scope->usage_.completed_samples += acc.size();
        return true;
    }

private:
    inline static thread_local Scope* current_ = nullptr;
    Dispatch dispatch_;
    void* owner_;
    Scope* previous_;
    Usage usage_;
    std::vector<Accumulator> acc_;
};

}
