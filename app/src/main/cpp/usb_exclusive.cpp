// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <bit>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <fstream>
#include <memory>
#include <mutex>
#include <numbers>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
constexpr int kPackets = 32;
constexpr int kSmallestOutputUrbPackets = 4;
constexpr int kZiSanHighRateInitialPackets = 16;
constexpr size_t kMaxJavaCopyBytes = 1 << 20;
constexpr size_t kZiSanPcmStartupBytes = 1536000 / 25 * 8; // 40 ms of stereo PCM32
constexpr int kZiSanDsdStartupMs = 120;
constexpr size_t kZiSanDsdStartupBytes = 1536000 * kZiSanDsdStartupMs / 1000 * 8;
constexpr size_t kZiSanDsdQueueSlotsAt32Packets = 26; // 104 ms at 8,000 microframes/s.
constexpr size_t kZiSanDopQueueSlotsAt32Packets = 12; // 48 ms at 8,000 microframes/s.
constexpr int kZiSanDsdPrerollMs = 4200;
constexpr int kZiSanDsdReferencePrerollMs = 350;
// At 8,000 microframes/s these are 64 ms, 16 ms and 2 s of confirmed OUT.
constexpr uint64_t kMemoryProbeFirstPackets = 512;
constexpr uint64_t kMemoryProbeStepPackets = 128;
constexpr uint64_t kMemoryProbeBackoffMaxPackets = 16000;

[[noreturn]] void fail(const char* action, int error = errno) {
    throw std::runtime_error(std::string(action) + ": " + std::strerror(error));
}

int base_packets(int fd) {
    const int speed = ioctl(fd, USBDEVFS_GET_SPEED);
    if (speed == 2) return 1000; // Full Speed
    if (speed == 3 || speed == 5 || speed == 6) return 8000; // High/Super Speed
    if (speed < 0) fail("读取 USB 总线速率");
    throw std::runtime_error("USB 总线速率不支持 UAC2 等时传输");
}

uint32_t le(const uint8_t* bytes, unsigned n) {
    uint32_t value = 0;
    for (unsigned i = 0; i < n; ++i) value |= uint32_t(bytes[i]) << (8 * i);
    return value;
}

struct Endpoint {
    int configuration, stream, alt, control, clock, out, feedback, interval, feedbackInterval,
        packet, feedbackPacket, channels, bits, subslot, rawDsd, clockValidity, ziSan;
};

constexpr bool zi_san_alternate_needs_transfer(const Endpoint& endpoint, int result, int device_alt, int kernel_alt) {
    if (!endpoint.ziSan || result != 1 || device_alt != 0 || kernel_alt != -1 ||
        endpoint.configuration != 1 || endpoint.control != 0 || endpoint.clock != 4 || endpoint.stream != 1 ||
        endpoint.out != 1 || endpoint.feedback != 0x82 || endpoint.channels != 2 || endpoint.subslot != 4)
        return false;
    return endpoint.rawDsd ? endpoint.alt == 4 && endpoint.bits == 32
        : (endpoint.alt == 1 && endpoint.bits == 32) || (endpoint.alt == 2 && endpoint.bits == 24) ||
          (endpoint.alt == 3 && endpoint.bits == 16);
}

static_assert([] {
    Endpoint pcm{1, 1, 1, 0, 4, 1, 0x82, 1, 4, 1536, 4, 2, 32, 4, 0, 0, 1};
    if (!zi_san_alternate_needs_transfer(pcm, 1, 0, -1) ||
        zi_san_alternate_needs_transfer(pcm, -1, 0, -1) ||
        zi_san_alternate_needs_transfer(pcm, 1, 2, -1) ||
        zi_san_alternate_needs_transfer(pcm, 1, 0, 2)) return false;
    pcm.feedback = 0x81;
    return !zi_san_alternate_needs_transfer(pcm, 1, 0, -1);
}());

constexpr bool zi_san_high_rate(bool zisan, int rate, int packets_per_second) {
    return zisan && packets_per_second == 8000 && (rate == 1411200 || rate == 1536000);
}

constexpr bool zi_san_dop256(bool zisan, int rate, int packets_per_second) {
    return zisan && packets_per_second == 8000 && (rate == 705600 || rate == 768000);
}

constexpr bool can_resize_output_pool(bool zisan, bool dop, int rate, int packets_per_second) {
    return zi_san_high_rate(zisan, rate, packets_per_second) ||
        (dop && zi_san_dop256(zisan, rate, packets_per_second));
}

constexpr bool zi_san_dsd1024(const Endpoint& endpoint, int rate, int packets_per_second) {
    return zi_san_high_rate(endpoint.ziSan, rate, packets_per_second) && endpoint.rawDsd &&
        endpoint.configuration == 1 && endpoint.control == 0 && endpoint.clock == 4 &&
        endpoint.stream == 1 && endpoint.alt == 4 && endpoint.out == 1 && endpoint.feedback == 0x82 &&
        endpoint.channels == 2 && endpoint.bits == 32 && endpoint.subslot == 4;
}

constexpr size_t output_queue_depth(bool zisan, bool raw, int rate, int packets_per_second) {
    if (!zi_san_high_rate(zisan, rate, packets_per_second)) return 5;
    // High-rate PCM drained its 20 ms queue during a 24.5 ms pause in
    // service. Request 32 ms, subject to the usbfs memory limit.
    return raw ? 12 : 8;
}
constexpr size_t output_queue_slots(size_t base_slots, int packets) {
    return base_slots * kPackets / packets;
}

constexpr bool may_recover_output_memory(bool zisan, int rate, int packets_per_second, int error, bool dop = false) {
    return error == ENOMEM && can_resize_output_pool(zisan, dop, rate, packets_per_second);
}

static_assert(output_queue_slots(12, 16) * 16 == 384);
static_assert(output_queue_slots(12, 8) * 8 == 384);
static_assert(output_queue_slots(5, 4) * 4 == 160);
static_assert(may_recover_output_memory(true, 1536000, 8000, ENOMEM));
static_assert(!may_recover_output_memory(false, 1411200, 8000, ENOMEM));
static_assert(!may_recover_output_memory(true, 44100, 8000, ENOMEM));
static_assert(!may_recover_output_memory(true, 1411200, 8000, ENODEV));
static_assert(!may_recover_output_memory(true, 1411200, 8000, EPIPE));
static_assert(output_queue_depth(true, true, 1411200, 8000) == 12);
static_assert(output_queue_depth(true, true, 1536000, 8000) == 12);
static_assert(output_queue_depth(true, false, 1536000, 8000) == 8);
static_assert(output_queue_depth(true, false, 1411200, 8000) == 8);
static_assert(output_queue_depth(true, false, 768000, 8000) == 5);
static_assert(output_queue_depth(false, false, 1536000, 8000) == 5);
static_assert(output_queue_depth(false, true, 1411200, 8000) == 5);
static_assert(output_queue_depth(true, true, 705600, 8000) == 5);
static_assert(output_queue_depth(true, true, 1411200, 1000) == 5);

struct Urb {
    std::unique_ptr<usbdevfs_urb, decltype(&std::free)> request{nullptr, &std::free};
    std::vector<uint8_t> data;
    unsigned input_frames = 0, preroll_frames = 0;
    bool active = false;

    void init(int endpoint, unsigned packets, unsigned capacity) {
        request.reset(static_cast<usbdevfs_urb*>(std::calloc(1,
            sizeof(usbdevfs_urb) + packets * sizeof(usbdevfs_iso_packet_desc))));
        if (!request) throw std::bad_alloc();
        data.resize(capacity * packets);
        request->type = USBDEVFS_URB_TYPE_ISO;
        request->endpoint = static_cast<uint8_t>(endpoint);
        request->flags = USBDEVFS_URB_ISO_ASAP;
        request->buffer = data.data();
        request->usercontext = this;
    }
};

class Transport {
public:
    Transport(Endpoint endpoint, int rate) : endpoint_(endpoint), rate_(rate),
        frame_bytes_(endpoint.channels * endpoint.subslot), input_bytes_(endpoint.channels * (endpoint.bits / 8)) {}
    ~Transport() { close(); }

    void open_clock_control(int source) {
        duplicate_fd(source);
        claim_control();
    }

    void open(int source) {
        duplicate_fd(source);
        const int packet_base = base_packets(fd_);
        packet_rate_ = packet_base >> (endpoint_.interval - 1);
        nominal_ = static_cast<double>(rate_) / packet_rate_;
        feedback_rate_ = nominal_;
        if (std::ceil(nominal_) * frame_bytes_ > endpoint_.packet)
            throw std::runtime_error("USB 交替设置的包容量不足");
        uint8_t configured = 0;
        if (control(0x80, 8, 0, 0, &configured, 1) != 1 || configured != endpoint_.configuration)
            throw std::runtime_error("USB 实际配置与描述符不匹配");

        claim_control();
        claim(endpoint_.stream);
        claimed_stream_ = true;
        set_alt(0);
        if (endpoint_.ziSan) {
            read_zi_san_range();
            const auto hz = static_cast<unsigned>(rate_);
            if (range_min_ && range_max_) {
                if (hz < range_min_ || hz > range_max_ || (range_step_ && (hz - range_min_) % range_step_))
                    throw std::runtime_error("ZiSan 已认领的时钟范围不支持此采样率");
            } else if (hz > 768000) {
                throw std::runtime_error("ZiSan 高频模式需要在独占认领后核实 UAC2 时钟范围");
            }
        }
        original_clock_ = get_clock();
        if (original_clock_ != static_cast<unsigned>(rate_)) {
            clock_changed_ = true;
            set_clock(rate_);
        }
        clock_before_streaming_alt_ = get_clock();
        if (clock_before_streaming_alt_ != static_cast<unsigned>(rate_))
            throw std::runtime_error("UAC2 DAC 时钟回读与目标不一致");
        base_output_slots_ = output_queue_depth(endpoint_.ziSan, endpoint_.rawDsd, rate_, packet_rate_);
        const bool prebuffer_pcm = zi_san_high_rate(endpoint_.ziSan, rate_, packet_rate_) &&
            !endpoint_.rawDsd && endpoint_.bits == 32 && endpoint_.channels == 2 && endpoint_.subslot == 4;
        const bool prebuffer_dsd = zi_san_dsd1024(endpoint_, rate_, packet_rate_);
        if (prebuffer_dsd) base_output_slots_ = kZiSanDsdQueueSlotsAt32Packets;
        if (prebuffer_pcm || prebuffer_dsd) {
            // Build and touch the buffers while the stream is still at alt 0.
            // Use the 16-microframe request already accepted on the real DAC.
            initial_output_packets_ = kZiSanHighRateInitialPackets;
            prepare_output_urbs(initial_output_packets_);
            feedback_.init(endpoint_.feedback, 1, endpoint_.feedbackPacket);
            const auto startup_bytes = prebuffer_dsd ? kZiSanDsdStartupBytes : kZiSanPcmStartupBytes;
            java_input_.reserve(startup_bytes);
            pending_.reserve(startup_bytes + endpoint_.packet * initial_output_packets_);
        }
        set_alt(endpoint_.alt);
        streaming_alt_at_ = Clock::now();
        clock_after_streaming_alt_ = get_clock();
        if (clock_after_streaming_alt_ != static_cast<unsigned>(rate_))
            throw std::runtime_error("UAC2 DAC 切换接口后的时钟回读与目标不一致");
        if (endpoint_.clockValidity) {
            for (int attempt = 0; attempt < 5; ++attempt) {
                uint8_t valid = 0;
                const int result = control(0xa1, 1, 0x200, endpoint_.clock << 8 | endpoint_.control, &valid, 1);
                if (result == 1 && valid == 1) {
                    clock_valid_ = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(8));
            }
            if (!clock_valid_) throw std::runtime_error("UAC2 DAC 时钟尚未锁定");
        }
        uint8_t actual_alt = 0;
        const int alternate_result = control(0x81, 10, 0, endpoint_.stream, &actual_alt, 1);
        alternate_readback_ = alternate_result == 1 ? actual_alt : -1;
        alternate_read_error_ = alternate_result < 0 ? errno : 0;
        // ZiSan firmware 0x019b ACKs SET_INTERFACE and returns zero to
        // GET_INTERFACE even when the kernel activated a nonzero alternate.
        if (alternate_readback_ != endpoint_.alt && endpoint_.ziSan && alternate_readback_ == 0)
            kernel_alternate_ = kernel_alternate();
        // Some Android builds hide the kernel alternate in sysfs. The successful
        // SETINTERFACE on the claimed stream allowed the kernel to enable the
        // endpoints, but require actual transfers before reporting confirmation.
        alternate_needs_transfer_ = zi_san_alternate_needs_transfer(
            endpoint_, alternate_result, alternate_readback_, kernel_alternate_);
        if (alternate_readback_ != endpoint_.alt && kernel_alternate_ != endpoint_.alt && !alternate_needs_transfer_)
            throw std::runtime_error("USB 交替设置回读失败，目标 " + std::to_string(endpoint_.alt) +
                "，实际 " + std::to_string(alternate_readback_) + "，control=" +
                std::to_string(alternate_result) + "，errno=" + std::to_string(alternate_read_error_) +
                "，kernel=" + std::to_string(kernel_alternate_));

        if (!prebuffer_pcm && !prebuffer_dsd) {
            prepare_output_urbs(initial_output_packets_);
            feedback_.init(endpoint_.feedback, 1, endpoint_.feedbackPacket);
        }
    }

    void write(const uint8_t* bytes, size_t size) {
        check_cancel();
        if (finished_) throw std::runtime_error("USB PCM 已排空");
        if (size == 0) return;
        if (size % input_bytes_) throw std::runtime_error("USB PCM 数据未对齐");
        if(dop_){
            size_t width=input_bytes_/2;
            if(size%(input_bytes_*2))throw std::invalid_argument("DoP 帧必须成对");
            for(size_t i=0;i<size;i+=width){
                int marker=(i/input_bytes_)%2?0xfa:0x05;
                if(bytes[i+width-1]!=marker||(width==4&&bytes[i]!=0))
                    throw std::invalid_argument("DoP 标记错误，已停止输出");
            }
        }
        if (first_write_from_alt_us_.load(std::memory_order_relaxed) < 0) {
            first_write_input_frames_.store(size / input_bytes_, std::memory_order_relaxed);
            stamp_from_alt(first_write_from_alt_us_);
        }
        if (input_bytes_ == frame_bytes_) {
            pending_.insert(pending_.end(), bytes, bytes + size);
        } else {
            // UAC Type I PCM pads the low bits of the little-endian subslot.
            // Keep every original sample bit, without gain or quantization.
            const size_t sample_bytes = endpoint_.bits / 8;
            const size_t padding = endpoint_.subslot - sample_bytes;
            const auto first = pending_.size();
            pending_.resize(first + (size / sample_bytes) * endpoint_.subslot, 0);
            auto* out = pending_.data() + first;
            for (size_t position = 0; position < size; position += sample_bytes, out += endpoint_.subslot)
                std::memcpy(out + padding, bytes + position, sample_bytes);
        }
        pump(false);
        pending_.erase(pending_.begin(), pending_.begin() + static_cast<ptrdiff_t>(pending_offset_));
        pending_offset_ = 0;
    }

    void finish() {
        check_cancel();
        if (finished_) return;
        pump(true);
        while (has_output()) wait();
        if (submitted_.load() && !feedback_packets_.load())
            throw std::runtime_error("USB DAC 未返回有效异步反馈");
        finished_ = true;
    }

    void enable_dop() {
        switch (rate_) {
        case 176400: case 192000:
        case 352800: case 384000:
        case 705600: case 768000:
        case 1411200: case 1536000:
        case 2822400: case 3072000:
            break;
        default:
            throw std::invalid_argument("DoP 载波规格不符");
        }
        if (streaming_ || endpoint_.rawDsd || endpoint_.channels != 2 ||
            (endpoint_.bits != 24 && endpoint_.bits != 32) ||
            (endpoint_.subslot != 3 && endpoint_.subslot != 4) ||
            endpoint_.subslot < endpoint_.bits / 8)
            throw std::invalid_argument("DoP 载波规格不符");
        if (!dop_ && zi_san_dop256(endpoint_.ziSan, rate_, packet_rate_)) {
            // DoP is selected after open but before the first write. The 20 ms
            // queue drained on this DAC, so reserve more time before submitting.
            base_output_slots_ = kZiSanDopQueueSlotsAt32Packets;
            prepare_output_urbs(initial_output_packets_);
        }
        dop_ = true;
    }

    void enable_payload_audit() {
        if (streaming_ || sparse_audit_.load() ||
            (!dop_ && (endpoint_.rawDsd || endpoint_.channels != 2 || endpoint_.subslot != 4)))
            throw std::invalid_argument(dop_ ? "DoP payload audit requires an idle DoP stream" :
                "PCM payload audit requires an idle stereo 32-bit USB subslot");
        payload_audit_.store(true);
    }

    void enable_sparse_payload_audit(int left_hz, int right_hz) {
        if (streaming_ || payload_audit_.load() || sparse_audit_.load() || endpoint_.rawDsd ||
            endpoint_.channels != 2 || endpoint_.subslot != 4 || endpoint_.bits != 32)
            throw std::invalid_argument("Sparse PCM audit requires idle stereo PCM32");
        const int source_family = rate_ % 48000 == 0 ? 48000 : 44100;
        sparse_stride_ = std::max(1, rate_ / source_family);
        sparse_hz_ = {left_hz, right_hz};
        for (unsigned ch = 0; ch < 2; ++ch) {
            if (sparse_hz_[ch] <= 0 || 2.0 * sparse_hz_[ch] * sparse_stride_ >= rate_)
                throw std::invalid_argument("Sparse PCM audit frequency outside sample bandwidth");
            sparse_coeff_[ch] = 2 * std::cos(2 * std::numbers::pi * sparse_hz_[ch] * sparse_stride_ / rate_);
        }
        sparse_windows_.reserve(120);
        sparse_audit_.store(true);
    }

    void cancel() { cancelled_.store(true); }

    void prepare_processed_dsd_preroll(int milliseconds = kZiSanDsdPrerollMs) {
        if (preroll_configured_) return;
        if (streaming_ || !zi_san_dsd1024(endpoint_, rate_, packet_rate_) ||
            (milliseconds != kZiSanDsdPrerollMs && milliseconds != kZiSanDsdReferencePrerollMs))
            throw std::invalid_argument("DSD preroll requires idle ZiSan 019b raw DSD1024");
        preroll_configured_ = true;
        preroll_remaining_ = packet_rate_ * milliseconds / 1000;
    }

    std::array<jlong, 2> progress() const {
        return {static_cast<jlong>(submitted_.load()), static_cast<jlong>(completed_.load())};
    }

    void write_from_java(JNIEnv* env, jbyteArray bytes, jint offset, jint length) {
        check_cancel();
        if (finished_) throw std::runtime_error("USB PCM 已排空");
        if (!bytes || offset < 0 || length < 0)
            throw std::invalid_argument("USB 音频数组范围无效");
        const jint array_length = env->GetArrayLength(bytes);
        if (env->ExceptionCheck()) return;
        if (offset > array_length || length > array_length - offset)
            throw std::out_of_range("USB 音频数组范围无效");
        if (length == 0) return;
        if (!input_bytes_ || size_t(length) % input_bytes_)
            throw std::invalid_argument("USB PCM 数据未对齐");

        // Keep one logical first write for the entire 120 ms media prefill.
        // Only the verified ZiSan raw DSD1024 alternate needs a larger batch.
        size_t max_write = kMaxJavaCopyBytes;
        if (first_write_input_frames_.load(std::memory_order_relaxed) == 0 &&
            zi_san_dsd1024(endpoint_, rate_, packet_rate_))
            max_write = size_t(rate_) * kZiSanDsdStartupMs / 1000 * input_bytes_;
        if (size_t(length) > max_write)
            throw std::invalid_argument(max_write == kMaxJavaCopyBytes ?
                "USB PCM 写入块不能超过 1 MiB" : "ZiSan DSD 首个写入块不能超过 120 ms");

        java_input_.resize(length);
        const auto region_limit = static_cast<jint>(kMaxJavaCopyBytes / input_bytes_ * input_bytes_);
        for (jint copied = 0; copied < length;) {
            const jint region = std::min(region_limit, length - copied);
            env->GetByteArrayRegion(bytes, offset + copied, region,
                                    reinterpret_cast<jbyte*>(java_input_.data() + copied));
            if (env->ExceptionCheck()) return;
            check_cancel();
            copied += region;
        }
        // No USB queue changes until all Java bytes have been copied successfully.
        write(java_input_.data(), java_input_.size());
    }

    std::string stats() const {
        const auto min_frames = min_packet_frames_.load();
        const auto ppm_min = minimum_feedback_ppm_.load();
        const auto ppm_max = maximum_feedback_ppm_.load();
        const int output_packets = output_packets_per_urb_.load();
        const size_t slot_count = output_pool_slots_.load();
        const size_t memory_packet_limit = output_memory_packet_limit_.load();
        const size_t queue_slots = memory_packet_limit ? std::min(slot_count, memory_packet_limit / output_packets)
                                                      : slot_count;
        return "{\"rate\":" + std::to_string(rate_) + ",\"channels\":" + std::to_string(endpoint_.channels) +
            ",\"bits\":" + std::to_string(endpoint_.bits) + ",\"subslotBytes\":" + std::to_string(endpoint_.subslot) + ",\"alt\":" + std::to_string(endpoint_.alt) +
            ",\"clockRate\":" + std::to_string(rate_) +
            ",\"originalClockRate\":" + std::to_string(original_clock_) +
            ",\"clockSetCurIssued\":" + (clock_changed_ ? "true" : "false") +
            ",\"clockBeforeStreamingAlt\":" + std::to_string(clock_before_streaming_alt_) +
            ",\"clockAfterStreamingAlt\":" + std::to_string(clock_after_streaming_alt_) +
            ",\"altReadback\":" + (alternate_readback_ < 0 ? "null" : std::to_string(alternate_readback_)) +
            ",\"altReadError\":" + std::to_string(alternate_read_error_) +
            ",\"kernelAlt\":" + (kernel_alternate_ < 0 ? "null" : std::to_string(kernel_alternate_)) +
            ",\"altVerifiedBy\":\"" + alternate_evidence() + "\"" +
            ",\"claimedGetRangeBytes\":" + std::to_string(range_bytes_) +
            ",\"claimedGetRangeError\":" + std::to_string(range_error_) +
            ",\"claimedRangeMin\":" + std::to_string(range_min_) +
            ",\"claimedRangeMax\":" + std::to_string(range_max_) +
            ",\"claimedRangeStep\":" + std::to_string(range_step_) +
            ",\"clockVerified\":true,\"outEndpoint\":" + std::to_string(endpoint_.out) +
            ",\"clockValidity\":" + (clock_valid_ ? "true" : "null") +
            ",\"format\":\"" + (dop_ ? "DoP" : endpoint_.rawDsd ? "DSD_U32_BE" : "PCM") + "\"" +
            ",\"dsdRate\":" + std::to_string(dop_ ? rate_ * 16 : endpoint_.rawDsd ? rate_ * 32 : 0) +
            ",\"feedbackEndpoint\":" + std::to_string(endpoint_.feedback) +
            ",\"submittedFrames\":" + std::to_string(submitted_.load()) +
            ",\"completedFrames\":" + std::to_string(completed_.load()) +
            ",\"completedPackets\":" + std::to_string(packets_.load()) +
            ",\"feedbackPackets\":" + std::to_string(feedback_packets_.load()) +
            ",\"invalidFeedbackPackets\":" + std::to_string(invalid_feedback_.load()) +
            ",\"scheduledFrames\":" + std::to_string(scheduled_.load()) +
            ",\"errors\":" + std::to_string(errors_.load()) +
            ",\"packetsPerSecond\":" + std::to_string(packet_rate_) +
            ",\"outputInitialPacketsPerUrb\":" + std::to_string(initial_output_packets_) +
            ",\"outputPacketsPerUrb\":" + std::to_string(output_packets) +
            ",\"outputSubmitMemoryFallbacks\":" + std::to_string(output_memory_fallbacks_.load()) +
            ",\"firstRejectedOutputUrbBytes\":" + std::to_string(first_rejected_output_bytes_.load()) +
            ",\"outputMemoryPacketLimit\":" + std::to_string(memory_packet_limit) +
            ",\"outputMemoryBackpressureRetries\":" + std::to_string(output_memory_backpressure_retries_.load()) +
            ",\"outputMemoryGateWaits\":" + std::to_string(output_memory_gate_waits_.load()) +
            ",\"outputMemoryProbeAccepted\":" + std::to_string(output_memory_probe_accepted_.load()) +
            ",\"outputMemoryProbeRejected\":" + std::to_string(output_memory_probe_rejected_.load()) +
            ",\"outputQueueUrbCapacity\":" + std::to_string(queue_slots) +
            ",\"outputQueueBudgetUs\":" + std::to_string(packet_rate_ ? queue_slots * output_packets * 1000000ULL / packet_rate_ : 0) +
            ",\"peakOutputUrbsSubmittedNotReaped\":" + std::to_string(peak_out_urbs_.load()) +
            ",\"peakOutputPacketsSubmittedNotReaped\":" + std::to_string(peak_out_packets_.load()) +
            ",\"firstOutputEnomemFromAltUs\":" + std::to_string(first_out_enomem_us_.load()) +
            ",\"firstOutputEnomemMediaCompletedFrames\":" + std::to_string(first_out_enomem_media_completed_.load()) +
            ",\"firstOutputEnomemActivePackets\":" + std::to_string(first_out_enomem_active_packets_.load()) +
            ",\"firstOutputEnomemRequestedPackets\":" + std::to_string(first_out_enomem_requested_packets_.load()) +
            ",\"minimumPacketFrames\":" + std::to_string(min_frames == INT32_MAX ? 0 : min_frames) +
            ",\"maximumPacketFrames\":" + std::to_string(max_packet_frames_.load()) +
            ",\"feedbackMinimumPpm\":" + std::to_string(ppm_min == INT32_MAX ? 0 : ppm_min) +
            ",\"feedbackMaximumPpm\":" + std::to_string(ppm_max == INT32_MIN ? 0 : ppm_max) +
            ",\"maxFeedbackReapGapUs\":" + std::to_string(max_feedback_gap_us_.load()) +
            ",\"maxOutputReapGapUs\":" + std::to_string(max_reap_gap_us_.load()) +
            ",\"altToFirstWriteUs\":" + std::to_string(first_write_from_alt_us_.load()) +
            ",\"altToFirstFeedbackSubmitUs\":" + std::to_string(first_feedback_from_alt_us_.load()) +
            ",\"altToFirstOutAttemptUs\":" + std::to_string(first_out_attempt_from_alt_us_.load()) +
            ",\"altToFirstOutSubmitUs\":" + std::to_string(first_out_submit_from_alt_us_.load()) +
            ",\"altToFirstOutReapUs\":" + std::to_string(first_out_reap_from_alt_us_.load()) +
            ",\"firstOutInputFrames\":" + std::to_string(first_out_input_frames_.load()) +
            ",\"firstWriteInputFrames\":" + std::to_string(first_write_input_frames_.load()) +
            ",\"firstMediaQueuedPackets\":" + std::to_string(first_media_queued_packets_.load()) +
            ",\"prerollSubmittedPackets\":" + std::to_string(preroll_submitted_packets_.load()) +
            ",\"prerollCompletedPackets\":" + std::to_string(preroll_completed_packets_.load()) +
            ",\"prerollSubmittedFrames\":" + std::to_string(preroll_submitted_frames_.load()) +
            ",\"prerollCompletedFrames\":" + std::to_string(preroll_completed_frames_.load()) +
            ",\"altToFirstMediaOutSubmitUs\":" + std::to_string(first_media_submit_from_alt_us_.load()) +
            ",\"altToFirstMediaOutReapUs\":" + std::to_string(first_media_reap_from_alt_us_.load()) +
            ",\"outputQueueDrainsWhileFeeding\":" + std::to_string(feed_drains_.load()) +
            ",\"firstFeedingDrainFromAltUs\":" + std::to_string(first_feed_drain_us_.load()) +
            ",\"firstFeedingDrainMediaCompletedFrames\":" + std::to_string(first_feed_drain_media_completed_.load()) +
            ",\"firstFeedingDrainMaxOutReapGapUs\":" + std::to_string(first_feed_drain_max_gap_us_.load()) +
            payload_stats() + sparse_stats() + "}";
    }

private:
    const char* alternate_evidence() const {
        if (alternate_needs_transfer_)
            return completed_.load() > 0 && feedback_packets_.load() > 0
                ? "set-interface-feedback" : "set-interface-pending";
        return kernel_alternate_ == endpoint_.alt ? "kernel" : "device";
    }

    struct PayloadWindow {
        uint64_t hash = 14695981039346656037ull;
        unsigned frames = 0;
        std::array<unsigned, 2> nonzero{};
        std::array<unsigned, 2> negative{};
        std::array<unsigned, 2> occupied_tenths{};
    };

    struct DopPayloadAudit {
        uint64_t packets = 0, wire_frames = 0, media_frames = 0;
        uint64_t non_idle_media_frames = 0, tail_idle_errors = 0;
        uint64_t marker_errors = 0, stereo_marker_errors = 0, padding_errors = 0;
        int first_marker = -1, last_media_marker = -1, last_wire_marker = -1;
    };

    void audit_dop_payload(const Urb& urb) {
        std::lock_guard lock(payload_mutex_);
        auto& audit = dop_payload_;
        const auto* data = static_cast<const uint8_t*>(urb.request->buffer);
        const size_t width = endpoint_.subslot;
        size_t media_remaining = urb.input_frames;
        for (int packet = 0; packet < urb.request->number_of_packets; ++packet) {
            const size_t length = urb.request->iso_frame_desc[packet].length;
            for (size_t offset = 0; offset < length; offset += frame_bytes_) {
                const auto* left = data + offset + width;
                const auto* right = left + width;
                const uint8_t expected = audit.wire_frames % 2 ? 0xfa : 0x05;
                const uint8_t left_marker = left[-1], right_marker = right[-1];
                const bool non_idle = le(left - 3, 2) != 0x6969 || le(right - 3, 2) != 0x6969;
                if (audit.wire_frames == 0) audit.first_marker = left_marker;
                audit.last_wire_marker = left_marker;
                if (media_remaining) {
                    --media_remaining;
                    ++audit.media_frames;
                    audit.last_media_marker = left_marker;
                    audit.non_idle_media_frames += non_idle;
                } else {
                    audit.tail_idle_errors += non_idle;
                }
                audit.marker_errors += left_marker != expected || right_marker != expected;
                audit.stereo_marker_errors += left_marker != right_marker;
                audit.padding_errors += width == 4 && (left[-4] || right[-4]);
                ++audit.wire_frames;
            }
            data += length;
            ++audit.packets;
        }
    }

    std::string dop_payload_stats() const {
        const auto& audit = dop_payload_;
        const auto marker = [](int value) { return value < 0 ? "null" : std::to_string(value); };
        return ",\"dopPayloadTap\":\"iso_urb_submitted\",\"dopPayloadFrames\":" + std::to_string(audit.media_frames) +
            ",\"dopPayloadPackets\":" + std::to_string(audit.packets) +
            ",\"dopWireFrames\":" + std::to_string(audit.wire_frames) +
            ",\"dopPaddingFrames\":" + std::to_string(audit.wire_frames - audit.media_frames) +
            ",\"dopMarkerErrors\":" + std::to_string(audit.marker_errors) +
            ",\"dopStereoMarkerErrors\":" + std::to_string(audit.stereo_marker_errors) +
            ",\"dopPaddingErrors\":" + std::to_string(audit.padding_errors) +
            ",\"dopNonIdleMediaFrames\":" + std::to_string(audit.non_idle_media_frames) +
            ",\"dopTailIdleErrors\":" + std::to_string(audit.tail_idle_errors) +
            ",\"dopFirstMarker\":" + marker(audit.first_marker) +
            ",\"dopLastMediaMarker\":" + marker(audit.last_media_marker) +
            ",\"dopLastWireMarker\":" + marker(audit.last_wire_marker);
    }

    void audit_payload(const uint8_t* data, size_t frames) {
        std::lock_guard lock(payload_mutex_);
        for (size_t frame = 0; frame < frames && payload_windows_.size() < 120; ++frame, data += 8) {
            auto& window = current_payload_;
            const unsigned span = (window.frames * 10u) / rate_;
            for (unsigned ch = 0; ch < 2; ++ch) {
                const auto* sample = data + ch * 4;
                for (unsigned byte = 0; byte < 4; ++byte)
                    window.hash = (window.hash ^ sample[byte]) * 1099511628211ull;
                if (sample[0] || sample[1] || sample[2] || sample[3]) {
                    ++window.nonzero[ch];
                    window.occupied_tenths[ch] |= 1u << span;
                }
                if (sample[3] & 128) ++window.negative[ch];
            }
            if (++window.frames == static_cast<unsigned>(rate_ / 2)) {
                payload_windows_.push_back(window);
                window = {};
            }
        }
    }

    std::string payload_stats() const {
        if (!payload_audit_.load()) return {};
        std::lock_guard lock(payload_mutex_);
        if (dop_) return dop_payload_stats();
        std::string stats = ",\"payloadTap\":\"iso_urb_submitted\",\"payloadWindows\":[";
        for (size_t i = 0; i < payload_windows_.size(); ++i) {
            const auto& window = payload_windows_[i];
            if (i) stats += ',';
            stats += "[\"" + std::to_string(window.hash) + "\"," + std::to_string(window.frames) +
                "," + std::to_string(window.nonzero[0]) + "," + std::to_string(window.nonzero[1]) +
                "," + std::to_string(window.negative[0]) + "," + std::to_string(window.negative[1]) +
                "," + std::to_string(window.occupied_tenths[0]) + "," + std::to_string(window.occupied_tenths[1]) + "]";
        }
        return stats + ']';
    }

    struct SparseChannel {
        double previous = 0, earlier = 0, squared = 0;
    };
    struct SparseWindow {
        uint64_t first_frame = 0;
        unsigned samples = 0;
        std::array<double, 2> rms_db{}, tone_db{};
    };

    void audit_sparse(const uint8_t* data, size_t frames, uint64_t start) {
        const uint64_t end = start + frames;
        const unsigned window_frames = rate_ / 50;
        while (sparse_next_frame_ < end && sparse_window_start_ / rate_ < 120) {
            const auto* frame = data + (sparse_next_frame_ - start) * 8;
            for (unsigned ch = 0; ch < 2; ++ch) {
                const double sample = std::bit_cast<int32_t>(le(frame + 4 * ch, 4)) / 2147483648.0;
                auto& channel = sparse_channel_[ch];
                const double next = sample + sparse_coeff_[ch] * channel.previous - channel.earlier;
                channel.earlier = channel.previous;
                channel.previous = next;
                channel.squared += sample * sample;
            }
            ++sparse_sample_count_;
            sparse_next_frame_ += sparse_stride_;
            if (sparse_next_frame_ < sparse_window_start_ + window_frames) continue;
            SparseWindow result{sparse_window_start_, sparse_sample_count_};
            const auto db = [](double value) { return 20 * std::log10(std::max(1e-12, value)); };
            for (unsigned ch = 0; ch < 2; ++ch) {
                const auto& c = sparse_channel_[ch];
                const double power = c.previous * c.previous + c.earlier * c.earlier -
                    sparse_coeff_[ch] * c.previous * c.earlier;
                result.rms_db[ch] = db(std::sqrt(c.squared / result.samples));
                result.tone_db[ch] = db(2 * std::sqrt(std::max(0.0, power)) / result.samples);
                sparse_channel_[ch] = {};
            }
            sparse_sample_count_ = 0;
            sparse_window_start_ += rate_;
            sparse_next_frame_ = sparse_window_start_;
            // The writer never holds the lock while inspecting audio samples.
            std::lock_guard lock(payload_mutex_);
            sparse_windows_.push_back(result);
        }
    }

    std::string sparse_stats() const {
        if (!sparse_audit_.load()) return {};
        std::vector<SparseWindow> windows;
        {
            std::lock_guard lock(payload_mutex_);
            windows = sparse_windows_;
        }
        std::string stats = ",\"payloadSparseTap\":\"iso_urb_submitted\",\"payloadSparseFrequenciesHz\":[" +
            std::to_string(sparse_hz_[0]) + "," + std::to_string(sparse_hz_[1]) +
            "],\"payloadSparseWindowFrames\":" + std::to_string(rate_ / 50) +
            ",\"payloadSparseStrideFrames\":" + std::to_string(sparse_stride_) + ",\"payloadSparseWindows\":[";
        for (size_t i = 0; i < windows.size(); ++i) {
            const auto& w = windows[i];
            if (i) stats += ',';
            stats += "[" + std::to_string(w.first_frame) + "," + std::to_string(w.samples) + "," +
                std::to_string(w.rms_db[0]) + "," + std::to_string(w.rms_db[1]) + "," +
                std::to_string(w.tone_db[0]) + "," + std::to_string(w.tone_db[1]) + "]";
        }
        return stats + ']';
    }

    // The USB pump is the single writer. Statistics are sampled by the UI.
    static void observe_min(std::atomic<int>& cell, int sample) {
        if (sample < cell.load(std::memory_order_relaxed)) cell.store(sample, std::memory_order_relaxed);
    }

    static void observe_max(std::atomic<int>& cell, int sample) {
        if (sample > cell.load(std::memory_order_relaxed)) cell.store(sample, std::memory_order_relaxed);
    }

    void stamp_from_alt(std::atomic<int>& cell) const {
        if (cell.load(std::memory_order_relaxed) < 0)
            cell.store(gap_us(Clock::now(), streaming_alt_at_), std::memory_order_relaxed);
    }

    static int gap_us(Clock::time_point now, Clock::time_point previous) {
        const auto us = std::chrono::duration_cast<std::chrono::microseconds>(now - previous).count();
        return static_cast<int>(std::min<int64_t>(us, INT32_MAX));
    }

    int control(uint8_t type, uint8_t request, uint16_t value, uint16_t index, void* data, uint16_t size) {
        usbdevfs_ctrltransfer transfer{type, request, value, index, size, 500, data};
        const int result = ioctl(fd_, USBDEVFS_CONTROL, &transfer);
        const int error = errno;
        // DC-Elite needs 1–2 ms between class messages (Linux ALSA
        // 5caf27a2bf7f). Keep the same bounded gap for UAC2 class access.
        if ((type & 0x60) == 0x20) std::this_thread::sleep_for(std::chrono::milliseconds(2));
        errno = error;
        return result;
    }

    int kernel_alternate() const {
        struct stat info{};
        if (fstat(fd_, &info) != 0 || !S_ISCHR(info.st_mode) || major(info.st_rdev) != 189) return -1;
        const unsigned bus = minor(info.st_rdev) / 128 + 1;
        const unsigned address = minor(info.st_rdev) % 128 + 1;
        const std::string devices = "/sys/bus/usb/devices/";
        const std::unique_ptr<DIR, decltype(&closedir)> directory(opendir(devices.c_str()), &closedir);
        if (!directory) return -1;
        while (const auto* item = readdir(directory.get())) {
            const std::string name = item->d_name;
            if (name.empty() || name[0] == '.' || name.find(':') != std::string::npos) continue;
            const std::string path = devices + name;
            unsigned current_bus = 0, current_address = 0;
            if (!(std::ifstream(path + "/busnum") >> current_bus) || current_bus != bus ||
                !(std::ifstream(path + "/devnum") >> current_address) || current_address != address) continue;
            int alt = -1;
            const std::string interface_path = path + ":" + std::to_string(endpoint_.configuration) +
                "." + std::to_string(endpoint_.stream) + "/bAlternateSetting";
            if (std::ifstream(interface_path) >> alt) return alt;
        }
        return -1;
    }

    void read_zi_san_range() {
        uint8_t bytes[14]{};
        range_bytes_ = control(0xa1, 2, 0x100, endpoint_.clock << 8 | endpoint_.control, bytes, sizeof(bytes));
        if (range_bytes_ < 0) range_error_ = errno;
        if (range_bytes_ == static_cast<int>(sizeof(bytes)) && le(bytes, 2) == 1) {
            range_min_ = le(bytes + 2, 4);
            range_max_ = le(bytes + 6, 4);
            range_step_ = le(bytes + 10, 4);
        }
    }

    unsigned get_clock() {
        uint8_t bytes[4]{};
        const int result = control(0xa1, 1, 0x100, endpoint_.clock << 8 | endpoint_.control, bytes, sizeof(bytes));
        if (result != 4) fail("读取 UAC2 Clock Source 频率", result < 0 ? errno : EPROTO);
        return le(bytes, 4);
    }

    void set_clock(unsigned hz) {
        uint8_t bytes[]{uint8_t(hz), uint8_t(hz >> 8), uint8_t(hz >> 16), uint8_t(hz >> 24)};
        const int result = control(0x21, 1, 0x100, endpoint_.clock << 8 | endpoint_.control, bytes, sizeof(bytes));
        if (result != 4) fail("写入 UAC2 Clock Source 频率", result < 0 ? errno : EPROTO);
    }

    void set_alt(int alternate) {
        usbdevfs_setinterface requested{static_cast<unsigned>(endpoint_.stream), static_cast<unsigned>(alternate)};
        if (ioctl(fd_, USBDEVFS_SETINTERFACE, &requested) < 0) fail("设置 USB 音频交替接口");
    }

    void duplicate_fd(int source) {
        fd_ = fcntl(source, F_DUPFD_CLOEXEC, 0);
        if (fd_ < 0) fail("复制 Android 授权 USB 描述符");
    }

    void claim_control() {
        control_driver_ = driver(endpoint_.control);
        stream_driver_ = driver(endpoint_.stream);
        claim(endpoint_.control);
        claimed_control_ = true;
    }

    std::string driver(int interface) {
        usbdevfs_getdriver current{};
        current.interface = interface;
        return ioctl(fd_, USBDEVFS_GETDRIVER, &current) == 0 ? current.driver : "";
    }

    void claim(int interface) {
        unsigned number = interface;
        if (ioctl(fd_, USBDEVFS_CLAIMINTERFACE, &number) == 0) return;
        if (errno != EBUSY) fail("认领 USB 音频接口");
        auto occupied = driver(interface);
        if (occupied != "snd-usb-audio") throw std::runtime_error("USB 音频接口已被其它进程或驱动占用");
        usbdevfs_disconnect_claim claim{};
        claim.interface = number;
        claim.flags = USBDEVFS_DISCONNECT_CLAIM_IF_DRIVER;
        std::strncpy(claim.driver, occupied.c_str(), sizeof(claim.driver) - 1);
        if (ioctl(fd_, USBDEVFS_DISCONNECT_CLAIM, &claim) < 0) fail("从系统音频驱动独占认领 USB 接口");
    }

    void reconnect(int interface, const std::string& previous) noexcept {
        if (previous != "snd-usb-audio") return;
        usbdevfs_getdriver current{};
        current.interface = interface;
        if (ioctl(fd_, USBDEVFS_GETDRIVER, &current) == 0 || errno != ENODATA) return;
        usbdevfs_ioctl request{interface, USBDEVFS_CONNECT, nullptr};
        ioctl(fd_, USBDEVFS_IOCTL, &request);
    }

    void check_cancel() const {
        if (cancelled_.load()) throw std::runtime_error("USB 输出已取消");
    }

    void prepare_output_urbs(int packets) {
        // Only called before the kernel has accepted any output URB. The
        // feedback URB is allocated separately and its address stays stable.
        std::deque<Urb> replacement(output_queue_slots(base_output_slots_, packets));
        for (auto& urb : replacement) urb.init(endpoint_.out, packets, endpoint_.packet);
        out_.swap(replacement);
        output_pool_slots_.store(out_.size());
        output_packets_per_urb_.store(packets);
    }

    void grow_output_pool(int packets) {
        if (!can_resize_output_pool(endpoint_.ziSan, dop_, rate_, packet_rate_)) return;
        const size_t limit = output_memory_packet_limit_.load();
        const size_t nominal = output_queue_slots(base_output_slots_, packets);
        // Reserve one idle request to stage a probe without relaxing the cap.
        const size_t target = limit ? std::min(nominal, limit / packets + 1) : nominal;
        // Appending to a deque cannot move usbfs-owned URBs or their usercontext.
        // Only raise the userspace slot count. The existing in-flight cap remains enforced.
        while (out_.size() < target) {
            out_.emplace_back();
            out_.back().init(endpoint_.out, packets, endpoint_.packet);
        }
        output_pool_slots_.store(out_.size());
    }

    int try_submit(Urb& urb) {
        if (ioctl(fd_, USBDEVFS_SUBMITURB, urb.request.get()) < 0) return errno;
        urb.active = true;
        return 0;
    }

    [[noreturn]] void submit_failure(const char* direction, const Urb& urb, int error) {
        ++errors_;
        size_t active_count = 0, active_bytes = 0;
        for (const auto& pending : out_) {
            if (!pending.active) continue;
            ++active_count;
            active_bytes += pending.request->buffer_length;
        }
        throw std::runtime_error(std::string("提交 USB 等时传输: ") + std::strerror(error) +
            " (" + direction + " endpoint=" + std::to_string(urb.request->endpoint) +
            " errno=" + std::to_string(error) + " packets=" + std::to_string(urb.request->number_of_packets) +
            " bytes=" + std::to_string(urb.request->buffer_length) +
            " submittedFrames=" + std::to_string(submitted_.load()) +
            " completedFrames=" + std::to_string(completed_.load()) +
            " activeOut=" + std::to_string(active_count) + " activeOutBytes=" + std::to_string(active_bytes) +
            " feedbackPackets=" + std::to_string(feedback_packets_.load()) +
            " reductions=" + std::to_string(output_memory_fallbacks_.load()) +
            " memoryPacketLimit=" + std::to_string(output_memory_packet_limit_.load()) +
            " memoryRetries=" + std::to_string(output_memory_backpressure_retries_.load()) + ")");
    }

    size_t active_output_packets() const {
        size_t packets = 0;
        for (const auto& urb : out_) if (urb.active) packets += urb.request->number_of_packets;
        return packets;
    }

    void tighten_output_memory_limit(size_t packets) {
        const size_t prior_limit = output_memory_packet_limit_.load();
        output_memory_packet_limit_.store(prior_limit ? std::min(prior_limit, packets) : packets);
        next_memory_probe_ = this->packets_.load() + kMemoryProbeFirstPackets;
        memory_probe_backoff_ = kMemoryProbeFirstPackets;
    }

    bool submit_output(Urb& urb, int output_packets, bool& retried_after_reap, size_t probe_limit) {
        stamp_from_alt(first_out_attempt_from_alt_us_);
        const int error = try_submit(urb);
        if (error == ENOMEM && first_out_enomem_us_.load(std::memory_order_relaxed) < 0) {
            first_out_enomem_media_completed_.store(completed_.load());
            first_out_enomem_active_packets_.store(static_cast<int>(active_output_packets()));
            first_out_enomem_requested_packets_.store(urb.request->number_of_packets);
            stamp_from_alt(first_out_enomem_us_);
        }
        if (!error && first_out_submit_from_alt_us_.load(std::memory_order_relaxed) < 0) {
            first_out_input_frames_.store(urb.input_frames, std::memory_order_relaxed);
            stamp_from_alt(first_out_submit_from_alt_us_);
        }
        if (!error && urb.input_frames && first_media_submit_from_alt_us_.load(std::memory_order_relaxed) < 0) {
            first_media_queued_packets_.store(active_output_packets(), std::memory_order_relaxed);
            stamp_from_alt(first_media_submit_from_alt_us_);
        }
        if (probe_limit) {
            if (!error) {
                const size_t nominal = base_output_slots_ * kPackets;
                output_memory_packet_limit_.store(probe_limit < nominal ? probe_limit : 0);
                next_memory_probe_ = packets_.load() + kMemoryProbeStepPackets;
                memory_probe_backoff_ = kMemoryProbeFirstPackets;
                ++output_memory_probe_accepted_;
                return true;
            }
            if (error != ENOMEM) submit_failure("OUT", urb, error);
            // One exploratory rejection leaves the last safe limit and the
            // current URB size intact. The unsent suffix stays available.
            memory_probe_backoff_ = std::min(memory_probe_backoff_ * 2, kMemoryProbeBackoffMaxPackets);
            next_memory_probe_ = packets_.load() + memory_probe_backoff_;
            ++output_memory_probe_rejected_;
            return false;
        }
        if (!error) return true;
        if (!may_recover_output_memory(endpoint_.ziSan, rate_, packet_rate_, error, dop_))
            submit_failure("OUT", urb, error);
        if (!first_rejected_output_bytes_.load())
            first_rejected_output_bytes_.store(urb.request->buffer_length);
        const size_t busy_packets = active_output_packets();
        if (output_packets > kSmallestOutputUrbPackets) {
            const int smaller = output_packets / 2;
            if (first_out_submit_from_alt_us_.load() < 0) {
                prepare_output_urbs(smaller);
            } else {
                // Do not touch buffers or requests owned by usbfs. Idle
                // requests already have storage for the smaller group.
                if (busy_packets) tighten_output_memory_limit(busy_packets + smaller);
                grow_output_pool(smaller);
                output_packets_per_urb_.store(smaller);
            }
            ++output_memory_fallbacks_;
            return false;
        }
        if (!busy_packets || retried_after_reap) submit_failure("OUT", urb, error);
        // Retry this exact suffix once after a real OUT completion. Reaping
        // feedback does not release the memory used by queued output.
        tighten_output_memory_limit(std::max(busy_packets, static_cast<size_t>(output_packets)));
        grow_output_pool(output_packets);
        retried_after_reap = true;
        ++output_memory_backpressure_retries_;
        if (!wait_for_completion(true)) submit_failure("OUT", urb, error);
        return false;
    }

    void feedback_submit() {
        auto& req = *feedback_.request;
        req.number_of_packets = 1;
        req.buffer_length = endpoint_.feedbackPacket;
        req.iso_frame_desc[0].length = endpoint_.feedbackPacket;
        if (const int error = try_submit(feedback_)) submit_failure("feedback", feedback_, error);
        stamp_from_alt(first_feedback_from_alt_us_);
    }

    void feedback_result(const usbdevfs_urb& req) {
        const auto& packet = req.iso_frame_desc[0];
        if (req.status == 0 && packet.status == 0 && (packet.actual_length == 3 || packet.actual_length == 4)) {
            const unsigned bytes = packet.actual_length;
            const double incoming = le(feedback_.data.data(), bytes) *
                (1u << (endpoint_.interval - 1)) / (bytes == 4 ? 65536.0 : 16384.0);
            if (std::abs(incoming - nominal_) < nominal_ * .025) {
                feedback_rate_ = feedback_packets_.load() == 0 ? incoming : .875 * feedback_rate_ + .125 * incoming;
                const auto now = Clock::now();
                if (feedback_packets_.load()) observe_max(max_feedback_gap_us_, gap_us(now, last_feedback_));
                const int ppm = static_cast<int>(std::lround(1000000.0 * (incoming - nominal_) / nominal_));
                observe_min(minimum_feedback_ppm_, ppm);
                observe_max(maximum_feedback_ppm_, ppm);
                last_feedback_ = now;
                ++feedback_packets_;
            } else ++invalid_feedback_;
        } else ++invalid_feedback_;
    }

    bool reap(bool live) {
        void* done = nullptr;
        if (ioctl(fd_, USBDEVFS_REAPURBNDELAY, &done) < 0) {
            if (errno == EAGAIN || errno == EINTR) return false;
            if (!live) return false;
            ++errors_;
            fail("收取 USB 等时传输");
        }
        auto& request = *static_cast<usbdevfs_urb*>(done);
        auto& urb = *static_cast<Urb*>(request.usercontext);
        urb.active = false;
        if (!live) return true;
        if (&urb == &feedback_) {
            feedback_result(request);
            return true;
        }
        unsigned good = 0;
        for (int i = 0; i < request.number_of_packets; ++i) {
            const auto& packet = request.iso_frame_desc[i];
            if (packet.status != 0 || packet.actual_length != packet.length) continue;
            ++good;
        }
        packets_.fetch_add(good);
        if (request.status != 0 || good != static_cast<unsigned>(request.number_of_packets)) {
            errors_.fetch_add(std::max(1u, static_cast<unsigned>(request.number_of_packets) - good));
            throw std::runtime_error("USB 等时播放丢包或设备已断开");
        }
        const auto now = Clock::now();
        stamp_from_alt(first_out_reap_from_alt_us_);
        if (last_output_reap_ != Clock::time_point{}) observe_max(max_reap_gap_us_, gap_us(now, last_output_reap_));
        last_output_reap_ = now;
        if (urb.preroll_frames) {
            preroll_completed_packets_.fetch_add(good);
            preroll_completed_frames_.fetch_add(urb.preroll_frames);
        } else if (urb.input_frames) {
            stamp_from_alt(first_media_reap_from_alt_us_);
            completed_.fetch_add(urb.input_frames);
        }
        return true;
    }

    void record_feed_drain() {
        if (feed_drains_.fetch_add(1) != 0) return;
        first_feed_drain_media_completed_.store(completed_.load());
        first_feed_drain_max_gap_us_.store(max_reap_gap_us_.load());
        stamp_from_alt(first_feed_drain_us_);
    }

    void drain_ready() {
        const bool queued = has_output();
        while (reap(true)) {}
        if (queued && !has_output()) record_feed_drain();
        if (!feedback_.active) feedback_submit();
        if (Clock::now() - last_feedback_ > std::chrono::milliseconds(750))
            throw std::runtime_error("USB DAC 异步反馈超时");
    }

    bool has_output() const {
        return std::any_of(out_.begin(), out_.end(), [](const Urb& urb) { return urb.active; });
    }

    bool wait_for_completion(bool output_only) {
        const uint64_t previous_output = packets_.load();
        const auto deadline = Clock::now() + std::chrono::milliseconds(1000);
        while (Clock::now() < deadline) {
            check_cancel();
            if (reap(true)) {
                if (!output_only) return true;
                if (packets_.load() != previous_output) {
                    if (!has_output()) record_feed_drain();
                    return true;
                }
                continue;
            }
            pollfd descriptor{fd_, POLLOUT | POLLERR | POLLHUP, 0};
            if (poll(&descriptor, 1, 15) < 0 && errno != EINTR) fail("等待 USB 等时传输");
        }
        return false;
    }

    void wait() {
        if (!wait_for_completion(false)) throw std::runtime_error("USB 等时播放完成超时");
    }

    void pump(bool finishing) {
        if (pending_.size() == pending_offset_) return;
        if (!streaming_) {
            streaming_ = true;
            last_feedback_ = Clock::now();
        }
        bool retried_after_reap = false;
        while (pending_.size() > pending_offset_) {
            check_cancel();
            drain_ready();
            auto free = std::find_if(out_.begin(), out_.end(), [](const Urb& urb) { return !urb.active; });
            if (free == out_.end()) {
                wait();
                if (!has_output()) record_feed_drain();
                continue;
            }
            auto& urb = *free;
            const int output_packets = output_packets_per_urb_.load();
            const bool preroll = preroll_remaining_ > 0;
            const int packet_count = preroll ? std::min(output_packets, preroll_remaining_) : output_packets;
            size_t bytes = 0, consumed = 0;
            double phase = phase_;
            int count = 0, min_frames = INT32_MAX, max_frames = 0;
            for (; count < packet_count; ++count) {
                const double next = phase + feedback_rate_;
                const unsigned frames = static_cast<unsigned>(next);
                const unsigned packet = frames * frame_bytes_;
                if (packet > static_cast<unsigned>(endpoint_.packet))
                    throw std::runtime_error("DAC 反馈请求超出 USB 端点包容量");
                size_t audio = 0;
                if (preroll) {
                    std::memset(urb.data.data() + bytes, 0x69, packet);
                } else {
                    const size_t available = pending_.size() - pending_offset_ - consumed;
                    if (available == 0 || (!finishing && available < packet)) break;
                    audio = std::min<size_t>(packet, available);
                    std::memcpy(urb.data.data() + bytes, pending_.data() + pending_offset_ + consumed, audio);
                    if (audio < packet) std::memset(urb.data.data() + bytes + audio,
                        endpoint_.rawDsd ? 0x69 : 0, packet - audio);
                    // All submitted DoP batches end on 0xfa. Continue with idle
                    // DSD and alternating markers in the short final USB packet.
                    if(dop_)for(size_t p=0;p<packet-audio;p+=endpoint_.subslot){
                        auto end=urb.data.data()+bytes+audio+p+endpoint_.subslot;
                        end[-3]=end[-2]=0x69;end[-1]=(p/frame_bytes_)%2?0xfa:0x05;
                    }
                }
                min_frames = std::min(min_frames, static_cast<int>(frames));
                max_frames = std::max(max_frames, static_cast<int>(frames));
                urb.request->iso_frame_desc[count].length = packet;
                bytes += packet;
                consumed += audio;
                phase = next - frames;
            }
            if (count != packet_count && !finishing) return;
            if (count == 0) return;
            const size_t memory_packet_limit = output_memory_packet_limit_.load();
            size_t probe_limit = 0;
            if (memory_packet_limit && active_output_packets() + count > memory_packet_limit) {
                const size_t nominal = base_output_slots_ * kPackets;
                if (!finishing && packets_.load() >= next_memory_probe_ && memory_packet_limit < nominal) {
                    probe_limit = std::min(nominal, memory_packet_limit + count);
                    if (active_output_packets() + count > probe_limit) probe_limit = 0;
                }
                if (!probe_limit) {
                    ++output_memory_gate_waits_;
                    if (!wait_for_completion(true)) {
                        ++errors_;
                        throw std::runtime_error("USB 等时播放完成超时 (lastOutSubmitErrno=" + std::to_string(ENOMEM) +
                            " activeOutPackets=" + std::to_string(active_output_packets()) +
                            " memoryPacketLimit=" + std::to_string(memory_packet_limit) + ")");
                    }
                    continue;
                }
            }
            urb.request->number_of_packets = count;
            urb.request->buffer_length = bytes;
            urb.input_frames = consumed / frame_bytes_;
            urb.preroll_frames = preroll ? bytes / frame_bytes_ : 0;
            // A rejected attempt never commits bytes, phase, or audio totals.
            if (!submit_output(urb, output_packets, retried_after_reap, probe_limit)) continue;
            retried_after_reap = false;
            int active_urbs = 0, active_packets = 0;
            for (const auto& active : out_) if (active.active) {
                ++active_urbs;
                active_packets += active.request->number_of_packets;
            }
            observe_max(peak_out_urbs_, active_urbs);
            observe_max(peak_out_packets_, active_packets);
            observe_min(min_packet_frames_, min_frames);
            observe_max(max_packet_frames_, max_frames);
            phase_ = phase;
            if (preroll) {
                preroll_remaining_ -= count;
                preroll_submitted_packets_.fetch_add(count);
                preroll_submitted_frames_.fetch_add(urb.preroll_frames);
            } else {
                if (payload_audit_.load()) {
                    if (dop_) audit_dop_payload(urb);
                    else audit_payload(urb.data.data(), urb.input_frames);
                }
                if (sparse_audit_.load()) audit_sparse(urb.data.data(), urb.input_frames, submitted_.load());
                pending_offset_ += consumed;
                submitted_.fetch_add(urb.input_frames);
                scheduled_.fetch_add(bytes / frame_bytes_);
            }
            if (probe_limit) grow_output_pool(output_packets);
        }
    }

    void close() noexcept {
        if (fd_ < 0) return;
        if (feedback_.active) ioctl(fd_, USBDEVFS_DISCARDURB, feedback_.request.get());
        for (auto& urb : out_) if (urb.active) ioctl(fd_, USBDEVFS_DISCARDURB, urb.request.get());
        while (reap(false)) {}
        if (claimed_stream_) {
            try { set_alt(0); } catch (...) {}
        }
        if (claimed_control_ && clock_changed_ && original_clock_ != 0) {
            try { set_clock(original_clock_); } catch (...) {}
        }
        if (claimed_stream_) {
            unsigned stream = endpoint_.stream;
            ioctl(fd_, USBDEVFS_RELEASEINTERFACE, &stream);
        }
        if (claimed_control_) {
            unsigned control_interface = endpoint_.control;
            ioctl(fd_, USBDEVFS_RELEASEINTERFACE, &control_interface);
        }
        reconnect(endpoint_.control, control_driver_);
        reconnect(endpoint_.stream, stream_driver_);
        ::close(fd_);
        fd_ = -1;
    }

    Endpoint endpoint_;
    int fd_ = -1, rate_, frame_bytes_, input_bytes_, packet_rate_ = 0;
    int alternate_readback_ = -1, alternate_read_error_ = 0, kernel_alternate_ = -1;
    int range_bytes_ = 0, range_error_ = 0;
    unsigned range_min_ = 0, range_max_ = 0, range_step_ = 0;
    bool claimed_control_ = false, claimed_stream_ = false, clock_changed_ = false;
    bool alternate_needs_transfer_ = false;
    bool clock_valid_ = false;
    bool streaming_ = false, finished_ = false;
    unsigned original_clock_ = 0;
    unsigned clock_before_streaming_alt_ = 0, clock_after_streaming_alt_ = 0;
    std::string control_driver_, stream_driver_;
    size_t base_output_slots_ = 0;
    int initial_output_packets_ = kPackets;
    std::atomic<int> output_packets_per_urb_{kPackets}, output_memory_fallbacks_{0}, first_rejected_output_bytes_{0};
    std::atomic<size_t> output_pool_slots_{0}, output_memory_packet_limit_{0};
    std::atomic<uint64_t> output_memory_backpressure_retries_{0}, output_memory_gate_waits_{0};
    std::atomic<uint64_t> output_memory_probe_accepted_{0}, output_memory_probe_rejected_{0};
    uint64_t next_memory_probe_ = 0, memory_probe_backoff_ = kMemoryProbeFirstPackets;
    std::deque<Urb> out_;
    Urb feedback_;
    std::vector<uint8_t> pending_;
    size_t pending_offset_ = 0;
    double nominal_ = 0, feedback_rate_ = 0, phase_ = 0;
    Clock::time_point streaming_alt_at_, last_feedback_, last_output_reap_;
    std::atomic<int> first_write_from_alt_us_{-1}, first_feedback_from_alt_us_{-1},
        first_out_attempt_from_alt_us_{-1}, first_out_submit_from_alt_us_{-1}, first_out_reap_from_alt_us_{-1};
    std::atomic<unsigned> first_out_input_frames_{0}, first_write_input_frames_{0}, first_media_queued_packets_{0};
    bool preroll_configured_ = false;
    int preroll_remaining_ = 0;
    std::atomic<uint64_t> preroll_submitted_packets_{0}, preroll_completed_packets_{0},
        preroll_submitted_frames_{0}, preroll_completed_frames_{0};
    std::atomic<int> first_media_submit_from_alt_us_{-1}, first_media_reap_from_alt_us_{-1};
    std::atomic<int> min_packet_frames_{INT32_MAX}, max_packet_frames_{0},
        minimum_feedback_ppm_{INT32_MAX}, maximum_feedback_ppm_{INT32_MIN},
        max_feedback_gap_us_{0}, max_reap_gap_us_{0}, peak_out_urbs_{0}, peak_out_packets_{0};
    std::atomic<int> first_out_enomem_us_{-1}, first_out_enomem_active_packets_{0},
        first_out_enomem_requested_packets_{0}, first_feed_drain_us_{-1}, first_feed_drain_max_gap_us_{0};
    std::atomic<uint64_t> first_out_enomem_media_completed_{0}, first_feed_drain_media_completed_{0};
    bool dop_=false;
    std::atomic<bool> payload_audit_{false};
    std::atomic<bool> sparse_audit_{false};
    mutable std::mutex payload_mutex_;
    DopPayloadAudit dop_payload_;
    PayloadWindow current_payload_;
    std::vector<PayloadWindow> payload_windows_;
    int sparse_stride_ = 1;
    std::array<int, 2> sparse_hz_{};
    std::array<double, 2> sparse_coeff_{};
    std::array<SparseChannel, 2> sparse_channel_{};
    uint64_t sparse_window_start_ = 0, sparse_next_frame_ = 0;
    unsigned sparse_sample_count_ = 0;
    std::vector<SparseWindow> sparse_windows_;
    std::atomic<uint64_t> feed_drains_{0};
    std::atomic<bool> cancelled_{false};
    std::vector<uint8_t> java_input_; // Single writer. Never pin a Java array during USB I/O.
    std::atomic<uint64_t> submitted_{0}, completed_{0}, scheduled_{0}, packets_{0},
        feedback_packets_{0}, invalid_feedback_{0}, errors_{0};
};

Transport& transport(jlong handle) { return *reinterpret_cast<Transport*>(handle); }

void java_error(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), error.what());
}
}

#define JNI_USB(name) Java_org_rlplayer_android_UsbExclusiveNative_##name
extern "C" JNIEXPORT jint JNICALL JNI_USB(speed)(JNIEnv* env, jclass, jint fd) {
    try { return base_packets(fd); } catch (const std::exception& error) { java_error(env, error); return 0; }
}

extern "C" JNIEXPORT jlong JNICALL JNI_USB(claimClockControl)(JNIEnv* env, jclass, jint fd, jint control, jint stream) {
    try {
        Endpoint endpoint{};
        endpoint.control = control;
        endpoint.stream = stream;
        auto probe = std::make_unique<Transport>(endpoint, 0);
        probe->open_clock_control(fd);
        return reinterpret_cast<jlong>(probe.release());
    } catch (const std::exception& error) { java_error(env, error); return 0; }
}

extern "C" JNIEXPORT jlong JNICALL JNI_USB(open)(JNIEnv* env, jclass, jint fd, jintArray values, jint rate) {
    try {
        jint v[17]{};
        if (env->GetArrayLength(values) != 17) throw std::invalid_argument("USB 描述符字段数无效");
        env->GetIntArrayRegion(values, 0, 17, v);
        if (env->ExceptionCheck()) return 0;
        auto result = std::make_unique<Transport>(
            Endpoint{v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9], v[10], v[11], v[12], v[13], v[14], v[15], v[16]}, rate);
        result->open(fd);
        return reinterpret_cast<jlong>(result.release());
    } catch (const std::exception& error) { java_error(env, error); return 0; }
}

extern "C" JNIEXPORT void JNICALL JNI_USB(write)(JNIEnv* env, jclass, jlong handle, jbyteArray bytes, jint offset, jint length) {
    try {
        transport(handle).write_from_java(env, bytes, offset, length);
    } catch (const std::exception& error) { java_error(env, error); }
}

extern "C" JNIEXPORT void JNICALL JNI_USB(finish)(JNIEnv* env, jclass, jlong handle) {
    try { transport(handle).finish(); } catch (const std::exception& error) { java_error(env, error); }
}

extern "C" JNIEXPORT void JNICALL JNI_USB(enableDop)(JNIEnv* env,jclass,jlong handle){
    try{transport(handle).enable_dop();}catch(const std::exception& e){java_error(env,e);}
}
extern "C" JNIEXPORT void JNICALL JNI_USB(enablePayloadAudit)(JNIEnv* env, jclass, jlong handle) {
    try { transport(handle).enable_payload_audit(); } catch (const std::exception& error) { java_error(env, error); }
}

extern "C" JNIEXPORT void JNICALL JNI_USB(enableSparsePayloadAudit)(JNIEnv* env, jclass, jlong handle, jint left, jint right) {
    try { transport(handle).enable_sparse_payload_audit(left, right); }
    catch (const std::exception& error) { java_error(env, error); }
}

extern "C" JNIEXPORT void JNICALL JNI_USB(prepareProcessedDsdPreroll)(JNIEnv* env, jclass, jlong handle, jint milliseconds) {
    try { transport(handle).prepare_processed_dsd_preroll(milliseconds); }
    catch (const std::exception& error) { java_error(env, error); }
}

extern "C" JNIEXPORT void JNICALL JNI_USB(progress)(JNIEnv* env, jclass, jlong handle, jlongArray frames) {
    const auto progress = transport(handle).progress();
    env->SetLongArrayRegion(frames, 0, static_cast<jsize>(progress.size()), progress.data());
}

extern "C" JNIEXPORT jstring JNICALL JNI_USB(stats)(JNIEnv* env, jclass, jlong handle) {
    const auto json = transport(handle).stats();
    return env->NewStringUTF(json.c_str());
}

extern "C" JNIEXPORT void JNICALL JNI_USB(cancel)(JNIEnv*, jclass, jlong handle) { transport(handle).cancel(); }
extern "C" JNIEXPORT void JNICALL JNI_USB(close)(JNIEnv*, jclass, jlong handle) { delete &transport(handle); }
