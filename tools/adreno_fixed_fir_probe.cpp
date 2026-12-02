// SPDX-License-Identifier: GPL-3.0-or-later
#include "android_adreno_fir.h"
#include "android_fixed_fir.h"

#include <algorithm>
#include <cstdlib>
#include <iostream>
#include <limits>

namespace {
namespace fir = rlplayer::android::fixed_fir;
namespace adreno = rlplayer::android::adreno_fir;

size_t compare(adreno::Session& gpu, const fir::Block& block, std::vector<fir::Accumulator>& actual) {
    if (!adreno::Session::dispatch(&gpu, block, actual)) {
        std::cerr << gpu.fallback_reason() << '\n';
        return 0;
    }
    if (actual.size() != block.bases.size() * block.history.size()) return 0;
    for (size_t row = 0; row < block.bases.size(); ++row) {
        for (size_t channel = 0; channel < block.history.size(); ++channel) {
            const auto base = block.bases[row];
            const auto phase = block.phases_for_output[row];
            __int128 expected = 0;
            for (int tap = 0; tap < std::min(block.taps, base + 1); ++tap) {
                expected += static_cast<__int128>(block.phases[phase][tap]) * block.history[channel][base - tap];
            }
            const auto bits = static_cast<unsigned __int128>(expected);
            const auto got = actual[row * block.history.size() + channel];
            if (static_cast<uint64_t>(bits) == got.lo && static_cast<uint64_t>(bits >> 64) == got.hi) continue;
            std::cerr << "Accumulator mismatch at frame=" << row << " channel=" << channel
                      << " expected=" << std::hex << static_cast<uint64_t>(bits >> 64) << ':' << static_cast<uint64_t>(bits)
                      << " got=" << got.hi << ':' << got.lo << '\n';
            return 0;
        }
    }
    return actual.size();
}
}

int main() {
    auto gpu = adreno::Session::open();
    if (!gpu) {
        std::cerr << "No Qualcomm Adreno OpenCL session\n";
        return 2;
    }
    const int64_t low = std::numeric_limits<int64_t>::min();
    const int64_t high = std::numeric_limits<int64_t>::max();
    std::vector<std::vector<int64_t>> coefficients{
        {low, high, 0, -1, 1, -(int64_t{1} << 62), (int64_t{1} << 62), -0x101010101010101ll},
        {high, -2, low, 7, 0x101010101010101ll, 0, 1, low},
    };
    std::vector<std::vector<int64_t>> history{
        {INT32_MIN, INT32_MAX, 0, 1, -1, 1 << 24, -(1 << 24), 0x12345678, 0xcafebabe - (1ll << 32)},
        {-1, 0, INT32_MIN, INT32_MIN, INT32_MAX, 1 << 24, 0, 1, -3},
    };
    const std::vector<int> bases{0, 1, 2, 3, 4, 7, 8, 8, 0};
    const std::vector<int> phases{0, 1, 0, 1, 1, 0, 1, 0, 1};
    const fir::Block block{coefficients, history, bases, phases, 2, 1, 8};
    std::vector<fir::Accumulator> actual;
    size_t checked = 0;
    for (int trial = 0; trial < 3; ++trial) {
        const auto count = compare(*gpu, block, actual);
        if (!count) return 5;
        checked += count;
        if (trial == 0) coefficients[0][0] = 321; // Same address and shape, different taps.
    }
    history[0][0] = int64_t{INT32_MAX} + 1;
    if (adreno::Session::dispatch(gpu.get(), block, actual) || gpu->fallback_reason() != "opencl_input_outside_int32")
        return 6;
    uint64_t state = 0xbe76645ad974f5d3ull;
    const auto random = [&]() {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        return state;
    };
    struct Geometry { int phases, taps, channels; };
    for (const auto [phase_count, taps, channels] : {Geometry{7, 13, 1}, {16, 31, 2}, {5, 59, 3}, {33, 7, 8}}) {
        std::vector<std::vector<int64_t>> random_coefficients(phase_count, std::vector<int64_t>(taps));
        for (auto& phase : random_coefficients)
            for (auto& coefficient : phase) coefficient = std::bit_cast<int64_t>(random());
        for (const int frames : {2048, 123, 4097, 17}) {
            std::vector<std::vector<int64_t>> input(channels, std::vector<int64_t>(frames + taps));
            for (auto& channel : input)
                for (auto& sample : channel) sample = std::bit_cast<int32_t>(static_cast<uint32_t>(random()));
            std::vector<int> positions(frames), phase_map(frames);
            for (int index = 0; index < frames; ++index) {
                positions[index] = static_cast<int>(random() % input[0].size());
                phase_map[index] = static_cast<int>(random() % phase_count);
            }
            const fir::Block variable{random_coefficients, input, positions, phase_map, phase_count, 1, taps};
            const auto count = compare(*gpu, variable, actual);
            if (!count) return 7;
            checked += count;
        }
    }
    std::cout << gpu->device_name() << '\n' << gpu->driver_version() << '\n'
              << checked << " exact accumulators, including signed extremes, carries, early taps, changing block sizes and coefficient invalidation\n";
}
