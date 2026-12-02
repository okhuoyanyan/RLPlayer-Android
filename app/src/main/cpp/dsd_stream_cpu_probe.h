#pragma once
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <string>
#include <algorithm>
#include <fstream>
#include <vector>
#ifdef __ANDROID__
#include <sched.h>
#include <time.h>
#include <unistd.h>
#include <sys/system_properties.h>
#endif

namespace rlplayer::android::dsd_cpu_probe {
using Clock = std::chrono::steady_clock;
inline std::atomic<unsigned> configuration{0};
inline std::atomic<bool> ring_history{false};

struct Config {
    bool enabled = false;
    std::array<int, 2> cores{-1, -1};
};
inline Config selected_config() {
    const unsigned value = configuration.load(std::memory_order_relaxed);
    return {value != 0, {static_cast<int>((value >> 1) & 127) - 1, static_cast<int>((value >> 8) & 127) - 1}};
}
inline void configure(bool enabled, int left, int right) {
    const unsigned value = enabled ? 1u | (static_cast<unsigned>(left + 1) << 1) |
        (static_cast<unsigned>(right + 1) << 8) : 0u;
    configuration.store(value, std::memory_order_relaxed);
}
inline std::vector<int> ranked_cores(int minimum_khz = 0, bool allowed_only = true) {
#ifndef __ANDROID__
    (void)minimum_khz;
    (void)allowed_only;
#endif
#ifdef __ANDROID__
    cpu_set_t allowed;
    if (sched_getaffinity(0, sizeof(allowed), &allowed) == 0) {
        struct Core { int id, capacity, max_khz; };
        std::vector<Core> cores;
        for (int cpu = 0; cpu < 127 && cpu < CPU_SETSIZE; ++cpu) {
            if (allowed_only && !CPU_ISSET(cpu, &allowed)) continue;
            const std::string path = "/sys/devices/system/cpu/cpu" + std::to_string(cpu);
            int capacity = 0, khz = 0;
            std::ifstream(path + "/cpu_capacity") >> capacity;
            std::ifstream(path + "/cpufreq/cpuinfo_max_freq") >> khz;
            if (khz >= minimum_khz) cores.push_back({cpu, capacity, khz});
        }
        const bool have_capacity = std::all_of(cores.begin(), cores.end(), [](Core c) { return c.capacity > 0; });
        const auto score = [have_capacity](Core c) { return have_capacity ? c.capacity : c.max_khz; };
        std::stable_sort(cores.begin(), cores.end(), [&](Core a, Core b) { return score(a) > score(b); });
        std::vector<int> result;
        for (Core core : cores) if (score(core) > 0) result.push_back(core.id);
        return result;
    }
#endif
    return {};
}
inline std::array<int, 2> performance_cores() {
    const auto cores = ranked_cores();
    return cores.size() >= 2 ? std::array<int, 2>{cores[0], cores[1]} : std::array<int, 2>{-1, -1};
}

class PlaybackCores {
public:
    explicit PlaybackCores(bool eligible = false, bool dynamic = false) : dynamic_(dynamic) {
#ifdef __ANDROID__
        if (!eligible) return;
        char model[PROP_VALUE_MAX]{};
        char platform[PROP_VALUE_MAX]{};
        __system_property_get("ro.soc.model", model);
        __system_property_get("ro.board.platform", platform);
        // Thor validation covered the SM8550 mix of prime and performance cores.
        const std::string soc(model);
        if ((soc != "SM8550" && soc != "QCS8550") || std::string(platform) != "kalama") return;
        const auto cores = ranked_cores(2500000, !dynamic_);
        if (dynamic_) candidates_ = cores;
        if (cores.size() >= cores_.size()) std::copy_n(cores.begin(), cores_.size(), cores_.begin());
#else
        (void)eligible;
#endif
    }

    bool enabled() const { return cores_[0] >= 0; }
    void hint_threads(int first, int second) { hint_threads_ = {first, second}; }
    int channel(size_t channel) const {
        if (channel >= 2 || hinted_here()) return -1;
        return dynamic_ ? allowed_core(channel, false) : cores_[channel];
    }
    int interpolation(size_t task, bool overlaps_modulation) const {
        if (hinted_here()) return -1;
        if (dynamic_) return allowed_core(task % 2, overlaps_modulation);
        return overlaps_modulation ? cores_[2 + task % 2] : cores_[task % cores_.size()];
    }
    const auto& ids() const { return cores_; }

private:
    bool hinted_here() const {
#ifdef __ANDROID__
        if (hint_threads_[0] > 0) {
            const int current = gettid();
            return current == hint_threads_[0] || current == hint_threads_[1];
        }
#endif
        return false;
    }

    int allowed_core(size_t slot, bool independent) const {
#ifdef __ANDROID__
        cpu_set_t mask;
        if (sched_getaffinity(0, sizeof(mask), &mask) != 0) return -1;
        std::array<int, 8> allowed{};
        size_t count = 0;
        for (int cpu : candidates_) {
            if (CPU_ISSET(cpu, &mask) && count < allowed.size()) allowed[count++] = cpu;
        }
        if (!count) return -1;
        if (independent && count >= 4) return allowed[2 + slot];
        if (independent && count == 3) return allowed[2];
        return allowed[slot % count];
#else
        (void)slot;
        (void)independent;
        return -1;
#endif
    }

    std::array<int, 4> cores_{-1, -1, -1, -1};
    std::array<int, 2> hint_threads_{};
    std::vector<int> candidates_;
    bool dynamic_;
};

class ScopedCore {
public:
    explicit ScopedCore(int core) {
#ifdef __ANDROID__
        if (core < 0 || core >= CPU_SETSIZE ||
            sched_getaffinity(0, sizeof(original_), &original_) != 0 || !CPU_ISSET(core, &original_) || CPU_COUNT(&original_) == 1) return;
        cpu_set_t target;
        CPU_ZERO(&target);
        CPU_SET(core, &target);
        changed_ = sched_setaffinity(0, sizeof(target), &target) == 0;
#else
        (void)core;
#endif
    }
    ScopedCore(const ScopedCore&) = delete;
    ScopedCore& operator=(const ScopedCore&) = delete;
    bool restore() {
#ifdef __ANDROID__
        if (changed_) {
            changed_ = false;
            return sched_setaffinity(0, sizeof(original_), &original_) == 0;
        }
#endif
        return true;
    }
    ~ScopedCore() { restore(); }
    bool changed() const { return changed_; }

private:
    bool changed_ = false;
#ifdef __ANDROID__
    cpu_set_t original_{};
#endif
};

struct InterpolationPlacement {
    const PlaybackCores* cores = nullptr;
    bool overlaps_modulation = false;
    bool use_two_cpu_tasks = false;
    int core(size_t task) const { return cores ? cores->interpolation(task, overlaps_modulation) : -1; }
};
inline thread_local InterpolationPlacement interpolation_placement;
class ScopedInterpolationPlacement {
public:
    explicit ScopedInterpolationPlacement(InterpolationPlacement placement) : previous_(interpolation_placement) {
        interpolation_placement = placement;
    }
    ~ScopedInterpolationPlacement() { interpolation_placement = previous_; }
private:
    const InterpolationPlacement previous_;
};
inline int64_t ns(Clock::duration duration) {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(duration).count();
}

// One completed CPU task. Construct inside the lane, after any scoped affinity.
struct WorkLane {
    int tid = 0;
    Clock::time_point start{}, finish{};
};

class WorkLaneTimer {
public:
    explicit WorkLaneTimer(WorkLane* lane) : lane_(lane) {
#ifdef __ANDROID__
        if (lane_) {
            lane_->tid = gettid();
            lane_->start = Clock::now();
        }
#endif
    }
    ~WorkLaneTimer() { if (lane_) lane_->finish = Clock::now(); }
private:
    WorkLane* const lane_;
};
#ifdef __ANDROID__
inline int64_t cpu_time() {
    timespec time{};
    return clock_gettime(CLOCK_THREAD_CPUTIME_ID, &time) == 0 ? time.tv_sec * 1000000000LL + time.tv_nsec : -1;
}
#endif

struct Lane {
    int64_t cpu_ns = 0, active_ns = 0, dispatch_ns = 0;
    int cpu_start = -1, cpu_end = -1;
    bool requested = false, pinned = false, restore_failed = false;
};

class Measurement {
public:
    Measurement(Lane* lane, int core, Clock::time_point queued) : lane_(lane), core_(core) {
        if (!lane_) return;
#ifdef __ANDROID__
        lane_->requested = core >= 0;
        lane_->pinned = core_.changed();
        lane_->cpu_start = sched_getcpu();
        cpu_start_ns_ = cpu_time();
#else
        (void)core;
#endif
        start_ = Clock::now();
        lane_->dispatch_ns = ns(start_ - queued);
    }
    ~Measurement() {
        if (!lane_) return;
        lane_->active_ns = ns(Clock::now() - start_);
#ifdef __ANDROID__
        const int64_t finished = cpu_time();
        if (cpu_start_ns_ >= 0 && finished >= cpu_start_ns_) lane_->cpu_ns = finished - cpu_start_ns_;
        lane_->cpu_end = sched_getcpu();
        lane_->restore_failed = !core_.restore();
#endif
    }

private:
    Lane* lane_;
    ScopedCore core_;
    Clock::time_point start_{};
#ifdef __ANDROID__
    int64_t cpu_start_ns_ = -1;
#endif
};

struct Stats {
    std::array<int64_t, 2> cpu{}, active{}, dispatch{};
    std::array<std::array<uint64_t, 8>, 2> end_cpu{};
    uint64_t blocks = 0, pin_requested = 0, pin_applied = 0, restore_failed = 0, moved = 0;

    void accumulate(const std::array<Lane, 2>& lanes, int channels) {
        ++blocks;
        for (int ch = 0; ch < channels; ++ch) {
            const auto& lane = lanes[ch];
            cpu[ch] += lane.cpu_ns;
            active[ch] += lane.active_ns;
            dispatch[ch] += lane.dispatch_ns;
            pin_requested += lane.requested;
            pin_applied += lane.pinned;
            restore_failed += lane.restore_failed;
            moved += lane.cpu_start >= 0 && lane.cpu_end >= 0 && lane.cpu_start != lane.cpu_end;
            if (lane.cpu_end >= 0 && lane.cpu_end < static_cast<int>(end_cpu[ch].size()))
                ++end_cpu[ch][lane.cpu_end];
        }
    }

    std::string json() const {
        std::string result = "{\"blocks\":" + std::to_string(blocks) + ",\"pinRequested\":" + std::to_string(pin_requested)
            + ",\"pinApplied\":" + std::to_string(pin_applied) + ",\"restoreFailed\":" + std::to_string(restore_failed)
            + ",\"differentStartEndCpu\":" + std::to_string(moved);
        for (int channel = 0; channel < 2; ++channel) {
            const auto key = std::to_string(channel);
            result += ",\"ch" + key + "CpuMs\":" + std::to_string(cpu[channel] / 1e6) +
                ",\"ch" + key + "ActiveWallMs\":" + std::to_string(active[channel] / 1e6) +
                ",\"ch" + key + "DispatchMs\":" + std::to_string(dispatch[channel] / 1e6) +
                ",\"ch" + key + "EndCpu0To7\":[";
            for (size_t i = 0; i < end_cpu[channel].size(); ++i) {
                if (i) result += ",";
                result += std::to_string(end_cpu[channel][i]);
            }
            result += "]";
        }
        return result + "}";
    }
};
}
