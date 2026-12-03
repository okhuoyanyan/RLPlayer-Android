#ifdef _MSC_VER
#define _CRT_SECURE_NO_WARNINGS
#endif

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <fstream>
#include <functional>
#include <iostream>
#include <map>
#include <memory>
#include <mutex>
#include <numbers>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#include <sys/stat.h>

// Synthetic JNI and USB host interfaces. A transport cannot reach an OS USB
// handle here. fstat models Android denying /sys access for this descriptor.
using jint = int32_t;
using jlong = int64_t;
using jsize = jint;
using jbyte = int8_t;
using jclass = void*;
using jintArray = void*;
using jbyteArray = void*;
using jlongArray = void*;
using jstring = void*;

struct JNIEnv {
    std::string exception;
    std::vector<std::pair<jint, jint>> copied_regions;
    size_t fail_region = 0;
    std::function<void()> after_copy;
    [[noreturn]] static void unexpected() { throw std::logic_error("JNI is outside the USB replay"); }
    bool ExceptionCheck() { return !exception.empty(); }
    void ThrowNew(jclass, const char* message) { exception = message; }
    jclass FindClass(const char*) { return this; }
    jint GetArrayLength(jintArray array) { return static_cast<jint>(static_cast<std::vector<uint8_t>*>(array)->size()); }
    void GetIntArrayRegion(jintArray, jint, jint, jint*) { unexpected(); }
    void GetByteArrayRegion(jbyteArray array, jint offset, jint length, jbyte* output) {
        copied_regions.emplace_back(offset, length);
        const auto& data = *static_cast<std::vector<uint8_t>*>(array);
        if (copied_regions.size() == fail_region || offset < 0 || length < 0 ||
            static_cast<size_t>(offset) > data.size() || static_cast<size_t>(length) > data.size() - offset) {
            exception = "simulated JNI array copy failure";
            return;
        }
        std::memcpy(output, data.data() + offset, length);
        if (after_copy) after_copy();
    }
    void SetLongArrayRegion(jlongArray, jsize, jsize, const jlong*) { unexpected(); }
    jstring NewStringUTF(const char*) { unexpected(); }
};

#define JNIEXPORT
#define JNICALL

constexpr int replay_f_dupfd_cloexec = 0;
constexpr int replay_pollout = 1;
constexpr int replay_pollerr = 2;
constexpr int replay_pollhup = 4;
constexpr int USBDEVFS_URB_TYPE_ISO = 0;
constexpr int USBDEVFS_URB_ISO_ASAP = 2;
constexpr int USBDEVFS_DISCONNECT_CLAIM_IF_DRIVER = 1;

enum {
    USBDEVFS_GET_SPEED, USBDEVFS_CONTROL, USBDEVFS_SETINTERFACE, USBDEVFS_GETDRIVER,
    USBDEVFS_CLAIMINTERFACE, USBDEVFS_DISCONNECT_CLAIM, USBDEVFS_CONNECT, USBDEVFS_IOCTL,
    USBDEVFS_SUBMITURB, USBDEVFS_REAPURBNDELAY, USBDEVFS_DISCARDURB, USBDEVFS_RELEASEINTERFACE,
};

struct usbdevfs_iso_packet_desc {
    unsigned length, actual_length, status;
};
struct usbdevfs_urb {
    unsigned char type, endpoint;
    unsigned flags;
    void* buffer;
    int buffer_length, number_of_packets, status;
    void* usercontext;
    usbdevfs_iso_packet_desc iso_frame_desc[0];
};
struct usbdevfs_ctrltransfer {
    unsigned char type, request;
    uint16_t value, index, size;
    int timeout;
    void* data;
};
struct usbdevfs_setinterface { unsigned interface, alt; };
struct usbdevfs_getdriver { unsigned interface; char driver[256]; };
struct usbdevfs_disconnect_claim { unsigned interface, flags; char driver[256]; };
struct usbdevfs_ioctl { int interface, ioctl_code; void* data; };
struct ReplayPollFd { int fd, events, revents; };
struct ReplayDirectory {};
struct ReplayDirectoryEntry { char d_name[256]; };

int replay_fcntl(int, int, int) { return 4; }
int replay_close(int) { return 0; }
int replay_fstat(int, struct stat*) { errno = EBADF; return -1; }
bool replay_is_character_device(int) { return false; }
unsigned replay_major(unsigned) { return 0; }
unsigned replay_minor(unsigned) { return 0; }
ReplayDirectory* replay_opendir(const char*) { return nullptr; }
ReplayDirectoryEntry* replay_readdir(ReplayDirectory*) { return nullptr; }
int replay_closedir(ReplayDirectory*) { return 0; }

struct UsbSimulation {
    struct LiveRequest {
        void* buffer;
        int packets, bytes;
        size_t offset;
    };
    struct Interface {
        std::string driver;
        bool claimed = false;
    };

    int alternate = 0;
    int clock = 1536000;
    int max_group = 32;
    int fail_after = INT_MAX;
    int fail_at_active_prefix = 0;
    int error = ENOMEM;
    int rejects = 0;
    int accepted = 0;
    int first_group_packets = 0;
    int first_group_bytes = 0;
    int rejected_group_bytes = 0;
    int polls = 0;
    int hold_on_accept = -1;
    int pressure_on_accept = -1;
    int disconnect_on_poll = 0;
    int reap_error = 0;
    bool short_first_out = false;
    int eligible_out_packets = -1;
    int first_poll_out_packets = 16;
    int delayed_poll = 0;
    int delayed_poll_out_packets = 0;
    unsigned packet_budget = 0;
    bool pressure = false;
    bool high_feedback = false;
    int invalid_after = -1;
    bool hold_output_completion = false;
    bool hold_recovery = false;
    bool stall_on_poll = false;
    bool virtual_feedback_ready = false;
    bool range_requires_claim = false;
    bool detach_stream_with_control = false;
    int range_error = 0;
    int disconnect_claim_error = 0;
    int set_clock_calls = 0;
    int urb_submit_calls = 0;
    std::map<unsigned, Interface> interfaces;
    std::vector<std::pair<int, unsigned>> interface_calls;
    std::function<void()> on_poll;
    std::function<void(usbdevfs_urb&)> on_output_submit;
    std::deque<usbdevfs_urb*> submitted;
    std::map<usbdevfs_urb*, LiveRequest> live;
    std::vector<uint8_t> wire;
    std::vector<unsigned> packet_lengths;
} sim;

void require(bool condition, const char* what) {
    if (!condition) throw std::runtime_error(what);
}

void check_live_requests() {
    for (const auto& [request, shape] : sim.live) {
        require(request->buffer == shape.buffer && request->buffer_length == shape.bytes &&
                request->number_of_packets == shape.packets &&
                std::memcmp(request->buffer, sim.wire.data() + shape.offset, shape.bytes) == 0,
                "usbfs-owned request changed before reap");
    }
}

unsigned active_out_packets() {
    unsigned packets = 0;
    for (const auto* request : sim.submitted)
        if (request->endpoint == 1) packets += request->number_of_packets;
    return packets;
}

void write_le(uint8_t* bytes, unsigned length, uint32_t value) {
    for (unsigned i = 0; i < length; ++i)
        bytes[i] = static_cast<uint8_t>(value >> (8 * i));
}

uint32_t read_le(const uint8_t* bytes, unsigned length) {
    uint32_t value = 0;
    for (unsigned i = 0; i < length; ++i)
        value |= uint32_t(bytes[i]) << (8 * i);
    return value;
}

int replay_poll(ReplayPollFd*, int, int timeout_ms) {
    if (sim.on_poll) sim.on_poll();
    ++sim.polls;
    if (sim.disconnect_on_poll) sim.reap_error = sim.disconnect_on_poll;
    sim.pressure = false;
    if (sim.stall_on_poll) {
        std::this_thread::sleep_for(std::chrono::milliseconds(timeout_ms));
        return 0;
    }
    if (sim.eligible_out_packets >= 0) {
        const int elapsed = sim.polls == sim.delayed_poll ? sim.delayed_poll_out_packets
            : sim.polls == 1 ? sim.first_poll_out_packets : 16;
        sim.eligible_out_packets = std::min(sim.eligible_out_packets + elapsed,
                                            static_cast<int>(active_out_packets()));
        sim.virtual_feedback_ready = true;
    }
    sim.hold_output_completion = false;
    return 1;
}

int control(usbdevfs_ctrltransfer& transfer) {
    auto* data = static_cast<uint8_t*>(transfer.data);
    if (!data || transfer.size == 0) return -1;
    if (transfer.request == 8) {
        data[0] = 1;
        return 1;
    }
    if (transfer.request == 10) {
        data[0] = static_cast<uint8_t>(sim.alternate);
        return 1;
    }
    if (transfer.type == 0xa1 && transfer.request == 1 && transfer.value == 0x200) {
        if (transfer.size != 1) return -1;
        data[0] = 1; // UAC2 clock validity is a single byte, not a frequency.
        return 1;
    }
    if (transfer.value != 0x100) return -1;
    if (transfer.request == 2) {
        if (sim.range_error || (sim.range_requires_claim && !sim.interfaces[transfer.index & 0xffu].claimed)) {
            errno = sim.range_error ? sim.range_error : EPIPE;
            return -1;
        }
        if (transfer.type != 0xa1 || (transfer.size != 2 && transfer.size < 14)) return -1;
        write_le(data, 2, 1);
        if (transfer.size == 2) return 2;
        write_le(data + 2, 4, 44100);
        write_le(data + 6, 4, 1536000);
        write_le(data + 10, 4, 1);
        return 14;
    }
    if (transfer.request != 1 || transfer.size != 4) return -1;
    if (transfer.type == 0xa1)
        write_le(data, 4, sim.clock);
    else {
        ++sim.set_clock_calls;
        sim.clock = read_le(data, 4);
    }
    return 4;
}

int submit(usbdevfs_urb* request) {
    if (request->endpoint == 1) {
        check_live_requests();
        const bool at_prefix = sim.fail_at_active_prefix && sim.accepted == sim.fail_at_active_prefix &&
                               request->number_of_packets == sim.first_group_packets;
        const bool over_budget = sim.packet_budget && active_out_packets() + request->number_of_packets > sim.packet_budget;
        if (at_prefix || over_budget || sim.pressure ||
            request->number_of_packets > sim.max_group || sim.accepted >= sim.fail_after) {
            if (sim.rejects++ == 0) sim.rejected_group_bytes = request->buffer_length;
            errno = sim.error;
            return -1;
        }
        if (sim.accepted == 0) {
            sim.first_group_bytes = request->buffer_length;
            sim.first_group_packets = request->number_of_packets;
            if (sim.fail_at_active_prefix) sim.hold_output_completion = true;
        } else if (sim.accepted == sim.fail_at_active_prefix && !sim.hold_recovery) {
            sim.hold_output_completion = false;
        }
        ++sim.accepted;
        if (sim.accepted == sim.hold_on_accept) sim.hold_output_completion = true;
        if (sim.accepted == sim.pressure_on_accept) sim.pressure = true;
        if (sim.on_output_submit) sim.on_output_submit(*request);
        const auto* bytes = static_cast<const uint8_t*>(request->buffer);
        sim.live.emplace(request, UsbSimulation::LiveRequest{request->buffer, request->number_of_packets,
                                                            request->buffer_length, sim.wire.size()});
        sim.wire.insert(sim.wire.end(), bytes, bytes + request->buffer_length);
        for (int packet = 0; packet < request->number_of_packets; ++packet)
            sim.packet_lengths.push_back(request->iso_frame_desc[packet].length);
    } else {
        auto feedback = sim.high_feedback ? 11565056 : std::llround(sim.clock * 65536.0 / 8000);
        if (sim.invalid_after >= 0 && sim.invalid_after-- == 0) feedback = 0;
        write_le(static_cast<uint8_t*>(request->buffer), 4, static_cast<uint32_t>(feedback));
    }
    sim.submitted.push_back(request);
    return 0;
}

int reap(void** completed) {
    if (sim.reap_error) {
        errno = sim.reap_error;
        return -1;
    }
    check_live_requests();
    const auto it = std::find_if(sim.submitted.begin(), sim.submitted.end(), [](const auto* request) {
        if (request->endpoint != 1) return sim.eligible_out_packets < 0 || sim.virtual_feedback_ready;
        return !sim.hold_output_completion &&
               (sim.eligible_out_packets < 0 || request->number_of_packets <= sim.eligible_out_packets);
    });
    if (it == sim.submitted.end()) {
        errno = EAGAIN;
        return -1;
    }
    auto* request = *it;
    sim.submitted.erase(it);
    sim.live.erase(request);
    if (request->endpoint == 1 && sim.eligible_out_packets >= 0)
        sim.eligible_out_packets -= request->number_of_packets;
    if (request->endpoint != 1) sim.virtual_feedback_ready = false;
    request->status = 0;
    for (int packet = 0; packet < request->number_of_packets; ++packet) {
        auto& descriptor = request->iso_frame_desc[packet];
        descriptor.status = 0;
        descriptor.actual_length = descriptor.length;
    }
    if (request->endpoint == 1 && sim.short_first_out) {
        sim.short_first_out = false;
        --request->iso_frame_desc[0].actual_length;
    }
    *completed = request;
    return 0;
}

int replay_ioctl(int, int operation, void* data = nullptr) {
    switch (operation) {
    case USBDEVFS_GET_SPEED:
        return 3;
    case USBDEVFS_GETDRIVER: {
        auto& query = *static_cast<usbdevfs_getdriver*>(data);
        const auto& driver = sim.interfaces[query.interface].driver;
        if (!driver.empty()) {
            std::strncpy(query.driver, driver.c_str(), sizeof(query.driver) - 1);
            return 0;
        }
        errno = ENODATA;
        return -1;
    }
    case USBDEVFS_SETINTERFACE: {
        const auto& setting = *static_cast<usbdevfs_setinterface*>(data);
        sim.interface_calls.emplace_back(operation, setting.interface);
        sim.alternate = setting.alt;
        return 0;
    }
    case USBDEVFS_CONTROL:
        return control(*static_cast<usbdevfs_ctrltransfer*>(data));
    case USBDEVFS_SUBMITURB:
        ++sim.urb_submit_calls;
        return submit(static_cast<usbdevfs_urb*>(data));
    case USBDEVFS_DISCARDURB:
        sim.hold_output_completion = false;
        return 0;
    case USBDEVFS_REAPURBNDELAY:
        return reap(static_cast<void**>(data));
    case USBDEVFS_CLAIMINTERFACE: {
        const auto iface = *static_cast<unsigned*>(data);
        sim.interface_calls.emplace_back(operation, iface);
        auto& state = sim.interfaces[iface];
        if (state.claimed || !state.driver.empty()) {
            errno = EBUSY;
            return -1;
        }
        state.claimed = true;
        return 0;
    }
    case USBDEVFS_DISCONNECT_CLAIM: {
        const auto& request = *static_cast<usbdevfs_disconnect_claim*>(data);
        sim.interface_calls.emplace_back(operation, request.interface);
        auto& state = sim.interfaces[request.interface];
        if (sim.disconnect_claim_error) {
            errno = sim.disconnect_claim_error;
            return -1;
        }
        require(request.flags == USBDEVFS_DISCONNECT_CLAIM_IF_DRIVER && state.driver == request.driver,
                "USB replay attempted to detach the wrong driver");
        state.driver.clear();
        state.claimed = true;
        if (sim.detach_stream_with_control && request.interface == 0) sim.interfaces[1].driver.clear();
        return 0;
    }
    case USBDEVFS_IOCTL: {
        const auto& request = *static_cast<usbdevfs_ioctl*>(data);
        require(request.ioctl_code == USBDEVFS_CONNECT, "USB replay received an unsupported interface ioctl");
        sim.interface_calls.emplace_back(request.ioctl_code, request.interface);
        auto& state = sim.interfaces[request.interface];
        if (state.claimed || !state.driver.empty()) {
            errno = EBUSY;
            return -1;
        }
        state.driver = "snd-usb-audio";
        return 0;
    }
    case USBDEVFS_RELEASEINTERFACE: {
        const auto iface = *static_cast<unsigned*>(data);
        sim.interface_calls.emplace_back(operation, iface);
        auto& state = sim.interfaces[iface];
        require(state.claimed, "USB replay attempted to release an unclaimed interface");
        state.claimed = false;
        return 0;
    }
    default:
        throw std::logic_error("USB replay received an unsupported ioctl");
    }
}

#define F_DUPFD_CLOEXEC replay_f_dupfd_cloexec
#define POLLOUT replay_pollout
#define POLLERR replay_pollerr
#define POLLHUP replay_pollhup
#define pollfd ReplayPollFd
#define DIR ReplayDirectory
#ifdef S_ISCHR
#undef S_ISCHR
#endif
#define S_ISCHR replay_is_character_device
#ifdef major
#undef major
#endif
#ifdef minor
#undef minor
#endif
#define major replay_major
#define minor replay_minor
#define fcntl replay_fcntl
#define close replay_close
#define fstat replay_fstat
#define opendir replay_opendir
#define readdir replay_readdir
#define closedir replay_closedir
#define poll replay_poll
#define ioctl replay_ioctl

#include "usb_exclusive_under_test.inc"

#undef ioctl
#undef poll
#undef closedir
#undef readdir
#undef opendir
#undef fstat
#undef close
#undef fcntl
#undef minor
#undef major
#undef S_ISCHR
#undef DIR
#undef pollfd
#undef POLLHUP
#undef POLLERR
#undef POLLOUT
#undef F_DUPFD_CLOEXEC

namespace {
constexpr size_t source_frames = 59877;

Endpoint endpoint(bool raw, bool zisan = true) {
    return {1, 1, raw ? 4 : 1, 0, 4, 1, 0x82, 1, 4, 1536, 4, 2, 32, 4, raw, 0, zisan};
}

std::vector<uint8_t> source_bytes(size_t frames = source_frames) {
    std::vector<uint8_t> data(frames * 8);
    for (size_t i = 0; i < data.size(); ++i)
        data[i] = static_cast<uint8_t>(i * 31 + i / 211);
    return data;
}

const auto payload = source_bytes();
int passed = 0;
int failed = 0;

bool stat_is(const Transport& output, const std::string& key, long value) {
    const auto snapshot = output.stats();
    const auto field = "\"" + key + "\":" + std::to_string(value);
    const auto index = snapshot.find(field);
    if (index == std::string::npos || index + field.size() == snapshot.size()) return false;
    const char end = snapshot[index + field.size()];
    return end == ',' || end == '}';
}

template <class Output>
void check_wire(const Output& output, uint8_t tail, const std::vector<uint8_t>& source = payload) {
    require(sim.wire.size() >= source.size() &&
            std::equal(source.begin(), source.end(), sim.wire.begin()),
            "source was duplicated, lost or reordered");
    require(std::all_of(sim.wire.begin() + source.size(), sim.wire.end(),
                        [tail](auto byte) { return byte == tail; }),
            "unexpected USB tail fill");
    const long frames = source.size() / 8;
    require(stat_is(output, "submittedFrames", frames) &&
            stat_is(output, "completedFrames", frames), "source completion count differs");
    if constexpr (requires { output.progress(); }) {
        const auto progress = output.progress();
        require(progress[0] == frames && progress[1] == frames,
                "lightweight progress differs from final detailed statistics");
    }
}

template <class Function>
void test_case(const char* name, Function function) {
    try {
        function();
        ++passed;
        std::cout << "PASS " << name << " (rejects=" << sim.rejects << ", waits=" << sim.polls
                  << ", first group=" << sim.first_group_bytes
                  << " B, first rejected=" << sim.rejected_group_bytes << " B)\n";
    } catch (const std::exception& error) {
        ++failed;
        std::cerr << "FAIL " << name << ": " << error.what() << '\n';
    }
}

enum class ClockProbe { success, coupled_driver, range_error, claim_error };

void probe_clock_without_streaming(ClockProbe scenario) {
    sim = {};
    const int original_clock = 48000;
    const int original_alt = 2;
    sim.clock = original_clock;
    sim.alternate = original_alt;
    sim.range_requires_claim = true;
    sim.detach_stream_with_control = scenario == ClockProbe::coupled_driver;
    sim.interfaces[0].driver = sim.interfaces[1].driver = "snd-usb-audio";
    if (scenario == ClockProbe::claim_error) sim.disconnect_claim_error = EACCES;

    // GET_RANGE is issued on the same USB file used from Java, while the
    // native handle claims the interface via a duplicated descriptor.
    uint8_t bytes[14]{};
    usbdevfs_ctrltransfer range{0xa1, 2, 0x100, 0x400, 2, 250, bytes};
    require(replay_ioctl(5, USBDEVFS_CONTROL, &range) == -1 && errno == EPIPE,
            "unclaimed GET_RANGE unexpectedly succeeded");
    JNIEnv env;
    const auto close_probe = [](Transport* probe) {
        JNI_USB(close)(nullptr, nullptr, reinterpret_cast<jlong>(probe));
    };
    {
        const auto handle = JNI_USB(claimClockControl)(&env, nullptr, 5, 0, 1);
        std::unique_ptr<Transport, decltype(close_probe)> probe(reinterpret_cast<Transport*>(handle), close_probe);
        if (scenario == ClockProbe::claim_error) {
            require(!probe && env.ExceptionCheck(), "failed claim returned a usable probe handle");
        } else {
            require(probe && !env.ExceptionCheck() && sim.interfaces[0].claimed && !sim.interfaces[1].claimed,
                    "GET_RANGE probe must claim only the audio control interface");
            if (scenario == ClockProbe::range_error) {
                sim.range_error = EPIPE;
                require(replay_ioctl(5, USBDEVFS_CONTROL, &range) == -1 && errno == EPIPE,
                        "simulated GET_RANGE error was not preserved");
            } else {
                require(replay_ioctl(5, USBDEVFS_CONTROL, &range) == 2 && read_le(bytes, 2) == 1,
                        "failed to read the claimed device range header");
                range.size = sizeof(bytes);
                require(replay_ioctl(5, USBDEVFS_CONTROL, &range) == sizeof(bytes)
                        && read_le(bytes + 2, 4) == 44100 && read_le(bytes + 6, 4) == 1536000
                        && read_le(bytes + 10, 4) == 1, "claimed GET_RANGE did not read the actual device limits");
            }
        }
    }

    std::vector<std::pair<int, unsigned>> expected{{USBDEVFS_CLAIMINTERFACE, 0}, {USBDEVFS_DISCONNECT_CLAIM, 0}};
    if (scenario != ClockProbe::claim_error) {
        expected.emplace_back(USBDEVFS_RELEASEINTERFACE, 0);
        expected.emplace_back(USBDEVFS_CONNECT, 0);
        if (scenario == ClockProbe::coupled_driver) expected.emplace_back(USBDEVFS_CONNECT, 1);
    }
    require(sim.interface_calls == expected && sim.alternate == original_alt && sim.clock == original_clock
            && sim.set_clock_calls == 0 && sim.urb_submit_calls == 0,
            "clock discovery changed the clock/alternate, submitted an URB or touched an unrelated interface");
    require(!sim.interfaces[0].claimed && !sim.interfaces[1].claimed
            && sim.interfaces[0].driver == "snd-usb-audio" && sim.interfaces[1].driver == "snd-usb-audio",
            "clock discovery did not restore the original kernel driver bindings");

    sim.range_error = sim.disconnect_claim_error = 0;
    {
        Transport output(endpoint(false, false), 176400);
        output.open(5);
        const auto source = source_bytes(1024);
        output.write(source.data(), source.size());
        output.finish();
        check_wire(output, 0, source);
    }
    require(sim.clock == original_clock && sim.urb_submit_calls > 0 && !sim.interfaces[0].claimed
            && !sim.interfaces[1].claimed && sim.interfaces[0].driver == "snd-usb-audio"
            && sim.interfaces[1].driver == "snd-usb-audio", "normal playback after the probe did not clean up");
}

std::vector<unsigned> normal(bool raw, int rate, int max_group = 32, int invalid_after = -1) {
    sim = {};
    sim.invalid_after = invalid_after;
    sim.max_group = max_group;
    auto device = endpoint(raw);
    if (invalid_after >= 0) device.clockValidity = 1;
    Transport output(device, rate);
    output.open(5);
    for (size_t offset = 0; offset < payload.size(); offset += 7632)
        output.write(payload.data() + offset, std::min<size_t>(7632, payload.size() - offset));
    output.finish();
    check_wire(output, raw ? 0x69 : 0);
    require(output.stats().find(raw ? "\"format\":\"DSD_U32_BE\"" : "\"format\":\"PCM\"") != std::string::npos
            && stat_is(output, "dsdRate", raw ? rate * 32 : 0), "ordinary PCM or native DSD statistics changed");
    require(stat_is(output, "invalidFeedbackPackets", invalid_after >= 0 ? 1 : 0),
            "unexpected invalid feedback count");
    const int actual_group = std::min(max_group, 16);
    require(stat_is(output, "outputMemoryPacketLimit", 0) &&
            stat_is(output, "outputPacketsPerUrb", actual_group), "normal output pool changed");
    require(stat_is(output, "outputQueueBudgetUs", raw ? 104000 : 32000),
            "nominal queue duration changed");
    return sim.packet_lengths;
}

void check_layout_completion(const Transport& output, size_t media_frames, size_t frame_bytes,
                             size_t min_tail_frames) {
    size_t bytes = 0;
    for (auto packet : sim.packet_lengths) {
        require(packet > 0 && packet % frame_bytes == 0, "misaligned USB packet");
        bytes += packet;
    }
    const size_t media_bytes = media_frames * frame_bytes;
    require(!sim.packet_lengths.empty() && bytes == sim.wire.size()
            && bytes >= media_bytes + min_tail_frames * frame_bytes
            && bytes - media_bytes < sim.packet_lengths.back(),
            "expected idle frames in only the short final USB packet");
    const auto progress = output.progress();
    require(progress[0] == media_frames && progress[1] == media_frames
            && stat_is(output, "submittedFrames", media_frames)
            && stat_is(output, "completedFrames", media_frames)
            && stat_is(output, "errors", 0) && sim.live.empty(),
            "USB frame accounting included idle frames or lost media");
}

void multichannel_pcm(int channels, int bits) {
    sim = {};
    auto device = endpoint(false, false);
    device.channels = channels;
    device.bits = bits;
    constexpr size_t frames = 1001;
    const size_t input_frame = channels * (bits / 8);
    const size_t wire_frame = channels * 4;
    std::vector<uint8_t> input(frames * input_frame);
    for (size_t frame = 0; frame < frames; ++frame) {
        for (int channel = 0; channel < channels; ++channel) {
            const auto sample = uint32_t(0x81395c21u + frame * 0x010403u + channel * 0x0d5a11u);
            write_le(input.data() + frame * input_frame + channel * (bits / 8), bits / 8, sample);
        }
    }
    Transport output(device, 48000);
    output.open(5);
    for (size_t frame = 0; frame < frames; frame += 137)
        output.write(input.data() + frame * input_frame, std::min<size_t>(137, frames - frame) * input_frame);
    require(sim.accepted > 0, "multi-write PCM was not queued before finish");
    output.finish();
    check_layout_completion(output, frames, wire_frame, 1);
    for (size_t frame = 0; frame < frames; ++frame) {
        for (int channel = 0; channel < channels; ++channel) {
            const auto expected = read_le(input.data() + frame * input_frame + channel * (bits / 8), bits / 8);
            const auto actual = read_le(sim.wire.data() + frame * wire_frame + channel * 4, 4);
            require(actual == (bits == 24 ? expected << 8 : expected),
                    "PCM sample bytes, channel order or low-byte padding differ");
        }
    }
    require(std::all_of(sim.wire.begin() + frames * wire_frame, sim.wire.end(),
                        [](uint8_t value) { return value == 0; }), "PCM tail was not zero-filled");
}

std::vector<uint8_t> dop_source(size_t frames, size_t width) {
    std::vector<uint8_t> input(frames * 2 * width);
    for (size_t frame = 0; frame < frames; ++frame) {
        for (size_t channel = 0; channel < 2; ++channel) {
            const auto end = input.data() + (frame * 2 + channel + 1) * width;
            end[-3] = static_cast<uint8_t>(frame * 29 + channel * 83 + 0x21);
            end[-2] = static_cast<uint8_t>(frame * 47 + channel * 117 + 0x39);
            end[-1] = frame % 2 == 0 ? 0x05 : 0xfa;
        }
    }
    return input;
}

void dop_carrier(int rate, size_t width, size_t subslot) {
    sim = {};
    auto device = endpoint(false, false);
    device.bits = static_cast<int>(width * 8);
    device.subslot = static_cast<int>(subslot);
    device.packet = ((rate + 7999) / 8000) * 2 * device.subslot;
    require(device.packet <= 3072, "test requires more than a high-speed USB microframe can carry");
    constexpr size_t frames = 16002;
    const size_t frame_bytes = 2 * width;
    const auto input = dop_source(frames, width);
    Transport output(device, rate);
    output.open(5);
    output.enable_dop();
    for (size_t frame = 0; frame < frames; frame += 406)
        output.write(input.data() + frame * frame_bytes, std::min<size_t>(406, frames - frame) * frame_bytes);
    require(sim.accepted > 0, "multi-write DoP was not queued before finish");
    output.finish();
    check_layout_completion(output, frames, 2 * subslot, 2);
    require(std::all_of(sim.packet_lengths.begin(), sim.packet_lengths.end(),
                        [&](unsigned size) { return size <= static_cast<unsigned>(device.packet); }),
            "DoP packet exceeds reported endpoint capacity");
    require(output.stats().find("\"format\":\"DoP\"") != std::string::npos
            && stat_is(output, "dsdRate", rate * 16) && stat_is(output, "clockRate", rate),
            "DoP transport format or rate was reported incorrectly");
    require(output.stats().find("\"dopPayloadTap\"") == std::string::npos,
            "ordinary DoP playback activated the payload audit");
    const auto wire = dop_source(frames, subslot);
    require(std::equal(wire.begin(), wire.end(), sim.wire.begin()),
            "DoP payload bytes or marker phase changed across writes or USB packets");
    for (size_t frame = frames; frame < sim.wire.size() / (2 * subslot); ++frame) {
        for (size_t channel = 0; channel < 2; ++channel) {
            const auto end = sim.wire.data() + (frame * 2 + channel + 1) * subslot;
            require((subslot == 3 || end[-4] == 0) && end[-3] == 0x69 && end[-2] == 0x69
                    && end[-1] == (frame % 2 == 0 ? 0x05 : 0xfa),
                    "short final DoP packet has incorrect idle bytes, padding or marker phase");
        }
    }
}

std::vector<uint8_t> dop_idle_source(size_t frames, size_t width) {
    auto input = dop_source(frames, width);
    for (size_t end = width; end <= input.size(); end += width)
        input[end - 3] = input[end - 2] = 0x69;
    return input;
}

void check_dop_stats(const Transport& output, size_t frame_bytes, long media_frames, long non_idle_media) {
    const long wire_frames = sim.wire.size() / frame_bytes;
    const auto stats = output.stats();
    require(stats.find("\"dopPayloadTap\":\"iso_urb_submitted\"") != std::string::npos &&
            stats.find("\"payloadTap\"") == std::string::npos,
            "DoP audit did not report the submitted payload tap independently of PCM");
    require(stat_is(output, "dopPayloadPackets", sim.packet_lengths.size()) &&
            stat_is(output, "dopPayloadFrames", media_frames) &&
            stat_is(output, "dopWireFrames", wire_frames) &&
            stat_is(output, "dopPaddingFrames", wire_frames - media_frames) &&
            stat_is(output, "submittedFrames", media_frames) &&
            stat_is(output, "scheduledFrames", wire_frames),
            "DoP audit counted unsubmitted packets or included tail padding with media frames");
    require(stat_is(output, "dopNonIdleMediaFrames", non_idle_media),
            "DoP audit did not count non-idle media separately from tail padding");
    require(wire_frames && media_frames &&
            stat_is(output, "dopFirstMarker", sim.wire[frame_bytes / 2 - 1]) &&
            stat_is(output, "dopLastMediaMarker", sim.wire[media_frames * frame_bytes - frame_bytes / 2 - 1]) &&
            stat_is(output, "dopLastWireMarker", sim.wire[wire_frames * frame_bytes - frame_bytes / 2 - 1]),
            "DoP audit head or tail marker differs from the submitted packet bytes");
}

void check_dop_audit_errors(const Transport& output, long markers, long stereo, long padding, long tail_idle) {
    require(stat_is(output, "dopMarkerErrors", markers) &&
            stat_is(output, "dopStereoMarkerErrors", stereo) &&
            stat_is(output, "dopPaddingErrors", padding) &&
            stat_is(output, "dopTailIdleErrors", tail_idle),
            "DoP audit did not report the expected per-frame errors");
}

enum class DopAuditCase { Idle, NonIdle, Corrupt };

void dop_payload_audit(size_t width, size_t subslot, DopAuditCase test = DopAuditCase::Idle) {
    sim = {};
    sim.hold_on_accept = 1;
    auto device = endpoint(false, false);
    device.bits = static_cast<int>(width * 8);
    device.subslot = static_cast<int>(subslot);
    Transport output(device, 176400);
    output.open(5);
    output.enable_dop();
    output.enable_payload_audit();
    constexpr size_t frames = 1602;
    const size_t frame_bytes = subslot * 2;
    const bool non_idle = test == DopAuditCase::NonIdle;
    const bool corrupt = test == DopAuditCase::Corrupt;
    auto input = non_idle ? dop_source(frames, width) : dop_idle_source(frames, width);
    if (corrupt) {
        input[width - 3] ^= 1;
        size_t packet_boundary = 0, urb_boundary = 0;
        sim.on_output_submit = [&, packet_boundary, urb_boundary](usbdevfs_urb& request) mutable {
            const size_t start = sim.wire.size() / frame_bytes;
            const size_t count = request.buffer_length / frame_bytes;
            if (start == 0) {
                packet_boundary = request.iso_frame_desc[0].length / frame_bytes;
                urb_boundary = count;
            }
            auto* data = static_cast<uint8_t*>(request.buffer);
            for (size_t local = 0; local < count; ++local) {
                const size_t frame = start + local;
                auto* left = data + local * frame_bytes + subslot;
                auto* right = left + subslot;
                if (frame == packet_boundary - 1 || frame == packet_boundary ||
                    frame == urb_boundary - 1 || frame == urb_boundary) {
                    left[-1] ^= 0xff;
                    right[-1] ^= 0xff;
                }
                if (frame == frames - 1) right[-1] ^= 0xff;
                if (frame == frames) {
                    right[-2] ^= 1;
                    if (subslot == 4) left[-4] = 1;
                }
            }
        };
    }
    for (size_t frame = 0; frame < frames; frame += 406)
        output.write(input.data() + frame * 2 * width, std::min<size_t>(406, frames - frame) * 2 * width);
    const auto progress = output.progress();
    require(sim.accepted >= 2 && sim.first_group_bytes / frame_bytes % 2 == 1 &&
            progress[0] > 0 && progress[1] == 0,
            "positive submission tap check requires queued, uncompleted URBs with an odd carrier phase");
    check_dop_stats(output, frame_bytes, progress[0], non_idle ? progress[0] : corrupt ? 1 : 0);
    check_dop_audit_errors(output, corrupt ? 4 : 0, 0, 0, 0);
    sim.hold_output_completion = false;
    output.finish();
    check_layout_completion(output, frames, frame_bytes, 1);
    check_dop_stats(output, frame_bytes, frames, non_idle ? frames : corrupt ? 1 : 0);
    check_dop_audit_errors(output, corrupt ? 5 : 0, corrupt ? 1 : 0, corrupt && subslot == 4 ? 1 : 0, corrupt ? 1 : 0);
}

void dop_audit_ignores_rejected_submit() {
    sim = {};
    sim.fail_after = 1;
    sim.error = EPIPE;
    Transport output(endpoint(false, false), 176400);
    output.open(5);
    output.enable_dop();
    output.enable_payload_audit();
    const auto input = dop_idle_source(1602, 4);
    bool rejected = false;
    try { output.write(input.data(), input.size()); }
    catch (const std::runtime_error&) { rejected = true; }
    require(rejected && sim.accepted == 1 && sim.rejects == 1,
            "replay did not reject the second DoP URB");
    check_dop_stats(output, 8, sim.first_group_bytes / 8, 0);
    check_dop_audit_errors(output, 0, 0, 0, 0);
}

void dop_queue_replay(int rate, Endpoint device, int expected_slots, unsigned packet_budget = 0) {
    sim = {};
    sim.eligible_out_packets = 0;
    sim.packet_budget = packet_budget;
    const int packet_rate = 8000 >> (device.interval - 1);
    device.packet = ((rate + packet_rate - 1) / packet_rate) * 8;
    Transport output(device, rate);
    output.open(5);
    require(stat_is(output, "outputQueueUrbCapacity", 5) && sim.urb_submit_calls == 0,
            "DoP-specific queue affected the stream before DoP was enabled");
    output.enable_dop();
    output.enable_payload_audit();
    const int queue_packets = expected_slots * 32;
    const int queue_us = queue_packets * 1000000 / packet_rate;
    require(stat_is(output, "outputQueueUrbCapacity", expected_slots) &&
            stat_is(output, "outputInitialPacketsPerUrb", 32) &&
            stat_is(output, "outputQueueBudgetUs", queue_us) && sim.urb_submit_calls == 0,
            "DoP queue was not sized before the first submission");

    if (!packet_budget) {
        sim.delayed_poll = 9;
        sim.delayed_poll_out_packets = 196; // 24.5 ms at 8,000 microframes/s.
        sim.on_poll = [&] {
            if (sim.polls + 1 == sim.delayed_poll)
                require(output.progress()[1] > 0 && active_out_packets() == queue_packets,
                        "the virtual service pause must start after media progress with the queue full");
        };
    }
    constexpr size_t frames = 170002;
    const auto input = dop_source(frames, 4);
    output.write(input.data(), input.size());
    output.finish();
    check_layout_completion(output, frames, 8, 1);
    check_dop_stats(output, 8, frames, frames);
    check_dop_audit_errors(output, 0, 0, 0, 0);
    require(std::equal(input.begin(), input.end(), sim.wire.begin()) &&
            std::all_of(sim.packet_lengths.begin(), sim.packet_lengths.end(),
                        [&](unsigned size) { return size <= static_cast<unsigned>(device.packet); }),
            "DoP queue changed media bytes or exceeded the endpoint packet capacity");
    if (packet_budget) {
        require(sim.rejects > 0 && !stat_is(output, "outputSubmitMemoryFallbacks", 0) &&
                stat_is(output, "firstOutputEnomemActivePackets", packet_budget) &&
                stat_is(output, "outputMemoryPacketLimit", packet_budget) &&
                stat_is(output, "outputQueueBudgetUs", packet_budget * 1000000L / packet_rate),
                "DoP ENOMEM fallback did not honor the limit with requests already queued");
    } else {
        require(sim.rejects == 0 && sim.polls >= sim.delayed_poll &&
                stat_is(output, "peakOutputPacketsSubmittedNotReaped", queue_packets) &&
                stat_is(output, "outputQueueDrainsWhileFeeding", expected_slots == 12 ? 0 : 1),
                "DoP pause did not distinguish the extended queue from the ordinary queue");
    }
}

void zisan_dop_rate_preserves_pcm_and_native_queues() {
    for (const bool raw : {false, true}) {
        sim = {};
        sim.eligible_out_packets = 0;
        Transport output(endpoint(raw), 705600);
        output.open(5);
        require(stat_is(output, "outputInitialPacketsPerUrb", 32) &&
                stat_is(output, "outputQueueUrbCapacity", 5) &&
                stat_is(output, "outputQueueBudgetUs", 20000),
                "the high-rate DoP queue affected PCM or native DSD");
        output.write(payload.data(), payload.size());
        output.finish();
        check_wire(output, raw ? 0x69 : 0);
        require(stat_is(output, "peakOutputPacketsSubmittedNotReaped", 160),
                "PCM or native DSD used the extended DoP queue");
    }
}

void dop_rejects_bad_payload() {
    sim = {};
    Transport output(endpoint(false, false), 176400);
    output.open(5);
    output.enable_dop();
    const auto good = dop_source(512, 4);
    for (auto [offset, length] : {std::pair<size_t, size_t>{7, good.size()},
                                 {good.size() - 1, good.size()}, {good.size() - 4, good.size()},
                                 {0, 8}, {0, 7}}) {
        auto bad = good;
        if (length == bad.size()) bad[offset] ^= 1;
        bool rejected = false;
        try { output.write(bad.data(), length); }
        catch (const std::invalid_argument&) { rejected = length % 8 == 0; }
        catch (const std::runtime_error&) { rejected = length % 8 != 0; }
        const auto progress = output.progress();
        require(rejected && sim.wire.empty() && sim.accepted == 0
                && progress[0] == 0 && progress[1] == 0
                && stat_is(output, "firstWriteInputFrames", 0),
                "malformed DoP write was accepted or committed part of its payload");
    }
    output.write(good.data(), good.size());
    output.finish();
    check_layout_completion(output, good.size() / 8, 8, 1);
    require(std::equal(good.begin(), good.end(), sim.wire.begin()),
            "rejected DoP writes leaked bytes into a subsequent valid write");
}

void dop_rejects_wrong_endpoint() {
    for (const auto [channels, rate] : {std::pair{1, 176400}, {4, 176400},
                                       {6, 176400}, {8, 176400}, {2, 96000}, {2, 352801}}) {
        sim = {};
        auto device = endpoint(false, false);
        device.channels = channels;
        Transport output(device, rate);
        output.open(5);
        bool rejected = false;
        try { output.enable_dop(); }
        catch (const std::invalid_argument&) { rejected = true; }
        require(rejected && sim.wire.empty() && sim.accepted == 0,
                "DoP enabled on an unsupported channel count or carrier clock");
    }
}

void dop_rejects_small_endpoint() {
    for (const int rate : {1411200, 1536000, 2822400, 3072000}) {
        for (const int subslot : {3, 4}) {
            sim = {};
            auto device = endpoint(false, false);
            device.bits = subslot * 8;
            device.subslot = subslot;
            // One byte below the largest nominal microframe, even when its average would fit.
            device.packet = ((rate + 7999) / 8000) * 2 * subslot - 1;
            Transport output(device, rate);
            bool rejected = false;
            try { output.open(5); }
            catch (const std::runtime_error& error) {
                rejected = std::string(error.what()).find("包容量不足") != std::string::npos;
            }
            require(rejected && sim.alternate == 0 && sim.wire.empty() && sim.accepted == 0,
                    "undersized endpoint was not rejected before streaming");
        }
    }
}

void partial_accept(int groups, bool capped = false) {
    sim = {};
    sim.fail_at_active_prefix = groups;
    sim.high_feedback = groups == 2;
    sim.hold_recovery = capped;
    Transport output(endpoint(true), 1411200);
    output.open(5);
    output.write(payload.data(), payload.size());
    output.finish();
    check_wire(output, 0x69);
    require(sim.first_group_bytes == 22576 && sim.rejected_group_bytes >= 22560 && sim.rejected_group_bytes <= 22656,
            "physical request geometry differs");
    require(sim.rejects == 1 && stat_is(output, "outputSubmitMemoryFallbacks", 1) &&
            stat_is(output, "outputMemoryPacketLimit", 16 * groups + 8) &&
            stat_is(output, "outputPacketsPerUrb", 8), "smaller queue after partial acceptance not enforced");
    require(stat_is(output, "errors", 0), "recoverable rejection increased terminal USB errors");
    if (capped)
        require(!stat_is(output, "outputMemoryGateWaits", 0) && sim.polls == 1,
                "tightened queue did not wait before submitting another OUT request");
}

void memory_wait(bool after_progress) {
    sim = {};
    Transport output(endpoint(true), 1411200);
    output.open(5);
    if (after_progress) {
        constexpr size_t prefix = 24000 * 8;
        output.write(payload.data(), prefix);
        require(!stat_is(output, "completedFrames", 0), "late test had no prior OUT completion");
        sim.hold_on_accept = sim.accepted + 1;
        sim.pressure_on_accept = sim.hold_on_accept;
        output.write(payload.data() + prefix, payload.size() - prefix);
    } else {
        sim.fail_at_active_prefix = 1;
        sim.packet_budget = 16;
        output.write(payload.data(), payload.size());
    }
    output.finish();
    check_wire(output, 0x69);
    require(sim.rejects == 3 && sim.polls == 1 && stat_is(output, "outputMemoryBackpressureRetries", 1) &&
            stat_is(output, "outputMemoryPacketLimit", 16) &&
            stat_is(output, "outputPacketsPerUrb", 4), "bounded OUT wait was not exercised");
    require(!stat_is(output, "outputQueueDrainsWhileFeeding", 0), "draining the last old group must be visible");
}

enum class Failure { ordinary, persistent, cancelled, detached, foreign_dac, normal_rate };

void failure(int error, Failure scenario) {
    sim = {};
    sim.fail_at_active_prefix = 1;
    sim.error = error;
    const bool ordinary_rate = scenario == Failure::normal_rate;
    const bool recovers = scenario == Failure::persistent || scenario == Failure::cancelled || scenario == Failure::detached;
    Transport output(endpoint(!ordinary_rate, scenario != Failure::foreign_dac), ordinary_rate ? 44100 : 1411200);
    output.open(5);
    if (recovers) sim.fail_after = 1;
    if (scenario == Failure::cancelled) sim.on_poll = [&] { output.cancel(); };
    if (scenario == Failure::detached) sim.disconnect_on_poll = ENODEV;

    std::string message;
    try {
        output.write(payload.data(), payload.size());
    } catch (const std::runtime_error& error) {
        message = error.what();
    }
    require(!message.empty() && sim.accepted == 1, "hard failure swallowed or additional source submitted");
    if (scenario == Failure::cancelled)
        require(message.find("USB 输出已取消") != std::string::npos, "cancellation not propagated");
    else if (scenario == Failure::detached)
        require(message.find("收取 USB 等时传输") != std::string::npos, "disconnect not reported during reap");
    else
        require(message.find("errno=" + std::to_string(error)) != std::string::npos, "original errno lost");
    require(stat_is(output, "outputSubmitMemoryFallbacks", recovers ? 2 : 0) &&
            stat_is(output, "outputMemoryBackpressureRetries", recovers ? 1 : 0) &&
            sim.polls == (recovers ? 1 : 0), "wrong number of waits or retries");
    if (scenario == Failure::persistent)
        require(message.find("packets=4") != std::string::npos &&
                message.find("completedFrames=2822") != std::string::npos,
                "permanent memory error not bounded to one OUT completion");
}

void gate_timeout() {
    sim = {};
    sim.fail_at_active_prefix = 2;
    sim.high_feedback = true;
    sim.hold_recovery = true;
    sim.stall_on_poll = true;
    Transport output(endpoint(true), 1411200);
    output.open(5);
    std::string message;
    const auto start = Clock::now();
    try {
        output.write(payload.data(), payload.size());
    } catch (const std::runtime_error& failure) {
        message = failure.what();
    }
    const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start).count();
    require(elapsed >= 900 && elapsed < 1800 && sim.polls < 100 && sim.polls > 10,
            "queue wait did not time out within its budget");
    require(message.find("lastOutSubmitErrno=" + std::to_string(ENOMEM)) != std::string::npos &&
            message.find("activeOutPackets=40") != std::string::npos &&
            stat_is(output, "errors", 1) && stat_is(output, "outputMemoryGateWaits", 1) && sim.rejects == 1,
            "queue timeout lost prior errno or in-flight packet count");
}

void pcm_delayed_reap(bool limited) {
    sim = {};
    sim.max_group = 16;
    sim.eligible_out_packets = 0;
    // At 8 kHz, 196 USB microframes are 24.5 ms, matching the first physical
    // service pause to within one microframe. This advances virtual USB only.
    sim.first_poll_out_packets = limited ? 16 : 196;
    sim.packet_budget = limited ? 192 : 0;
    Transport output(endpoint(false), 1536000);
    output.open(5);
    output.write(payload.data(), payload.size());
    output.finish();
    check_wire(output, 0);
    require(sim.polls > 0, "host pause or memory-pressure wait was never exercised");
    if (limited) {
        require(stat_is(output, "outputMemoryPacketLimit", 192) &&
                stat_is(output, "outputMemoryBackpressureRetries", 1) &&
                stat_is(output, "outputQueueBudgetUs", 24000), "PCM did not respect the smaller in-flight limit");
    } else {
        require(stat_is(output, "outputQueueBudgetUs", 32000) &&
                stat_is(output, "outputQueueDrainsWhileFeeding", 0), "PCM queue ran empty during a 24.5 ms pause");
    }
}

void recover_after_single_rejection() {
    sim = {};
    sim.fail_at_active_prefix = 1;
    sim.eligible_out_packets = 0;
    Transport output(endpoint(true), 1411200);
    output.open(5);
    const auto source = source_bytes(1411200 * 2);
    output.write(source.data(), source.size());
    output.finish();
    check_wire(output, 0x69, source);
    require(sim.rejects == 1 && stat_is(output, "outputMemoryProbeAccepted", 101) &&
            stat_is(output, "outputMemoryProbeRejected", 0) && stat_is(output, "outputMemoryPacketLimit", 0) &&
            stat_is(output, "outputPacketsPerUrb", 8) && stat_is(output, "outputQueueBudgetUs", 104000) &&
            stat_is(output, "outputQueueDrainsWhileFeeding", 0), "single ENOMEM kept the DSD queue too short");
}

void dsd_late_95ms_service_pause(bool limited) {
    sim = {};
    sim.eligible_out_packets = 0;
    sim.delayed_poll = 9;
    sim.delayed_poll_out_packets = 760; // 95 ms at 8,000 packets/s.
    if (limited) sim.packet_budget = 384;
    Transport output(endpoint(true), 1411200);
    output.open(5);
    bool later_pressure_observed = false;
    sim.on_poll = [&] {
        if (sim.polls + 1 != sim.delayed_poll) return;
        require(!stat_is(output, "completedFrames", 0), "the simulated pause occurred before real media progress");
        sim.max_group = 16; // In the observed window 32 failed with ENOMEM and 16 was accepted.
        later_pressure_observed = true;
    };
    const auto source = source_bytes(1411200 / 3);
    output.write(source.data(), source.size());
    output.finish();
    check_wire(output, 0x69, source);
    require(later_pressure_observed, "the virtual USB controller did not exercise the late service pause");
    if (limited) {
        require(sim.rejects > 0 && !stat_is(output, "outputQueueDrainsWhileFeeding", 0)
                && !stat_is(output, "firstOutputEnomemFromAltUs", -1)
                && !stat_is(output, "firstFeedingDrainFromAltUs", -1),
                "a real cap below the paused bus window must still report pressure and drain");
        return;
    }
    const auto facts = output.stats();
    const auto failure = "the model rejected " + std::to_string(sim.rejects) +
        " OUT request(s) or the stream drained with a ready PCM-to-DSD producer: " + facts;
    require(sim.rejects == 0 && stat_is(output, "outputQueueDrainsWhileFeeding", 0), failure.c_str());
    require(stat_is(output, "outputInitialPacketsPerUrb", 16) &&
            stat_is(output, "peakOutputPacketsSubmittedNotReaped", 832),
            "the 104 ms DSD budget was not filled");
}

template<class Output>
void dsd_default_lock_window() {
    if constexpr (requires(Output& output) { output.prepare_processed_dsd_preroll(); }) {
        sim = {};
        sim.eligible_out_packets = 0;
        Output output(endpoint(true), 1411200);
        output.open(5);
        output.prepare_processed_dsd_preroll();
        const auto head = source_bytes(1411200 * 120 / 1000);
        output.write(head.data(), head.size());
        output.finish();
        require(stat_is(output, "prerollCompletedPackets", 33600),
                "default idle DSD must protect 4.2 seconds of settling without trimming source media");
        require(stat_is(output, "outputQueueBudgetUs", 104000) &&
                read_stat(output, "firstMediaQueuedPackets") >= 816 &&
                stat_is(output, "outputQueueDrainsWhileFeeding", 0),
                "120 ms published source prefix did not fill the 104 ms transport queue");
        const auto onset = static_cast<size_t>(read_stat(output, "prerollCompletedFrames")) * 8;
        require(std::equal(head.begin(), head.end(), sim.wire.begin() + onset),
                "receiver settling interval changed the media head");
    } else {
        throw std::runtime_error("DSD settling not supported");
    }
}

void respect_persistent_kernel_cap() {
    sim = {};
    sim.max_group = 16;
    sim.packet_budget = 192;
    sim.eligible_out_packets = 0;
    Transport output(endpoint(false), 1536000);
    output.open(5);
    const auto source = source_bytes(1536000 * 3 / 10);
    output.write(source.data(), source.size());
    output.finish();
    check_wire(output, 0, source);
    require(stat_is(output, "outputMemoryProbeRejected", 2) &&
            stat_is(output, "outputMemoryProbeAccepted", 0) && stat_is(output, "outputMemoryPacketLimit", 192) &&
            stat_is(output, "outputPacketsPerUrb", 4) && stat_is(output, "outputQueueBudgetUs", 24000) &&
            stat_is(output, "errors", 0), "persistent ENOMEM changed the last safe cap or retried too often");
}

int read_stat(const Transport& output, const std::string& name) {
    const auto json = output.stats();
    const auto key = "\"" + name + "\":";
    const auto position = json.find(key);
    require(position != std::string::npos, "first transfer timing missing");
    return std::stoi(json.substr(position + key.size()));
}

void pcm_startup(int rate, bool short_tail) {
    sim = {};
    Transport output(endpoint(false), rate);
    output.open(5);
    require(stat_is(output, "outputInitialPacketsPerUrb", 16) &&
            stat_is(output, "outputQueueBudgetUs", 32000) &&
            stat_is(output, "altToFirstOutSubmitUs", -1), "top-rate PCM was not ready at 16 before media");
    const auto source = short_tail ? source_bytes(313) : payload;
    output.write(source.data(), source.size());
    if (short_tail) require(sim.accepted == 0, "incomplete first short group was sent before finish");
    output.finish();
    check_wire(output, 0, source);
    require(sim.rejects == 0 && read_stat(output, "firstOutInputFrames") == (short_tail ? 313 : rate / 500),
            "first accepted group changed or needed memory fallback");
    const auto write = read_stat(output, "altToFirstWriteUs");
    const auto feedback = read_stat(output, "altToFirstFeedbackSubmitUs");
    const auto attempt = read_stat(output, "altToFirstOutAttemptUs");
    const auto sent = read_stat(output, "altToFirstOutSubmitUs");
    const auto reaped = read_stat(output, "altToFirstOutReapUs");
    require(write >= 0 && write <= feedback && feedback <= attempt && attempt <= sent && sent <= reaped,
            "the startup events did not follow the selected alternate in order");
}

void pcm_abort_startup(bool detach) {
    sim = {};
    Transport output(endpoint(false), 1536000);
    output.open(5);
    if (detach) sim.reap_error = ENODEV;
    else output.cancel();
    std::string why;
    try {
        output.write(payload.data(), payload.size());
    } catch (const std::runtime_error& error) {
        why = error.what();
    }
    const char* expected = detach ? "收取 USB 等时传输" : "USB 输出已取消";
    require(why.find(expected) != std::string::npos && sim.accepted == 0 && sim.wire.empty(),
            "cancelled or detached startup submitted initial source");
}

template <class Output>
void sparse_pcm(bool silence) {
    if constexpr (requires(Output& output) { output.enable_sparse_payload_audit(997, 1499); }) {
        sim = {};
        constexpr unsigned rate = 1536000, frames = rate / 50 + 1024;
        std::vector<uint8_t> input(frames * 8);
        if (!silence) {
            for (unsigned frame = 0; frame < frames; ++frame) {
                const auto phase = 2 * std::numbers::pi * frame / rate;
                const auto left = static_cast<int32_t>(2147483648.0 * .01 * std::sin(997 * phase));
                const auto right = static_cast<int32_t>(2147483648.0 * .02 * std::sin(1499 * phase));
                write_le(input.data() + frame * 8, 4, static_cast<uint32_t>(left));
                write_le(input.data() + frame * 8 + 4, 4, static_cast<uint32_t>(right));
            }
        }
        Output output(endpoint(false), rate);
        output.open(5);
        output.enable_sparse_payload_audit(997, 1499);
        output.write(input.data(), input.size());
        output.finish();
        check_wire(output, 0, input);
        const auto report = output.stats();
        const auto key = std::string("\"payloadSparseWindows\":[[");
        const auto at = report.find(key);
        require(at != std::string::npos, "sparse USB window missing");
        unsigned start = 0, count = 0;
        double rms_l = 0, rms_r = 0, tone_l = 0, tone_r = 0;
        require(std::sscanf(report.c_str() + at + key.size(), "%u,%u,%lf,%lf,%lf,%lf",
                            &start, &count, &rms_l, &rms_r, &tone_l, &tone_r) == 6,
                "invalid sparse USB window");
        require(start == 0 && count >= 940 && count <= 961, "sampling stride or first media index changed");
        require(silence ? (tone_l < -200 && tone_r < -200 && rms_l < -200 && rms_r < -200)
                        : (std::abs(tone_l + 40.0) < .3 && std::abs(tone_r + 33.9794) < .3),
                "the tone tap did not distinguish stereo pilots from silence");
    } else {
        throw std::runtime_error("sparse USB tone audit unavailable");
    }
}

void check_preroll_content(const Transport& output, const std::vector<uint8_t>& source,
                           int requested_packets, int rate = 1411200) {
    require(stat_is(output, "prerollSubmittedPackets", requested_packets) &&
            stat_is(output, "prerollCompletedPackets", requested_packets), "preroll physical packets differ");
    const auto warmup = read_stat(output, "prerollSubmittedFrames");
    const auto prefix = static_cast<size_t>(warmup) * 8;
    const long expected_words = std::lround(requested_packets * (rate / 8000.0));
    require(stat_is(output, "prerollCompletedFrames", warmup) &&
            std::abs(warmup - expected_words) <= 2, "preroll raw words differ");
    require(sim.wire.size() >= prefix + source.size(), "USB stream did not contain the media suffix");
    require(std::all_of(sim.wire.begin(), sim.wire.begin() + prefix,
                        [](auto raw) { return raw == 0x69; }), "preroll sent an invalid DSD silent word");
    require(std::equal(source.begin(), source.end(), sim.wire.begin() + prefix),
            "media was not bit-identical starting at the first real word");
    const auto actual = output.progress();
    require(actual[0] == static_cast<jlong>(source.size()/8) && actual[1] == actual[0],
            "preroll entered the media progress counters");
    require(std::all_of(sim.wire.begin() + prefix + source.size(), sim.wire.end(),
                        [](auto value) { return value == 0x69; }), "non-silent extra bytes after the source tail");
}

template<class Output>
void reference_preroll(Output& output) {
    if constexpr (requires { output.prepare_processed_dsd_preroll(350); })
        output.prepare_processed_dsd_preroll(350);
    else
        output.prepare_processed_dsd_preroll();
}

template<class Output>
void a_b_preroll(bool enabled, bool short_media, bool limited) {
    if constexpr (requires(Output& output) { output.prepare_processed_dsd_preroll(); }) {
        sim = {};
        if (limited) {
            sim.eligible_out_packets = 0;
            sim.packet_budget = 16;
        }
        Output output(endpoint(true), 1411200);
        output.open(5);
        if (enabled) {
            reference_preroll(output);
            reference_preroll(output);
        }
        const auto source = short_media ? source_bytes(313) : payload;
        output.write(source.data(), source.size());
        if (enabled) reference_preroll(output); // No second prelude in the same session.
        output.finish();
        check_preroll_content(output, source, enabled ? 2800 : 0);
        if (limited) require(sim.rejects >= 3 && sim.polls > 0 &&
                            stat_is(output, "outputMemoryBackpressureRetries", 1),
                            "only actual reaped OUT can allow an ENOMEM retry");
        require(read_stat(output, "altToFirstMediaOutReapUs") >= read_stat(output, "altToFirstOutReapUs") &&
                read_stat(output, "altToFirstMediaOutSubmitUs") >= read_stat(output, "altToFirstOutSubmitUs") &&
                (read_stat(output, "firstOutInputFrames") == 0) == enabled,
                "preroll and real media first-event sequence differs");
    } else {
        if (enabled) throw std::runtime_error("private processed DSD preroll unavailable");
        sim = {};
        Output output(endpoint(true), 1411200);
        output.open(5);
        output.write(payload.data(),payload.size());
        output.finish();
        check_wire(output, 0x69);
    }
}

template<class Output>
void preroll_with_full_queue(int ceiling) {
    if constexpr (requires(Output& output) { output.prepare_processed_dsd_preroll(); }) {
        sim = {};
        sim.eligible_out_packets = 0;
        sim.max_group = ceiling;
        Output output(endpoint(true), 1411200);
        output.open(5);
        reference_preroll(output);
        const auto head = source_bytes(1411200 * 120 / 1000);
        output.write(head.data(),head.size());
        output.finish();
        check_preroll_content(output,head,2800);
        require(stat_is(output,"outputQueueBudgetUs",104000) &&
                stat_is(output,"outputPacketsPerUrb",ceiling) &&
                stat_is(output,"firstWriteInputFrames",head.size()/8) &&
                read_stat(output,"firstMediaQueuedPackets") >= 832 - ceiling &&
                stat_is(output,"outputQueueDrainsWhileFeeding",0),
                "120 ms actual media did not maintain the USB queue after preroll");
    } else {
        throw std::runtime_error("private processed DSD preroll unavailable");
    }
}

template<class Output>
void abort_preroll(int disruption) {
    if constexpr (requires(Output& output) { output.prepare_processed_dsd_preroll(); }) {
        sim = {};
        Output output(endpoint(true), 1411200);
        output.open(5);
        output.prepare_processed_dsd_preroll();
        if (disruption == 0) output.cancel();
        if (disruption == 1) {
            sim.eligible_out_packets = 0;
            sim.disconnect_on_poll = ENODEV;
        }
        if (disruption == 2) sim.short_first_out = true;
        bool failed = false;
        try {
            output.write(payload.data(),payload.size());
        } catch (const std::runtime_error&) {
            failed = true;
        }
        require(failed && output.progress()[0] == 0 && output.progress()[1] == 0 &&
                stat_is(output, "altToFirstMediaOutSubmitUs", -1) &&
                std::all_of(sim.wire.begin(), sim.wire.end(), [](auto v) { return v == 0x69; }) &&
                (disruption != 0 || sim.wire.empty()) &&
                (disruption != 2 || stat_is(output, "prerollCompletedPackets", 0)),
                "an aborted or short preroll leaked media or miscounted transmission");
    } else {
        throw std::runtime_error("private processed DSD preroll unavailable");
    }
}

void cancel_after_idle_dsd_has_started() {
    sim = {};
    sim.eligible_out_packets = 0;
    Transport output(endpoint(true), 1411200);
    output.open(5);
    output.prepare_processed_dsd_preroll();
    sim.on_poll = [&] {
        if (sim.polls == 8) output.cancel();
    };
    std::string error;
    try {
        output.write(payload.data(), payload.size());
    } catch (const std::runtime_error& failure) {
        error = failure.what();
    }
    const auto completed_idle_packets = read_stat(output, "prerollCompletedPackets");
    require(error.find("USB 输出已取消") != std::string::npos && sim.polls == 9
            && completed_idle_packets > 0 && completed_idle_packets < 33600,
            "cancel must stop an in-progress 4.2 s prelude at the next transport check");
    require(output.progress()[0] == 0 && output.progress()[1] == 0
            && stat_is(output, "altToFirstMediaOutSubmitUs", -1)
            && std::all_of(sim.wire.begin(), sim.wire.end(), [](auto value) { return value == 0x69; }),
            "cancelled prelude moved the media position or sent a media byte");
}

constexpr jint java_region_limit = 1 << 20;

void jni_write(JNIEnv& env, Transport& output, std::vector<uint8_t>& data, jint offset, jint length) {
    JNI_USB(write)(&env, nullptr, reinterpret_cast<jlong>(&output), &data, offset, length);
}

void jni_full_dsd_startup(int rate, int preroll_ms = 4200) {
    sim = {};
    sim.eligible_out_packets = 0;
    Transport output(endpoint(true), rate);
    output.open(5);
    if (preroll_ms) output.prepare_processed_dsd_preroll(preroll_ms);
    auto prefill = source_bytes(rate * 120 / 1000 + 2);
    auto tail = source_bytes(313);
    const auto bytes = static_cast<jint>(prefill.size() - 16);
    JNIEnv env;
    env.after_copy = [&] {
        require(sim.accepted == 0, "USB began before the entire Java prefill was copied");
    };
    jni_write(env, output, prefill, 8, bytes);
    require(env.exception.empty(), ("JNI rejected the real prefill: " + env.exception).c_str());
    const std::vector<std::pair<jint, jint>> prefill_regions{
        {8, java_region_limit}, {8 + java_region_limit, bytes - java_region_limit}};
    require(env.copied_regions == prefill_regions, "prefill JNI slices differ from frame-aligned bounds");
    const auto queued_packets = preroll_ms ? read_stat(output, "firstMediaQueuedPackets") : active_out_packets();
    env.after_copy = {};
    jni_write(env, output, tail, 0, static_cast<jint>(tail.size()));
    require(env.exception.empty(), "final short Java write failed");
    output.finish();
    auto expected = std::vector<uint8_t>(prefill.begin() + 8, prefill.end() - 8);
    expected.insert(expected.end(), tail.begin(), tail.end());
    check_preroll_content(output, expected, preroll_ms * 8, rate);
    require(stat_is(output, "firstWriteInputFrames", rate * 120 / 1000) &&
            stat_is(output, "outputQueueBudgetUs", 104000) &&
            queued_packets >= 832 - 16,
            "JNI slices changed the logical first write or the verified media queue");
}

void jni_scope_and_boundary() {
    for (const auto candidate : {endpoint(false), endpoint(true, false)}) {
        sim = {};
        Transport output(candidate, 1411200);
        output.open(5);
        auto data = source_bytes(java_region_limit / 8 + 1);
        JNIEnv too_large;
        jni_write(too_large, output, data, 0, java_region_limit + 8);
        require(too_large.exception.find("1 MiB") != std::string::npos &&
                too_large.copied_regions.empty() && sim.accepted == 0,
                "another USB mode acquired the ZiSan startup allowance");
        JNIEnv exact;
        jni_write(exact, output, data, 0, java_region_limit);
        require(exact.exception.empty() && exact.copied_regions ==
                std::vector<std::pair<jint, jint>>{{0, java_region_limit}},
                "aligned 1 MiB write is not accepted by ordinary USB modes");
        output.finish();
        data.resize(java_region_limit);
        check_wire(output, candidate.rawDsd ? 0x69 : 0, data);
    }
    sim = {};
    Transport output(endpoint(true), 1411200);
    output.open(5);
    auto data = source_bytes(169345);
    const auto excess = static_cast<jint>(data.size());
    JNIEnv invalid;
    jni_write(invalid, output, data, 0, excess);
    require(invalid.exception.find("120 ms") != std::string::npos && invalid.copied_regions.empty() &&
            sim.accepted == 0, "44.1 kHz family accepted a startup larger than the exact 120 ms budget");
    for (const auto [offset, count] : {std::pair{0, -1}, std::pair{-1, 16}, std::pair{4, excess},
                                       std::pair{INT_MAX, 16}, std::pair{8, 7}}) {
        JNIEnv outside;
        jni_write(outside, output, data, offset, count);
        require(!outside.exception.empty() && outside.copied_regions.empty() && sim.accepted == 0,
                "invalid Java byte array range or incomplete frame reached the USB queue");
    }
    JNIEnv first;
    jni_write(first, output, data, 0, 0);
    require(first.exception.empty() && first.copied_regions.empty() && sim.accepted == 0,
            "empty startup write accessed the USB queue");
    jni_write(first, output, data, 0, 8);
    require(first.exception.empty() && stat_is(output, "firstWriteInputFrames", 1),
            "first actual frame was not recorded after the rejected writes");
    JNIEnv next;
    jni_write(next, output, data, 0, java_region_limit + 8);
    require(next.exception.find("1 MiB") != std::string::npos && next.copied_regions.empty() && sim.accepted == 0,
            "second logical write was unexpectedly allowed to exceed 1 MiB");
    output.finish();
    data.resize(8);
    check_wire(output, 0x69, data);
}

void jni_failed_copy_is_uncommitted(bool cancel) {
    sim = {};
    Transport output(endpoint(true), 1411200);
    output.open(5);
    output.prepare_processed_dsd_preroll();
    auto data = source_bytes(169344);
    JNIEnv fault;
    if (cancel) fault.after_copy = [&] { output.cancel(); };
    else fault.fail_region = 2;
    jni_write(fault, output, data, 0, static_cast<jint>(data.size()));
    require(fault.exception == (cancel ? "USB 输出已取消" : "simulated JNI array copy failure") &&
            fault.copied_regions.size() == (cancel ? 1 : 2) && sim.accepted == 0 && sim.wire.empty() &&
            stat_is(output, "firstWriteInputFrames", 0) && stat_is(output, "prerollSubmittedPackets", 0) &&
            output.progress()[0] == 0 && output.progress()[1] == 0,
            "interrupted Java copy started preroll or advanced past audio that never reached USB");
    if (!cancel) {
        JNIEnv retry;
        // An earlier complete slice must not survive into a retry.
        data = source_bytes(313);
        jni_write(retry, output, data, 0, static_cast<jint>(data.size()));
        require(retry.exception.empty(), "valid write following a copy failure was not accepted");
        output.finish();
        check_preroll_content(output, data, 33600);
    }
}

void jni_submit_failure_preserves_media_checkpoint() {
    sim = {};
    auto data = source_bytes(169344);
    {
        Transport output(endpoint(true), 1411200);
        output.open(5);
        output.prepare_processed_dsd_preroll();
        sim.error = ENODEV;
        sim.fail_after = 1;
        JNIEnv failed;
        jni_write(failed, output, data, 0, static_cast<jint>(data.size()));
        require(failed.exception.find("errno=" + std::to_string(ENODEV)) != std::string::npos &&
                failed.copied_regions.size() == 2 && sim.accepted == 1 &&
                output.progress()[0] == 0 && output.progress()[1] == 0 &&
                std::all_of(sim.wire.begin(), sim.wire.end(), [](auto byte) { return byte == 0x69; }),
                "failed USB submission was reported as a successful media write");
    }
    require(sim.live.empty() && sim.alternate == 0, "terminal JNI write failure did not release the open session");
    sim = {};
    Transport next(endpoint(true), 1411200);
    next.open(5);
    next.prepare_processed_dsd_preroll();
    JNIEnv resumed;
    jni_write(resumed, next, data, 0, static_cast<jint>(data.size()));
    require(resumed.exception.empty(), "failed startup interfered with reopening the USB output");
    next.finish();
    check_preroll_content(next, data, 33600);
}

template<class Output>
void resume_preroll(bool seek) {
    if constexpr (requires(Output& output) { output.prepare_processed_dsd_preroll(); }) {
        sim = {};
        size_t completed;
        {
            Output first(endpoint(true), 1411200);
            first.open(5);
            first.prepare_processed_dsd_preroll();
            first.write(payload.data(), 20000 * 8);
            completed=static_cast<size_t>(first.progress()[1]);
            first.cancel();
            require(completed > 0 && completed < 20000, "partial playback checkpoint was not observed");
        }
        const auto offset = seek ? size_t{10317} : completed;
        std::vector<uint8_t> suffix(payload.begin(),payload.end());
        suffix.erase(suffix.begin(),suffix.begin()+offset*8);
        sim = {};
        Output next(endpoint(true), 1411200);
        next.open(5);
        next.prepare_processed_dsd_preroll();
        next.write(suffix.data(),suffix.size());
        next.finish();
        check_preroll_content(next,suffix,33600);
    } else {
        throw std::runtime_error("private processed DSD preroll unavailable");
    }
}
}

int main() {
    test_case("clock_probe_claims_control_without_touching_stream", [] { probe_clock_without_streaming(ClockProbe::success); });
    test_case("clock_probe_restores_kernel_detached_stream", [] { probe_clock_without_streaming(ClockProbe::coupled_driver); });
    test_case("clock_probe_range_failure_releases_control", [] { probe_clock_without_streaming(ClockProbe::range_error); });
    test_case("clock_probe_claim_failure_preserves_drivers", [] { probe_clock_without_streaming(ClockProbe::claim_error); });
    test_case("one_active_second_reject", [] { partial_accept(1); });
    test_case("two_active_third_reject_feedback", [] { partial_accept(2); });
    test_case("bounded_new_queue_during_old_urbs", [] { partial_accept(2, true); });
    test_case("aggregate_budget_requires_out_reap", [] { memory_wait(false); });
    test_case("pressure_after_real_completion", [] { memory_wait(true); });
    test_case("persistent", [] { failure(ENOMEM, Failure::persistent); });
    test_case("cancel", [] { failure(ENOMEM, Failure::cancelled); });
    test_case("detach_during_wait", [] { failure(ENOMEM, Failure::detached); });
    test_case("terminal_pipe", [] { failure(EPIPE, Failure::ordinary); });
    test_case("terminal_no_device", [] { failure(ENODEV, Failure::ordinary); });
    test_case("foreign_dac", [] { failure(ENOMEM, Failure::foreign_dac); });
    test_case("normal_rate_pcm_error", [] { failure(ENOMEM, Failure::normal_rate); });
    test_case("cap_timeout_preserves_enomem", gate_timeout);

    std::vector<unsigned> dsd;
    test_case("normal_dsd", [&] { dsd = normal(true, 1411200); });
    test_case("dsd_smaller_groups_preserve_phase", [&] {
        require(normal(true, 1411200, 4) == dsd, "pre-accept disaggregation changed DSD phase");
    });
    std::vector<unsigned> pcm;
    test_case("normal_pcm", [&] { pcm = normal(false, 1536000); });
    test_case("pcm_smaller_groups_preserve_phase", [&] {
        require(normal(false, 1536000, 4) == pcm, "pre-accept disaggregation changed PCM phase");
    });
    test_case("dsd1024_first_invalid_feedback", [] { normal(true, 1411200, 32, 0); });
    test_case("pcm1536_first_invalid_feedback", [] { normal(false, 1536000, 32, 0); });
    test_case("dsd1024_later_invalid_feedback", [] { normal(true, 1411200, 32, 3); });
    test_case("pcm1536_later_invalid_feedback", [] { normal(false, 1536000, 32, 3); });
    test_case("pcm_survives_24_5ms_service_pause", [] { pcm_delayed_reap(false); });
    test_case("pcm_smaller_usbfs_budget", [] { pcm_delayed_reap(true); });
    test_case("dsd_recovers_total_budget_after_transient_enomem", recover_after_single_rejection);
    test_case("dsd_zi_san_keeps_media_during_late_95ms_service_pause", [] { dsd_late_95ms_service_pause(false); });
    test_case("dsd_zi_san_reports_actual_drain_when_usbfs_caps_queue", [] { dsd_late_95ms_service_pause(true); });
    test_case("pcm_probe_backs_off_under_persistent_enomem", respect_persistent_kernel_cap);
    test_case("pcm1536_startup_with_16_microframes", [] { pcm_startup(1536000, false); });
    test_case("pcm1411_startup_with_16_microframes", [] { pcm_startup(1411200, false); });
    test_case("pcm_short_final_chunk_preserves_only_real_frames", [] { pcm_startup(1536000, true); });
    test_case("pcm_startup_cancel_cannot_submit_source", [] { pcm_abort_startup(false); });
    test_case("pcm_startup_detach_cannot_submit_source", [] { pcm_abort_startup(true); });
    for (const int channels : {4, 6, 8}) {
        for (const int bits : {24, 32}) {
            const auto name = "pcm_" + std::to_string(channels) + "ch_" + std::to_string(bits) + "bit";
            test_case(name.c_str(), [=] { multichannel_pcm(channels, bits); });
        }
    }
    for (const int rate : {176400, 192000, 352800, 384000, 705600, 768000,
                           1411200, 1536000, 2822400, 3072000}) {
        for (const size_t width : {3, 4}) {
            const auto name = "dop_" + std::to_string(rate) + "hz_" + std::to_string(width) + "byte";
            test_case(name.c_str(), [=] { dop_carrier(rate, width, width); });
        }
        const auto padded = "dop_" + std::to_string(rate) + "hz_24in32";
        test_case(padded.c_str(), [=] { dop_carrier(rate, 3, 4); });
    }
    test_case("dop_audit_submitted_3byte_with_tail", [] { dop_payload_audit(3, 3); });
    test_case("dop_audit_submitted_4byte_with_tail", [] { dop_payload_audit(4, 4); });
    test_case("dop_audit_submitted_24in32_with_tail", [] { dop_payload_audit(3, 4); });
    test_case("dop_audit_non_idle_media_has_no_tail_errors", [] { dop_payload_audit(3, 4, DopAuditCase::NonIdle); });
    test_case("dop_audit_detects_swapped_markers_and_bad_tail", [] { dop_payload_audit(3, 4, DopAuditCase::Corrupt); });
    test_case("dop_audit_ignores_rejected_submit", dop_audit_ignores_rejected_submit);
    test_case("dop_zisan_705600_survives_24_5ms_pause", [] { dop_queue_replay(705600, endpoint(false), 12); });
    test_case("dop_zisan_768000_survives_24_5ms_pause", [] { dop_queue_replay(768000, endpoint(false), 12); });
    test_case("dop_zisan_memory_fallback_keeps_active_urbs_and_media", [] { dop_queue_replay(705600, endpoint(false), 12, 192); });
    test_case("dop_foreign_dac_keeps_normal_queue", [] { dop_queue_replay(705600, endpoint(false, false), 5); });
    test_case("dop_zisan_lower_carrier_keeps_normal_queue", [] { dop_queue_replay(352800, endpoint(false), 5); });
    test_case("dop_zisan_4000_packets_per_second_keeps_normal_queue", [] {
        auto device = endpoint(false);
        device.interval = 2;
        dop_queue_replay(705600, device, 5);
    });
    test_case("dop_zisan_carrier_preserves_pcm_and_native_queues", zisan_dop_rate_preserves_pcm_and_native_queues);
    test_case("dop_rejects_bad_markers_padding_and_lengths", dop_rejects_bad_payload);
    test_case("dop_rejects_wrong_channel_count_and_carrier", dop_rejects_wrong_endpoint);
    test_case("dop_rejects_insufficient_high_rate_endpoint_capacity", dop_rejects_small_endpoint);
    test_case("sparse_usb_actual_stereo_pilots", [] { sparse_pcm<Transport>(false); });
    test_case("sparse_usb_actual_silence_control", [] { sparse_pcm<Transport>(true); });
    test_case("dsd_0ms_negative_control_native_payload", [] { a_b_preroll<Transport>(false, false, false); });
    test_case("dsd_350ms_preroll_media_unchanged", [] { a_b_preroll<Transport>(true, false, false); });
    test_case("dsd_zi_san_default_window_keeps_the_first_media_word", dsd_default_lock_window<Transport>);
    test_case("dsd_350ms_short_media_tail_is_exact", [] { a_b_preroll<Transport>(true, true, false); });
    test_case("dsd_preroll_memory_gate_uses_reaped_out", [] { a_b_preroll<Transport>(true, false, true); });
    test_case("dsd_preroll_keeps_16_packet_queue_full", [] { preroll_with_full_queue<Transport>(16); });
    test_case("dsd_preroll_keeps_8_packet_queue_full", [] { preroll_with_full_queue<Transport>(8); });
    test_case("dsd_cancel_prevents_preroll_and_media", [] { abort_preroll<Transport>(0); });
    test_case("dsd_cancel_during_default_preroll_preserves_media_position", cancel_after_idle_dsd_has_started);
    test_case("dsd_detach_aborts_before_first_media", [] { abort_preroll<Transport>(1); });
    test_case("dsd_short_preroll_packet_not_counted", [] { abort_preroll<Transport>(2); });
    test_case("dsd_pause_resume_uses_completed_media_checkpoint", [] { resume_preroll<Transport>(false); });
    test_case("dsd_seek_reopens_at_requested_media_word", [] { resume_preroll<Transport>(true); });
    test_case("jni_44k_family_first_write_169344_frames", [] { jni_full_dsd_startup(1411200); });
    test_case("jni_48k_family_first_write_184320_frames", [] { jni_full_dsd_startup(1536000); });
    test_case("jni_zero_preroll_still_prefills_120ms", [] { jni_full_dsd_startup(1411200, 0); });
    test_case("jni_1mib_boundary_scope_and_frame_bounds", jni_scope_and_boundary);
    test_case("jni_second_region_failure_cannot_submit_or_skip_frames", [] { jni_failed_copy_is_uncommitted(false); });
    test_case("jni_cancel_after_first_region_never_starts_usb", [] { jni_failed_copy_is_uncommitted(true); });
    test_case("jni_detach_returns_failure_then_reopens_from_exact_checkpoint", jni_submit_failure_preserves_media_checkpoint);
    std::cout << "USB transport replay: " << passed << " passed, " << failed << " failed\n";
    return failed ? 1 : 0;
}
