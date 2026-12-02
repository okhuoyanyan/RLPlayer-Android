#pragma once
#include <atomic>
#include <stdexcept>

namespace rta::dsp {

// Design-only cooperative cancellation. Playback leaves the thread-local flag
// null. A caller owns the flag until its design worker has joined.
class DesignCancelled : public std::runtime_error {
public:
    DesignCancelled() : std::runtime_error("Filter preparation cancelled") {}
};

inline thread_local const std::atomic_bool* design_cancel_flag = nullptr;

#ifdef RLPLAYER_OFFLINE_PORT
using DesignCancelCallback = bool (*)(const void*);
inline thread_local DesignCancelCallback design_cancel_callback = nullptr;
inline thread_local const void* design_cancel_context = nullptr;

class DesignCancelCallbackScope {
public:
    DesignCancelCallbackScope(DesignCancelCallback callback, const void* context)
        : previous_(design_cancel_callback), previous_context_(design_cancel_context) {
        design_cancel_callback = callback;
        design_cancel_context = context;
    }
    ~DesignCancelCallbackScope() {
        design_cancel_callback = previous_;
        design_cancel_context = previous_context_;
    }
    DesignCancelCallbackScope(const DesignCancelCallbackScope&) = delete;
    DesignCancelCallbackScope& operator=(const DesignCancelCallbackScope&) = delete;

private:
    DesignCancelCallback previous_;
    const void* previous_context_;
};
#endif

class DesignCancellationScope {
    const std::atomic_bool* previous_;
public:
    explicit DesignCancellationScope(const std::atomic_bool* flag)
        : previous_(design_cancel_flag) {
        if (flag) design_cancel_flag = flag;
    }
    ~DesignCancellationScope() { design_cancel_flag = previous_; }
    DesignCancellationScope(const DesignCancellationScope&) = delete;
    DesignCancellationScope& operator=(const DesignCancellationScope&) = delete;
};

inline void check_design_cancel() {
    if (design_cancel_flag && design_cancel_flag->load(std::memory_order_relaxed))
        throw DesignCancelled();
#ifdef RLPLAYER_OFFLINE_PORT
    if (design_cancel_callback && design_cancel_callback(design_cancel_context)) throw DesignCancelled();
#endif
}

} // namespace rta::dsp
