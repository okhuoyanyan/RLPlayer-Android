// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <memory>
#include <cstdint>
#include <string>
#include <vector>

namespace rlplayer::android {
namespace dsd_cic { struct Block; }
namespace fixed_fir {
struct Block;
struct Accumulator;
}

namespace adreno_fir {
struct DsdInterpolationBlock {
    const std::vector<std::vector<double>>& history;
    const std::vector<double>& coefficients;
    size_t frames, base, phase, phases, taps;
};

class Session {
public:
    static std::unique_ptr<Session> open(bool dsd = false);
    ~Session();

    static bool dispatch(void* session, const fixed_fir::Block& block,
                         std::vector<fixed_fir::Accumulator>& result);
    bool extract_dsd_cic(const dsd_cic::Block& block, std::vector<int16_t>& terms);
    bool interpolate_dsd(const DsdInterpolationBlock& block, double* const* output);
    uint64_t dsd_interpolation_blocks() const;
    uint64_t dsd_interpolation_samples() const;
    double dsd_interpolation_error() const;
    double dsd_interpolation_ms() const;
    const std::string& dsd_interpolation_fallback() const;
    const std::string& device_name() const;
    const std::string& device_version() const;
    const std::string& driver_version() const;
    const std::string& fallback_reason() const;
    double session_init_ms() const;
    double dispatch_wall_ms() const;

private:
    struct Impl;
    explicit Session(std::unique_ptr<Impl> impl);
    std::unique_ptr<Impl> impl_;
};
}
}
