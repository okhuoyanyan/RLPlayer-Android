// SPDX-License-Identifier: GPL-3.0-or-later
#include "android_adreno_fir.h"
#include "dsd_cic.h"

#ifdef __ANDROID__
#include "android_fixed_fir.h"

#include <algorithm>
#include <array>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <limits>
#include <type_traits>
#include <utility>

namespace rlplayer::android::adreno_fir {
namespace {

// OpenCL 1.2 ABI types. The vendor ICD is optional and loaded at runtime.
using Int = int32_t;
using UInt = uint32_t;
using Flags = uint64_t;
using Platform = struct PlatformHandle*;
using Device = struct DeviceHandle*;
using Context = struct ContextHandle*;
using Queue = struct QueueHandle*;
using Program = struct ProgramHandle*;
using Kernel = struct KernelHandle*;
using Mem = struct MemHandle*;
using Event = struct EventHandle*;
using ContextCallback = void (*)(const char*, const void*, size_t, void*);
using ProgramCallback = void (*)(Program, void*);

constexpr Int kOk = 0;
constexpr Flags kGpu = 1u << 2;
constexpr Flags kWriteOnly = 1u << 1, kReadOnly = 1u << 2, kCopyHostPtr = 1u << 5;
constexpr UInt kDeviceName = 0x102b, kDeviceVendor = 0x102c, kDriverVersion = 0x102d;
constexpr UInt kDeviceVersion = 0x102f;

struct OpenCl {
    void* handle = nullptr;
    Int (*get_platforms)(UInt, Platform*, UInt*) = nullptr;
    Int (*get_devices)(Platform, Flags, UInt, Device*, UInt*) = nullptr;
    Int (*device_info)(Device, UInt, size_t, void*, size_t*) = nullptr;
    Context (*create_context)(const intptr_t*, UInt, const Device*, ContextCallback, void*, Int*) = nullptr;
    Queue (*create_queue)(Context, Device, Flags, Int*) = nullptr;
    Program (*create_program)(Context, UInt, const char**, const size_t*, Int*) = nullptr;
    Int (*build_program)(Program, UInt, const Device*, const char*, ProgramCallback, void*) = nullptr;
    Kernel (*create_kernel)(Program, const char*, Int*) = nullptr;
    Mem (*create_buffer)(Context, Flags, size_t, void*, Int*) = nullptr;
    Int (*set_arg)(Kernel, UInt, size_t, const void*) = nullptr;
    Int (*enqueue_kernel)(Queue, Kernel, UInt, const size_t*, const size_t*, const size_t*, UInt, const Event*, Event*) = nullptr;
    Int (*read_buffer)(Queue, Mem, UInt, size_t, size_t, void*, UInt, const Event*, Event*) = nullptr;
    Int (*write_buffer)(Queue, Mem, UInt, size_t, size_t, const void*, UInt, const Event*, Event*) = nullptr;
    Int (*finish)(Queue) = nullptr;
    Int (*release_mem)(Mem) = nullptr;
    Int (*release_kernel)(Kernel) = nullptr;
    Int (*release_program)(Program) = nullptr;
    Int (*release_queue)(Queue) = nullptr;
    Int (*release_context)(Context) = nullptr;

    ~OpenCl() { if (handle) dlclose(handle); }

    bool load() {
        handle = dlopen("libOpenCL.so", RTLD_NOW | RTLD_LOCAL);
        if (!handle) return false;
        const auto symbol = [&](auto& function, const char* name) {
            function = reinterpret_cast<std::decay_t<decltype(function)>>(dlsym(handle, name));
            return function != nullptr;
        };
        return symbol(get_platforms, "clGetPlatformIDs") && symbol(get_devices, "clGetDeviceIDs")
            && symbol(device_info, "clGetDeviceInfo") && symbol(create_context, "clCreateContext")
            && symbol(create_queue, "clCreateCommandQueue") && symbol(create_program, "clCreateProgramWithSource")
            && symbol(build_program, "clBuildProgram") && symbol(create_kernel, "clCreateKernel")
            && symbol(create_buffer, "clCreateBuffer") && symbol(set_arg, "clSetKernelArg")
            && symbol(enqueue_kernel, "clEnqueueNDRangeKernel") && symbol(read_buffer, "clEnqueueReadBuffer")
            && symbol(write_buffer, "clEnqueueWriteBuffer") && symbol(finish, "clFinish")
            && symbol(release_mem, "clReleaseMemObject") && symbol(release_kernel, "clReleaseKernel")
            && symbol(release_program, "clReleaseProgram") && symbol(release_queue, "clReleaseCommandQueue")
            && symbol(release_context, "clReleaseContext");
    }

    std::string info(Device device, UInt name) const {
        size_t size = 0;
        if (device_info(device, name, 0, nullptr, &size) != kOk || !size || size > 1024) return {};
        std::string value(size, '\0');
        if (device_info(device, name, size, value.data(), nullptr) != kOk) return {};
        value.resize(std::strlen(value.c_str()));
        return value;
    }
};

// A signed 32x64 product fits in 96 bits; a fourth limb extends its sign.
// All operations on limbs are unsigned, explicitly modulo 2^32.
constexpr char kSource[] = R"CLC(
uint4 multiply_signed(int x, uint2 c) {
    uint ux = as_uint(x);
    // Add x * unsigned low limb and (x * signed high limb) << 32.
    uint sign_x = 0u - (ux >> 31);
    uint sign_c = 0u - (c.y >> 31);
    uint low = ux * c.x;
    uint low_hi = mul_hi(ux, c.x) - (c.x & sign_x);
    uint high = ux * c.y;
    uint high_hi = mul_hi(ux, c.y) - (c.y & sign_x) - (ux & sign_c);
    uint sign_low = 0u - (low_hi >> 31);
    uint mid = low_hi + high;
    uint carry = mid < low_hi;
    uint upper = high_hi + sign_low;
    uint carry_up = (upper < high_hi) | (carry & (upper == 0xffffffffu));
    return (uint4)(low, mid, upper + carry, sign_low - (high_hi >> 31) + carry_up);
}

uint4 add_wide(uint4 a, uint4 b) {
    uint4 sum = a + b;
    uint carry = sum.x < a.x;
    uint next = (sum.y < a.y) | (carry && sum.y == 0xffffffffu);
    sum.y += carry;
    carry = (sum.z < a.z) | (next && sum.z == 0xffffffffu);
    sum.z += next;
    sum.w += carry;
    return sum;
}

__kernel void fixed_fir(__global const uint2* coefficients, __global const int* history,
                        __global const int2* map, int taps, int channels, int history_size,
                        __global uint4* accumulators) {
    size_t index = get_global_id(0);
    size_t frame = index / (size_t)channels;
    int channel = (int)(index % (size_t)channels);
    int base = map[frame].x;
    int phase = map[frame].y;
    __global const uint2* coeff = coefficients + (size_t)phase * taps;
    __global const int* sample = history + (size_t)channel * history_size + base;
    uint4 sum = (uint4)(0u);
    int active = min(taps, base + 1);
    for (int tap = 0; tap < active; ++tap)
        sum = add_wide(sum, multiply_signed(sample[-tap], coeff[tap]));
    accumulators[index] = sum;
}

#ifdef RLPLAYER_DSD_KERNELS
__kernel void packed_dsd_cic(__global const uchar* bytes, __global const short* lookup,
    uint count, uint stride, uint first, uint prior, __global short* output) {
    const uint n = (uint)get_global_id(0);
    const uint channel = (uint)get_global_id(1);
    const uint bit = first + n * 4u;
    __global const uchar* word = bytes + channel * stride + bit / 8u;
    const uint key = ((((uint)word[0] << 24) | ((uint)word[1] << 16) |
                      ((uint)word[2] << 8) | word[3]) >> (7u - (bit & 7u))) & 0x7ffffu;
    const int sum = lookup[key & 255u] + lookup[256u + ((key >> 8u) & 255u)] + lookup[512u + (key >> 16u)];
    const uint valid = min(19u, prior + bit + 1u);
    output[channel * count + n] = (short)(2 * sum - lookup[520u + valid]);
}

#pragma OPENCL FP_CONTRACT OFF
__kernel void dsd_interpolation(__global const float2* coefficients,
    __global const float2* history, uint frames, uint stride, uint base, uint phase,
    uint phases, __global float2* output) {
    const uint n = (uint)get_global_id(0);
    const uint channel = (uint)get_global_id(1);
    const uint i = phase + n;
    const uint p = i & (phases - 1u);
    const uint b = base + i / phases;
    const uint count = min(16u, b + 1u);
    float hi = 0.0f, lo = 0.0f;
    for (uint j = 0; j < count; ++j) {
        const float2 h = history[channel * stride + b - j];
        const float2 c = coefficients[j * phases + p];
        const float product = h.x * c.x;
        const float residual = fma(h.x, c.x, -product) + h.x * c.y + h.y * c.x;
        const float sum = hi + product;
        const float z = sum - hi;
        lo += (hi - (sum - z)) + (product - z) + residual;
        hi = sum;
    }
    const float sum = hi + lo;
    output[channel * frames + n] = (float2)(sum, lo - (sum - hi));
}
#endif
)CLC";

struct Buffer {
    Mem value = nullptr;
    size_t bytes = 0;
};

std::string lowercase(std::string text) {
    for (char& value : text) value = static_cast<char>(std::tolower(static_cast<unsigned char>(value)));
    return text;
}

}

struct Session::Impl {
    OpenCl api;
    Context context = nullptr;
    Queue queue = nullptr;
    Program program = nullptr;
    Kernel kernel = nullptr;
    Kernel cic_kernel = nullptr;
    Kernel interpolation_kernel = nullptr;
    Mem coefficients = nullptr;
    Buffer sample_buffer, map_buffer, result_buffer;
    Buffer cic_table;
    Buffer interpolation_coefficients;
    std::vector<double> interpolation_cache;
    std::vector<std::array<float,2>> interpolation_input, interpolation_output;
    std::string device, version, driver, fallback;
    std::vector<int64_t> cached_coefficients;
    size_t cached_phases = 0, cached_taps = 0;
    std::vector<int32_t> history;
    std::vector<std::array<int32_t, 2>> mapping;
    std::vector<std::array<uint32_t, 4>> returned;
    double init_ms = 0, dispatch_ms = 0;
    uint64_t interpolation_blocks = 0, interpolation_samples = 0;
    double interpolation_ms = 0, interpolation_error = 0;
    bool interpolation_failed = false;
    std::string interpolation_fallback;

    ~Impl() {
        if (coefficients) api.release_mem(coefficients);
        if (sample_buffer.value) api.release_mem(sample_buffer.value);
        if (map_buffer.value) api.release_mem(map_buffer.value);
        if (result_buffer.value) api.release_mem(result_buffer.value);
        if (kernel) api.release_kernel(kernel);
        if (cic_kernel) api.release_kernel(cic_kernel);
        if (cic_table.value) api.release_mem(cic_table.value);
        if (interpolation_coefficients.value) api.release_mem(interpolation_coefficients.value);
        if (interpolation_kernel) api.release_kernel(interpolation_kernel);
        if (program) api.release_program(program);
        if (queue) api.release_queue(queue);
        if (context) api.release_context(context);
    }

    bool initialize(bool dsd) {
        const auto started = std::chrono::steady_clock::now();
        if (!api.load()) return false;
        UInt platform_count = 0;
        if (api.get_platforms(0, nullptr, &platform_count) != kOk || !platform_count || platform_count > 32) return false;
        std::vector<Platform> platforms(platform_count);
        if (api.get_platforms(platform_count, platforms.data(), nullptr) != kOk) return false;
        Device selected = nullptr;
        for (Platform platform : platforms) {
            UInt count = 0;
            if (api.get_devices(platform, kGpu, 0, nullptr, &count) != kOk || !count || count > 32) continue;
            std::vector<Device> devices(count);
            if (api.get_devices(platform, kGpu, count, devices.data(), nullptr) != kOk) continue;
            for (Device candidate : devices) {
                const auto name = api.info(candidate, kDeviceName);
                const auto vendor = api.info(candidate, kDeviceVendor);
                if (lowercase(name).find("adreno") == std::string::npos
                    || lowercase(vendor).find("qualcomm") == std::string::npos) continue;
                selected = candidate;
                device = name;
                version = api.info(candidate, kDeviceVersion);
                driver = api.info(candidate, kDriverVersion);
                break;
            }
            if (selected) break;
        }
        if (!selected) return false;
        Int status = 0;
        context = api.create_context(nullptr, 1, &selected, nullptr, nullptr, &status);
        if (!context || status != kOk) return false;
        queue = api.create_queue(context, selected, 0, &status);
        if (!queue || status != kOk) return false;
        const char* source = kSource;
        program = api.create_program(context, 1, &source, nullptr, &status);
        const char* options = dsd ? "-cl-std=CL1.2 -DRLPLAYER_DSD_KERNELS=1" : "-cl-std=CL1.2";
        if (!program || status != kOk || api.build_program(program, 1, &selected, options, nullptr, nullptr) != kOk)
            return false;
        kernel = api.create_kernel(program, "fixed_fir", &status);
        init_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count();
        return kernel && status == kOk;
    }

    bool reject(const char* reason) {
        fallback = reason;
        return false;
    }

    template <typename T>
    Mem buffer(Flags flags, size_t count, T* bytes) {
        Int status = 0;
        Mem mem = api.create_buffer(context, flags, count * sizeof(T), bytes, &status);
        if (status != kOk && mem) api.release_mem(mem);
        return status == kOk ? mem : nullptr;
    }

    bool load_coefficients(const fixed_fir::Block& block) {
        const size_t phases = block.phases.size();
        const size_t taps = block.taps;
        bool same = coefficients && cached_phases == phases && cached_taps == taps;
        for (size_t i = 0; i < phases; ++i) {
            if (block.phases[i].size() != taps) return reject("opencl_coefficient_shape");
            if (same && std::memcmp(cached_coefficients.data() + i * taps, block.phases[i].data(), taps * sizeof(int64_t)))
                same = false;
        }
        if (same) return true;
        if (coefficients) {
            api.release_mem(coefficients);
            coefficients = nullptr;
        }
        cached_coefficients.resize(phases * taps);
        for (size_t i = 0; i < phases; ++i) {
            std::copy(block.phases[i].begin(), block.phases[i].end(), cached_coefficients.data() + i * taps);
        }
        // Android arm64 little-endian int64 maps to kernel uint2 {lo, hi}.
        coefficients = buffer(kReadOnly | kCopyHostPtr, cached_coefficients.size(), cached_coefficients.data());
        if (!coefficients) return reject("opencl_coefficient_upload");
        cached_phases = phases;
        cached_taps = taps;
        return true;
    }

    bool reserve(Buffer& target, Flags flags, size_t bytes) {
        if (target.value && target.bytes >= bytes) return true;
        Mem replacement = buffer<uint8_t>(flags, bytes, nullptr);
        if (!replacement) return false;
        if (target.value) api.release_mem(target.value);
        target = {replacement, bytes};
        return true;
    }

    bool execute_interpolation(const DsdInterpolationBlock& block, double* const* output) {
        if (interpolation_failed) return false;
        const auto reject_interpolation = [&](const char* why) {
            interpolation_failed = true;
            interpolation_fallback = why;
            return false;
        };
        const auto started = std::chrono::steady_clock::now();
        const size_t channels = block.history.size();
        if (!channels || channels > 2 || block.taps != 16 || block.frames > 1048576 ||
                block.phases < 4 || block.phases > 256 || (block.phases & (block.phases - 1)) ||
                block.coefficients.size() != block.phases * block.taps)
            return false;
        const size_t stride = block.history[0].size();
        if (block.base >= stride || block.base + (block.frames + block.phase - 1) / block.phases >= stride)
            return reject_interpolation("dsd_interpolation_history_shape");
        if (!interpolation_kernel) {
            Int status = 0;
            interpolation_kernel = api.create_kernel(program, "dsd_interpolation", &status);
            if (!interpolation_kernel || status != kOk)
                return reject_interpolation("dsd_interpolation_kernel_unavailable");
        }
        const auto split = [](double value) {
            const auto high = static_cast<float>(value);
            return std::array<float,2>{high, static_cast<float>(value - high)};
        };
        if (interpolation_cache != block.coefficients) {
            const size_t coefficients = block.coefficients.size();
            interpolation_input.resize(coefficients);
            for (size_t p = 0; p < block.phases; ++p)
                for (size_t t = 0; t < block.taps; ++t)
                    interpolation_input[t * block.phases + p] = split(block.coefficients[p * block.taps + t]);
            const size_t bytes = coefficients * sizeof(interpolation_input[0]);
            if (!reserve(interpolation_coefficients, kReadOnly, bytes) ||
                api.write_buffer(queue, interpolation_coefficients.value, 1, 0, bytes,
                                 interpolation_input.data(), 0, nullptr, nullptr) != kOk)
                return reject_interpolation("dsd_interpolation_coefficients");
            interpolation_cache = block.coefficients;
        }
        interpolation_input.resize(stride * channels);
        for (size_t ch = 0; ch < channels; ++ch)
            for (size_t i = 0; i < stride; ++i) interpolation_input[ch * stride + i] = split(block.history[ch][i]);
        interpolation_output.resize(block.frames * channels);
        const size_t input_bytes = interpolation_input.size() * sizeof(interpolation_input[0]);
        const size_t output_bytes = interpolation_output.size() * sizeof(interpolation_output[0]);
        if (!reserve(sample_buffer, kReadOnly, input_bytes) || !reserve(result_buffer, kWriteOnly, output_bytes))
            return reject_interpolation("dsd_interpolation_buffers");
        const UInt frames = static_cast<UInt>(block.frames), samples = static_cast<UInt>(stride),
                   base = static_cast<UInt>(block.base), phase = static_cast<UInt>(block.phase),
                   phases = static_cast<UInt>(block.phases);
        const auto argument = [&](UInt index, const auto& value) {
            return api.set_arg(interpolation_kernel, index, sizeof(value), &value) == kOk;
        };
        if (!argument(0, interpolation_coefficients.value) || !argument(1, sample_buffer.value) ||
            !argument(2, frames) || !argument(3, samples) || !argument(4, base) ||
            !argument(5, phase) || !argument(6, phases) || !argument(7, result_buffer.value))
            return reject_interpolation("dsd_interpolation_arguments");
        const size_t dimensions[] = {block.frames, channels};
        if (api.write_buffer(queue, sample_buffer.value, 0, 0, input_bytes, interpolation_input.data(), 0, nullptr, nullptr) != kOk ||
            api.enqueue_kernel(queue, interpolation_kernel, 2, nullptr, dimensions, nullptr, 0, nullptr, nullptr) != kOk ||
            api.read_buffer(queue, result_buffer.value, 1, 0, output_bytes, interpolation_output.data(), 0, nullptr, nullptr) != kOk) {
            api.finish(queue);
            return reject_interpolation("dsd_interpolation_execution");
        }
        const size_t check_step = !interpolation_blocks ? 1 : 499;
        for (size_t ch = 0; ch < channels; ++ch) {
            for (size_t n = 0; n < block.frames; ++n) {
                const auto& value = interpolation_output[ch * block.frames + n];
                output[ch][n] = static_cast<double>(value[0]) + value[1];
                if (!std::isfinite(output[ch][n])) return reject_interpolation("dsd_interpolation_nonfinite");
            }
            for (size_t n = 0; n < block.frames; n += check_step) {
                const size_t b = block.base + (block.phase + n) / block.phases;
                const size_t p = (block.phase + n) % block.phases;
                const double* c = block.coefficients.data() + p * block.taps;
                double expected = 0;
                for (size_t tap = 0; tap < std::min(b + 1, block.taps); ++tap)
                    expected += block.history[ch][b - tap] * c[tap];
                const double error = std::abs(output[ch][n] - expected);
                interpolation_error = std::max(interpolation_error, error);
                if (error > 2e-12) return reject_interpolation("dsd_interpolation_numeric_guard");
            }
        }
        ++interpolation_blocks;
        interpolation_samples += block.frames * channels;
        interpolation_ms += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count();
        return true;
    }

    bool execute_cic(const dsd_cic::Block& block, std::vector<int16_t>& output) {
        const auto started = std::chrono::steady_clock::now();
        if (!block.count() || block.zero || block.count() > 1048576 || block.channels > 2)
            return reject("dsd_cic_block_shape");
        if (!cic_kernel) {
            Int status = 0;
            cic_kernel = api.create_kernel(program, "packed_dsd_cic", &status);
            if (!cic_kernel || status != kOk) return reject("dsd_cic_kernel_unavailable");
        }
        if (!cic_table.value) {
            std::array<int16_t, 540> lookup{};
            std::copy(dsd_cic::tables.values.begin(), dsd_cic::tables.values.end(), lookup.begin());
            std::copy(dsd_cic::tables.sums.begin(), dsd_cic::tables.sums.end(), lookup.begin() + 520);
            if (!reserve(cic_table, kReadOnly, sizeof(lookup)) ||
                api.write_buffer(queue, cic_table.value, 1, 0, sizeof(lookup), lookup.data(), 0, nullptr, nullptr) != kOk)
                return reject("dsd_cic_table_upload");
        }
        const size_t count = block.count() * block.channels;
        const size_t bytes = count * sizeof(int16_t);
        output.resize(count);
        if (!reserve(sample_buffer, kReadOnly, block.data.size()) || !reserve(result_buffer, kWriteOnly, bytes))
            return reject("dsd_cic_block_buffer");
        const UInt per_channel = static_cast<UInt>(block.count()), stride = static_cast<UInt>(block.stride);
        const UInt first = static_cast<UInt>(block.first()), prior = static_cast<UInt>(std::min<uint64_t>(block.consumed, 18));
        const auto argument = [&](UInt index, const auto& value) {
            return api.set_arg(cic_kernel, index, sizeof(value), &value) == kOk;
        };
        if (!argument(0, sample_buffer.value) || !argument(1, cic_table.value) || !argument(2, per_channel) ||
            !argument(3, stride) || !argument(4, first) || !argument(5, prior) || !argument(6, result_buffer.value))
            return reject("dsd_cic_kernel_args");
        const size_t dimensions[] = {block.count(), block.channels};
        if (api.write_buffer(queue, sample_buffer.value, 0, 0, block.data.size(), block.data.data(), 0, nullptr, nullptr) != kOk ||
            api.enqueue_kernel(queue, cic_kernel, 2, nullptr, dimensions, nullptr, 0, nullptr, nullptr) != kOk ||
            api.read_buffer(queue, result_buffer.value, 1, 0, bytes, output.data(), 0, nullptr, nullptr) != kOk) {
            api.finish(queue);
            return reject("dsd_cic_execution_failed");
        }
        fallback.clear();
        dispatch_ms += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count();
        return true;
    }

    bool execute(const fixed_fir::Block& block, std::vector<fixed_fir::Accumulator>& output) {
        const auto started = std::chrono::steady_clock::now();
        const size_t frames = block.bases.size();
        const size_t channels = block.history.size();
        if (block.down != 1 || block.up <= 0 || block.taps < 1 || !frames || !channels || channels > 8
            || block.phases_for_output.size() != frames || block.phases.size() != static_cast<size_t>(block.up))
            return reject("opencl_block_shape");
        const size_t history_size = block.history.front().size();
        if (!history_size || history_size >= static_cast<size_t>(std::numeric_limits<int32_t>::max())
            || frames > std::numeric_limits<size_t>::max() / channels)
            return reject("opencl_block_range");
        history.resize(channels * history_size);
        mapping.resize(frames);
        for (size_t c = 0; c < channels; ++c) {
            if (block.history[c].size() != history_size) return reject("opencl_history_shape");
            for (size_t i = 0; i < history_size; ++i) {
                const auto sample = block.history[c][i];
                if (sample < std::numeric_limits<int32_t>::min() || sample > std::numeric_limits<int32_t>::max())
                    return reject("opencl_input_outside_int32");
                history[c * history_size + i] = static_cast<int32_t>(sample);
            }
        }
        for (size_t i = 0; i < frames; ++i) {
            if (block.bases[i] < 0 || static_cast<size_t>(block.bases[i]) >= history_size
                || block.phases_for_output[i] < 0 || block.phases_for_output[i] >= block.up)
                return reject("opencl_mapping_range");
            mapping[i] = {block.bases[i], block.phases_for_output[i]};
        }
        if (!load_coefficients(block)) return false;
        const size_t count = frames * channels;
        returned.resize(count);
        const size_t samples_bytes = history.size() * sizeof(history[0]);
        const size_t map_bytes = mapping.size() * sizeof(mapping[0]);
        const size_t result_bytes = count * sizeof(returned[0]);
        if (!reserve(sample_buffer, kReadOnly, samples_bytes) || !reserve(map_buffer, kReadOnly, map_bytes)
            || !reserve(result_buffer, kWriteOnly, result_bytes)) return reject("opencl_block_buffer");
        const Int taps = block.taps;
        const Int speakers = static_cast<Int>(channels);
        const Int samples_per_channel = static_cast<Int>(history_size);
        const auto argument = [&](UInt index, const auto& value) {
            return api.set_arg(kernel, index, sizeof(value), &value) == kOk;
        };
        if (!argument(0, coefficients) || !argument(1, sample_buffer.value) || !argument(2, map_buffer.value)
            || !argument(3, taps) || !argument(4, speakers) || !argument(5, samples_per_channel)
            || !argument(6, result_buffer.value)) return reject("opencl_kernel_args");
        if (api.write_buffer(queue, sample_buffer.value, 0, 0, samples_bytes, history.data(), 0, nullptr, nullptr) != kOk
            || api.write_buffer(queue, map_buffer.value, 0, 0, map_bytes, mapping.data(), 0, nullptr, nullptr) != kOk
            || api.enqueue_kernel(queue, kernel, 1, nullptr, &count, nullptr, 0, nullptr, nullptr) != kOk
            || api.read_buffer(queue, result_buffer.value, 1, 0, result_bytes,
                               returned.data(), 0, nullptr, nullptr) != kOk) {
            // Writes are nonblocking. Drain before any fallback can reuse host storage.
            api.finish(queue);
            return reject("opencl_execution_failed");
        }
        output.resize(count);
        for (size_t i = 0; i < count; ++i) {
            const auto& words = returned[i];
            output[i] = {uint64_t{words[0]} | uint64_t{words[1]} << 32,
                         uint64_t{words[2]} | uint64_t{words[3]} << 32};
        }
        fallback.clear();
        dispatch_ms += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count();
        return true;
    }
};

Session::Session(std::unique_ptr<Impl> impl) : impl_(std::move(impl)) {}
Session::~Session() = default;

std::unique_ptr<Session> Session::open(bool dsd) {
    try {
        auto impl = std::make_unique<Impl>();
        if (impl->initialize(dsd)) return std::unique_ptr<Session>(new Session(std::move(impl)));
    } catch (...) {
        // An unavailable optional accelerator must leave the CPU path intact.
    }
    return {};
}

bool Session::dispatch(void* session, const fixed_fir::Block& block,
                       std::vector<fixed_fir::Accumulator>& result) {
    if (!session) return false;
    auto& impl = *static_cast<Session*>(session)->impl_;
    try {
        return impl.execute(block, result);
    } catch (...) {
        return impl.reject("opencl_host_allocation");
    }
}

bool Session::extract_dsd_cic(const dsd_cic::Block& block, std::vector<int16_t>& terms) {
    try { return impl_->execute_cic(block, terms); }
    catch (...) { return impl_->reject("dsd_cic_host_allocation"); }
}

bool Session::interpolate_dsd(const DsdInterpolationBlock& block, double* const* output) {
    try { return impl_->execute_interpolation(block, output); }
    catch (...) {
        impl_->interpolation_failed = true;
        impl_->interpolation_fallback = "dsd_interpolation_host_allocation";
        return false;
    }
}

uint64_t Session::dsd_interpolation_blocks() const { return impl_->interpolation_blocks; }
uint64_t Session::dsd_interpolation_samples() const { return impl_->interpolation_samples; }
double Session::dsd_interpolation_error() const { return impl_->interpolation_error; }
double Session::dsd_interpolation_ms() const { return impl_->interpolation_ms; }
const std::string& Session::dsd_interpolation_fallback() const { return impl_->interpolation_fallback; }

const std::string& Session::device_name() const { return impl_->device; }
const std::string& Session::device_version() const { return impl_->version; }
const std::string& Session::driver_version() const { return impl_->driver; }
const std::string& Session::fallback_reason() const { return impl_->fallback; }
double Session::session_init_ms() const { return impl_->init_ms; }
double Session::dispatch_wall_ms() const { return impl_->dispatch_ms; }

}
#else
namespace rlplayer::android::adreno_fir {
struct Session::Impl {};
Session::~Session() = default;
std::unique_ptr<Session> Session::open(bool) { return {}; }
bool Session::dispatch(void*, const fixed_fir::Block&, std::vector<fixed_fir::Accumulator>&) { return false; }
bool Session::extract_dsd_cic(const dsd_cic::Block&, std::vector<int16_t>&) { return false; }
bool Session::interpolate_dsd(const DsdInterpolationBlock&, double* const*) { return false; }
uint64_t Session::dsd_interpolation_blocks() const { return 0; }
uint64_t Session::dsd_interpolation_samples() const { return 0; }
double Session::dsd_interpolation_error() const { return 0; }
double Session::dsd_interpolation_ms() const { return 0; }
const std::string& Session::dsd_interpolation_fallback() const { return fallback_reason(); }
const std::string& Session::device_name() const { static const std::string empty; return empty; }
const std::string& Session::device_version() const { static const std::string empty; return empty; }
const std::string& Session::driver_version() const { static const std::string empty; return empty; }
const std::string& Session::fallback_reason() const { static const std::string reason("opencl_unavailable"); return reason; }
double Session::session_init_ms() const { return 0; }
double Session::dispatch_wall_ms() const { return 0; }
}
#endif
