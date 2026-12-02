// Android offline rendering designs coefficients in memory.
#pragma once
#include "design_control.h"
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

namespace rta::dsp::filter_cache {
inline constexpr std::size_t kMinTapsToCache = 200000;
inline constexpr bool enabled() { return false; }

enum class LoadStatus { Hit, Disabled, NotFound, Invalid, IoError, Busy };
enum class StoreStatus { Stored, Disabled, SkippedSize, Invalid, Full, IoError, Busy, Cancelled };

inline std::string signature(const std::vector<double>&, const std::string&) { return {}; }
inline std::string key(const std::string&) { return {}; }
inline LoadStatus load_checked(const std::string&, std::vector<double>&, std::size_t) {
    return LoadStatus::Disabled;
}
inline StoreStatus store_checked(const std::string&, const std::vector<double>&) {
    return StoreStatus::Disabled;
}

struct DesignLock {
    DesignLock(const std::string&, int, const std::atomic<bool>*) {}
    explicit operator bool() const { return false; }
};
} // namespace rta::dsp::filter_cache
