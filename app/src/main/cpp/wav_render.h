// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cstdint>
#include <functional>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace rlplayer::android {
struct EqBand { double hz, db, q; unsigned type = 0; };
inline constexpr size_t kMaxEqBands = 20;
inline constexpr size_t kMaxCombinedEqBands = 2 * kMaxEqBands;

struct Effects {
    double volume_db = 0.0;
    double headroom_db = 0.0;
    std::string crossfeed = "off";
    std::vector<EqBand> eq;
    double phase_mix = -1.0;
    double atten_db=0, transition=0;
    unsigned output_bits = 0;
    unsigned valid_bits = 0;
    std::string shaper = "none";
    unsigned taps = 0;
    std::string pcm_backend = "cpu";
    std::string sdm_preset;
    bool combined_eq = false;
    unsigned stages = 0;
    double headphone_preamp_db = 0;
    double peq_preamp_db = 0;
    std::string sdm_modulator;
    std::string sdm_dither;
    double cross_hz = 700, cross_db = 12;
    double listen_db = 0;
    bool loudness = false, isp = false;
    int cleanup = 0; // 1 automatic, 2 manual
    double noise_floor = -101.1, strength = .5, max_reduction = 6;
    int ir_fd = -1; // borrowed only during this call
    double cutoff() const { return crossfeed == "custom" ? cross_hz : 700; }
    double level() const { return crossfeed == "custom" ? cross_db : crossfeed == "standard" ? 6 : 12; }
};

std::string inspect_headphone_ir(int fd);

struct RenderInterrupted : std::runtime_error {
    RenderInterrupted() : std::runtime_error("音频处理已取消") {}
};

using InitialFacts = std::function<void(const std::string&)>;

std::vector<const char*> preset_names();
std::vector<const char*> supported_preset_names();
std::vector<const char*> exact_preset_names();
std::vector<const char*> supported_preset_names_for_rate(uint32_t output_rate);
std::vector<const char*> exact_preset_names_for_rate(uint32_t output_rate);
std::vector<const char*> supported_preset_names_for_rates(uint32_t input_rate, uint32_t output_rate);
std::vector<const char*> exact_preset_names_for_rates(uint32_t input_rate, uint32_t output_rate);
std::vector<double> supported_phase_values(uint32_t input_rate, uint32_t output_rate, std::string_view preset);
std::vector<const char*> supported_pcm_shapers(unsigned effective_bits);
std::string measure_fir(unsigned in, unsigned out, std::string_view name, unsigned taps, unsigned stages, double mix, double atten, double transition);
std::string pcm_filter_info(uint32_t input_rate, uint32_t output_rate, unsigned channels,
                            unsigned input_bits, std::string_view preset, unsigned taps, unsigned stages = 0);
struct StreamPcmInput {
    uint32_t rate, channels, bits;
    uint64_t frames;
    std::function<void(uint64_t, size_t, std::vector<int32_t>&)> read;
    bool dsd = false;
};
StreamPcmInput streaming_dsd_pcm(int fd, const std::function<bool()>& cancelled);
struct DsdTranscodeMonitor;
std::string render_cue_pcm(int input_fd, int output_fd, uint64_t first, uint64_t end, unsigned expected_rate,
                           const std::function<bool()>& cancelled, const std::function<void(uint64_t)>& progress,
                           const StreamPcmInput* streamed = nullptr, bool downmix_for_dsd = false);
std::string render_wav(int input_fd, int output_fd, uint32_t output_rate,
                       std::string_view preset, bool audit_unverified = false,
                       const Effects& effects = {}, const std::function<bool()>& cancelled = {},
                       uint32_t monitor_rate = 0, const std::function<void(uint64_t)>& progress = {},
                       unsigned monitor_bits = 0, const InitialFacts& initial_facts = {},
                       uint64_t start_ms = 0, const StreamPcmInput* streamed = nullptr,
                       const DsdTranscodeMonitor* ring = nullptr,
                       uint64_t source_first = 0, uint64_t source_end = 0);
std::string render_dsd_monitor(int input_fd, int output_fd, unsigned multiple, uint32_t monitor_rate,
                              const Effects& effects, const std::function<bool()>& cancelled,
                              const std::function<void(uint64_t)>& progress,
                              const std::function<void(uint64_t)>& peak_progress = {},
                              const InitialFacts& initial_facts = {});
std::string render_dsd64(int input_fd, int output_fd, const std::function<bool()>& cancelled = {});
unsigned supported_dsd_export_mask(uint32_t input_rate, unsigned channels);
std::vector<const char*> supported_sdm_preset_names();
std::vector<const char*> supported_sdm_preset_names_for_level(unsigned multiple);
std::vector<const char*> supported_sdm_preset_names_for_source(uint32_t rate, unsigned multiple,
                                                              unsigned channels, unsigned stages);
std::vector<const char*> supported_sdm_modulator_names(unsigned multiple);
std::string sdm_filter_info(uint32_t rate, unsigned multiple, unsigned channels, unsigned bits,
                            std::string_view preset, unsigned stages = 0);
std::string render_dsd(int input_fd, int output_fd, unsigned multiple,
                       const std::function<bool()>& cancelled = {}, std::string_view sdm_preset = {},
                       const Effects& effects = {});
std::string probe_dsd(int input_fd);
std::string decode_dsd_pcm(int input_fd, int output_fd, const std::function<bool()>& cancelled = {},
                           bool family_base_rate = false);
void multilevel_export(int in, int out, unsigned bits, unsigned multiple, unsigned order, const std::function<bool()>& cancelled);
void prepare_clock_pcm(int in,int out,unsigned rate,bool canonical,const std::function<bool()>& cancelled);
void downmix_stereo_pcm(int input_fd, int output_fd, bool flac_layout, const std::function<bool()>& cancelled);
struct DsdTranscodeMonitor {
    uint32_t rate;
    unsigned bits;
    std::string backend;
    std::function<void(uint64_t)> progress;
    InitialFacts initial;
    uint64_t start_frame = 0;
    size_t ring_frames = 0;
    std::function<void(uint64_t)> before_write;
    std::string sdm_execution = "reference";
    std::function<bool()> prefer_cpu_interpolation;
    std::function<int(int, int, int64_t, int64_t)> cpu_work_hint;
};
std::string render_pcm_dsd_wire(int in, int out, unsigned multiple, const Effects& effects,
                                const DsdTranscodeMonitor& ring, const std::function<bool()>& cancelled,
                                const StreamPcmInput* streamed = nullptr, uint64_t first = 0, uint64_t end = 0);
std::string stream_dsd_wire(int in, int out, const DsdTranscodeMonitor& ring,
                            const std::function<bool()>& cancelled);
std::string transcode_dsd(int input_fd, int output_fd, unsigned multiple, const Effects& effects = {},
                          const std::function<bool()>& cancelled = {}, const DsdTranscodeMonitor* monitor = nullptr);
}
