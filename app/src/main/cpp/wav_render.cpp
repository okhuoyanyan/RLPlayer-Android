// SPDX-License-Identifier: GPL-3.0-or-later
#include "wav_render.h"
#include "dsp/dsd_rate_convert.h"
#include "android_adreno_fir.h"
#include "dsd_cic.h"
#include "engine/pipeline.h"
#include "analysis_input.h"
#include "vendor/rlplayer-3.6.12/dsp/oversample_peak.h"

#include <algorithm>
#include <array>
#include <bit>
#include <cerrno>
#include <cstring>
#include <limits>
#include <future>
#include <mutex>
#include <numeric>
#include <charconv>
#include "dsp/fft.h"
#include <stdexcept>
#include <sys/stat.h>

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <io.h>
#include <windows.h>
#else
#include <fcntl.h>
#include <unistd.h>
#endif

namespace rlplayer::android {
namespace {

constexpr size_t kChunkFrames = 4096;
constexpr uint64_t kMaxRiffBytes = uint64_t{UINT32_MAX} + 8;
constexpr uint64_t kMaxDesignBytes = uint64_t{64} << 20;
constexpr uint64_t kMaxHighPcmDesignBytes = uint64_t{192} << 20;
struct VerifiedPreset {
    std::string_view name;
    uint32_t supported;
    uint32_t exact;
};
struct RatePair { uint32_t input, output; };
constexpr RatePair kRates[] = {
    {44100, 88200}, {48000, 96000}, {44100, 176400}, {48000, 192000},
    {44100, 352800}, {48000, 384000},
    {88200, 176400}, {96000, 192000}, {88200, 352800}, {96000, 384000},
    {176400, 352800}, {192000, 384000},
    {44100, 705600}, {48000, 768000}, {44100, 1411200}, {48000, 1536000},
    {88200, 705600}, {96000, 768000}, {88200, 1411200}, {96000, 1536000},
    {176400, 705600}, {192000, 768000}, {176400, 1411200}, {192000, 1536000},
    {352800, 705600}, {384000, 768000}, {352800, 1411200}, {384000, 1536000},
    {705600, 1411200}, {768000, 1536000},
};
static_assert(std::size(kRates) <= 32);
constexpr VerifiedPreset kExportPresets[] = {
#include "verified_pcm_presets.inc"
};
struct PhaseChoice { uint32_t source, target; std::string_view name; double mix; };
constexpr PhaseChoice kAvailablePhases[] = {
#include "verified_phase_values.inc"
};
std::mutex render_mutex;

uint32_t rate_bit(uint32_t input, uint32_t output) {
    for (size_t i = 0; i < std::size(kRates); ++i) {
        const auto& pair = kRates[i];
        if (pair.output == output && pair.input == input) return uint32_t{1} << i;
    }
    return 0;
}

std::vector<const char*> matching_presets(uint32_t mask, uint32_t VerifiedPreset::*field) {
    std::vector<const char*> names;
    if (!mask) return names;
    for (const auto& preset : kExportPresets) {
        if ((preset.*field & mask) == mask) names.push_back(preset.name.data());
    }
    return names;
}

[[noreturn]] void file_error(const char* message) {
    const int code = errno;
    throw std::runtime_error(std::string(message) + " (errno " +
                             std::to_string(code) + ")");
}

struct FileInfo {
    uint64_t size;
    uint64_t volume;
    uint64_t inode;
};

FileInfo file_info(int fd) {
#ifdef _WIN32
    struct _stat64 stats{};
    if (_fstat64(fd, &stats) != 0) file_error("无法读取文件信息");
    if ((stats.st_mode & _S_IFMT) != _S_IFREG)
        throw std::runtime_error("文件必须支持随机访问");
    BY_HANDLE_FILE_INFORMATION identity{};
    if (!GetFileInformationByHandle(reinterpret_cast<HANDLE>(_get_osfhandle(fd)), &identity))
        throw std::runtime_error("无法确认输入和输出文件是否相同");
    return {static_cast<uint64_t>(stats.st_size), identity.dwVolumeSerialNumber,
            (uint64_t{identity.nFileIndexHigh} << 32) | identity.nFileIndexLow};
#else
    struct stat stats{};
    if (fstat(fd, &stats) != 0) file_error("无法读取文件信息");
    if (!S_ISREG(stats.st_mode))
        throw std::runtime_error("文件必须支持随机访问");
    return {static_cast<uint64_t>(stats.st_size), static_cast<uint64_t>(stats.st_dev),
            static_cast<uint64_t>(stats.st_ino)};
#endif
}

FileInfo check_render_files(int input_fd, int output_fd) {
    const auto input = file_info(input_fd);
    const auto output = file_info(output_fd);
    if (input_fd == output_fd || (input.volume == output.volume && input.inode == output.inode))
        throw std::runtime_error("请为导出选择一个与源文件不同的文件");
#ifndef _WIN32
    const int flags = fcntl(output_fd, F_GETFL);
    if (flags == -1) file_error("无法检查输出文件");
    if ((flags & O_ACCMODE) == O_RDONLY || (flags & O_APPEND))
        throw std::runtime_error("输出文件必须可随机写入");
#endif
    return input;
}

void read_at(int fd, uint64_t offset, uint8_t* target, size_t remaining) {
    while (remaining) {
#ifdef _WIN32
        if (_lseeki64(fd, static_cast<__int64>(offset), SEEK_SET) < 0)
            file_error("无法定位 WAV 输入");
        const int n = _read(fd, target, static_cast<unsigned>(remaining));
#else
        const auto n = pread(fd, target, remaining, static_cast<off_t>(offset));
#endif
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) file_error("读取 WAV 失败");
        if (n == 0) throw std::runtime_error("WAV 文件提前结束");
        remaining -= static_cast<size_t>(n);
        offset += static_cast<uint64_t>(n);
        target += n;
    }
}

void write_at(int fd, uint64_t offset, const uint8_t* source, size_t remaining) {
    while (remaining) {
#ifdef _WIN32
        if (_lseeki64(fd, static_cast<__int64>(offset), SEEK_SET) < 0)
            file_error("无法定位 WAV 输出");
        const int n = _write(fd, source, static_cast<unsigned>(remaining));
#else
        const auto n = pwrite(fd, source, remaining, static_cast<off_t>(offset));
#endif
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) file_error("写入 WAV 失败");
        remaining -= static_cast<size_t>(n);
        offset += static_cast<uint64_t>(n);
        source += n;
    }
}

void set_size(int fd, uint64_t size) {
#ifdef _WIN32
    const auto result = _chsize_s(fd, size);
    if (result != 0) {
        errno = result;
        file_error("无法设置 WAV 输出长度");
    }
#else
    int result;
    do {
        result = ftruncate(fd, static_cast<off_t>(size));
    } while (result < 0 && errno == EINTR);
    if (result < 0) file_error("无法设置 WAV 输出长度");
#endif
}

uint32_t read_le(const uint8_t* bytes, unsigned count) {
    uint32_t value = 0;
    for (unsigned i = 0; i < count; ++i)
        value |= static_cast<uint32_t>(bytes[i]) << (8 * i);
    return value;
}

void write_le(uint8_t* target, uint32_t value, unsigned count) {
    for (unsigned i = 0; i < count; ++i)
        target[i] = static_cast<uint8_t>(value >> (8 * i));
}

struct WavFormat {
    uint32_t rate = 0;
    unsigned channels = 0;
    unsigned bits = 0;
    unsigned valid_bits = 0;
    unsigned frame_bytes = 0;
    uint32_t channel_mask = 0;
    uint64_t data_offset = 0;
    uint64_t frames = 0;
    bool floating = false;
};

void parse_fmt(WavFormat& wav, const uint8_t* fmt, uint32_t size) {
    constexpr uint8_t pcm_guid[] = {
        1, 0, 0, 0, 0, 0, 0x10, 0, 0x80, 0, 0, 0xAA, 0, 0x38, 0x9B, 0x71
    };
    auto tag = read_le(fmt, 2);
    wav.channels = read_le(fmt + 2, 2);
    wav.rate = read_le(fmt + 4, 4);
    const auto byte_rate = read_le(fmt + 8, 4);
    wav.frame_bytes = read_le(fmt + 12, 2);
    wav.bits = read_le(fmt + 14, 2);
    wav.valid_bits = wav.bits;
    if (tag == 0xFFFE) {
        if (size < 40 || read_le(fmt + 16, 2) < 22 ||
            uint64_t{18} + read_le(fmt + 16, 2) > size ||
            std::memcmp(fmt + 25, pcm_guid + 1, sizeof(pcm_guid) - 1) != 0)
            throw std::runtime_error("WAV 扩展格式 GUID 或长度无效");
        tag = fmt[24];
        wav.valid_bits = read_le(fmt + 18, 2);
        wav.channel_mask = read_le(fmt + 20, 4);
    }
    wav.floating = tag == 3;
    if (wav.floating ? (wav.bits != 32 && wav.bits != 64) || wav.valid_bits != wav.bits :
                       tag != 1 || (wav.bits != 16 && wav.bits != 24 && wav.bits != 32))
        throw std::runtime_error("WAV 支持 16／24／32 位整数和 IEEE 32／64 位浮点");
    if (!wav.valid_bits || wav.valid_bits > wav.bits || !wav.rate || wav.rate > 4000000 ||
        !wav.channels || wav.channels > 8 || wav.frame_bytes != wav.channels * (wav.bits / 8) ||
        uint64_t{wav.frame_bytes} * wav.rate != byte_rate) {
        throw std::runtime_error("WAV 声道数、采样率、位深或帧长度不合法");
    }
}

WavFormat inspect_wav(int fd, uint64_t file_size) {
    if (file_size < 44 || file_size > kMaxRiffBytes)
        throw std::runtime_error("WAV 文件大小超出 RIFF 允许的范围");
    std::array<uint8_t, 40> bytes{};
    read_at(fd, 0, bytes.data(), 12);
    if (std::memcmp(bytes.data(), "RIFF", 4) || std::memcmp(bytes.data() + 8, "WAVE", 4))
        throw std::runtime_error("无法识别文件，请选择 RIFF/WAVE 格式的 PCM WAV");
    const uint64_t riff_end = uint64_t{read_le(bytes.data() + 4, 4)} + 8;
    if (riff_end > file_size || riff_end < 44)
        throw std::runtime_error("WAV 文件内容不完整");

    WavFormat wav;
    uint64_t data_bytes = 0;
    uint64_t offset = 12;
    size_t chunks = 0;
    while (offset + 8 <= riff_end) {
        if (++chunks > 65536) throw std::runtime_error("WAV 数据块过多");
        read_at(fd, offset, bytes.data(), 8);
        const uint32_t size = read_le(bytes.data() + 4, 4);
        const uint64_t body = offset + 8;
        const uint64_t next = body + size + (size & 1u);
        // Some WAV writers omit the final odd pad. Require it for interior chunks.
        if (body + size > riff_end || next > riff_end + 1)
            throw std::runtime_error("WAV 数据块不完整");
        if (std::memcmp(bytes.data(), "fmt ", 4) == 0) {
            if (size < 16 || wav.frame_bytes)
                throw std::runtime_error("WAV 格式块异常");
            read_at(fd, body, bytes.data(), std::min<size_t>(size, bytes.size()));
            parse_fmt(wav, bytes.data(), size);
        } else if (std::memcmp(bytes.data(), "data", 4) == 0) {
            if (wav.data_offset) throw std::runtime_error("WAV 包含多个音频数据块");
            wav.data_offset = body;
            data_bytes = size;
        }
        offset = next;
    }
    if (offset < riff_end || !wav.frame_bytes || !wav.data_offset ||
        !data_bytes || data_bytes % wav.frame_bytes)
        throw std::runtime_error("WAV 缺少完整的 PCM 音频帧");
    wav.frames = data_bytes / wav.frame_bytes;
    return wav;
}

void check_cancelled(const std::function<bool()>& cancelled) {
    if (cancelled && cancelled()) throw RenderInterrupted();
}

void copy_wav(int input_fd, int output_fd, uint64_t input_size,
              const std::function<bool()>& cancelled) {
    std::vector<uint8_t> buffer(64 * 1024);
    for (uint64_t offset = 0; offset < input_size;) {
        check_cancelled(cancelled);
        const auto count = static_cast<size_t>(std::min<uint64_t>(buffer.size(), input_size - offset));
        read_at(input_fd, offset, buffer.data(), count);
        write_at(output_fd, offset, buffer.data(), count);
        offset += count;
    }
    set_size(output_fd, input_size);
}

void read_pcm(int input_fd, const WavFormat& wav, uint64_t frame, size_t count,
              std::vector<uint8_t>& bytes, rta::audio::AudioBuffer& input) {
    const auto width = wav.bits / 8;
    if (bytes.size() < count * wav.frame_bytes) bytes.resize(count * wav.frame_bytes);
    read_at(input_fd, wav.data_offset + frame * wav.frame_bytes,
            bytes.data(), count * wav.frame_bytes);
    input.isFloat = wav.floating;
    if (wav.floating) {
        input.float64.resize(count * wav.channels);
        for (size_t i = 0; i < input.float64.size(); ++i) {
            const auto* word = bytes.data() + i * width;
            const uint64_t low = read_le(word, 4);
            const double value = width == 4 ? static_cast<double>(std::bit_cast<float>(static_cast<uint32_t>(low)))
                : std::bit_cast<double>(low | (uint64_t{read_le(word + 4, 4)} << 32));
            if (!rta::audio::audio_finite(value)) throw std::runtime_error("WAV 浮点样本含 NaN 或无穷值");
            input.float64[i] = value;
        }
        return;
    }
    input.raw.resize(count * wav.channels);
    for (size_t i = 0; i < input.raw.size(); ++i) {
        uint32_t sample = read_le(bytes.data() + i * width, width);
        if (width < 4 && (sample & (1u << (wav.bits - 1))))
            sample |= UINT32_MAX << wav.bits;
        input.raw[i] = std::bit_cast<int32_t>(sample);
    }
}

bool known_stereo_mix(unsigned channels, uint32_t mask) {
    return (channels == 6 && (mask == 0x3fu || mask == 0x60fu)) || (channels == 8 && mask == 0x63fu);
}

uint32_t flac_surround_mask(unsigned channels) { return channels == 6 ? 0x3fu : channels == 8 ? 0x63fu : 0u; }

void mix_stereo(const rta::audio::AudioBuffer& source, rta::audio::AudioBuffer& result, size_t frames) {
    constexpr double surround = 0.7071067811865475244;
    // Center and the respective surround contribute at -3 dB. LFE is excluded;
    // linked normalization keeps even coincident full-scale signals in range.
    const double gain = 1.0 / (1.0 + surround * (source.channels == 6 ? 2 : 3));
    result.raw.resize(frames * 2);
    for (size_t frame = 0; frame < frames; ++frame) {
        const double center = source.sample(frame, 2);
        for (unsigned side = 0; side < 2; ++side) {
            double sample = source.sample(frame, side) + surround * (center + source.sample(frame, 4 + side));
            if (source.channels == 8) sample += surround * source.sample(frame, 6 + side);
            result.setSample(frame, side, sample * gain);
        }
    }
}

class WavWriter {
public:
    WavWriter(int fd, const WavFormat& wav, uint32_t rate,
              const std::function<void(uint64_t)>& progress = {},
              const DsdTranscodeMonitor* ring = nullptr, bool raw_wire = false)
        : fd_(fd), wav_(wav), rate_(rate), progress_(progress), ring_(ring) {
        if (progress_ && !raw_wire) write_header(0);
        if (ring_) {
            set_size(fd_, 44);
            data_bytes_ = ring_->start_frame * wav_.frame_bytes;
        }
    }

    void append(const rta::audio::AudioBuffer& buffer, size_t frames) {
        const size_t skip = std::min(drop_, frames);
        drop_ -= skip;
        const size_t count = frames - skip;
        if (!count) return;
        const size_t length = count * wav_.frame_bytes;
        if (!ring_ && data_bytes_ + length > UINT32_MAX - 37u)
            throw std::runtime_error("升频结果超过 WAV 的 4 GiB 容量");
        bytes_.resize(length);
        const size_t sample_count = count * wav_.channels;
        const auto width = wav_.bits / 8;
        if (buffer.bits > static_cast<int>(wav_.bits))
            throw std::logic_error("PCM 数据位深超过 WAV 写入容器");
        const unsigned shift = wav_.bits - static_cast<unsigned>(buffer.bits);
        const int32_t* source = buffer.raw.data() + skip * wav_.channels;
        for (size_t i = 0; i < sample_count; ++i)
            write_le(bytes_.data() + i * width, static_cast<uint32_t>(source[i]) << shift, width);
        append_bytes(bytes_.data(), length);
    }

    void append_bytes(const uint8_t* bytes, size_t length) {
        if (!ring_) {
            write_at(fd_, 44 + data_bytes_, bytes, length);
            data_bytes_ += length;
            if (progress_) progress_(this->frames());
            return;
        }
        const size_t capacity = ring_->ring_frames * wav_.frame_bytes;
        for (size_t position = 0; position < length;) {
            const size_t index = data_bytes_ % capacity;
            const size_t size = std::min(length - position, capacity - index);
            ring_->before_write((data_bytes_ + size) / wav_.frame_bytes);
            write_at(fd_, 44 + index, bytes + position, size);
            position += size;
            data_bytes_ += size;
            if (progress_) progress_(this->frames());
        }
    }

    void finish() {
        if (drop_ != 0) throw std::runtime_error("WAV 升频结果的尾部不完整");
        if (ring_) return;
        const uint32_t padding = data_bytes_ & 1u;
        const uint8_t zero = 0;
        if (padding) write_at(fd_, 44 + data_bytes_, &zero, padding);
        write_header(padding);
        set_size(fd_, 44 + data_bytes_ + padding);
    }

    void drop_head(size_t frames) { drop_ = frames; }
    size_t pending_head() const { return drop_; }
    uint64_t frames() const { return data_bytes_ / wav_.frame_bytes; }

private:
    void write_header(uint32_t padding) {
        std::array<uint8_t, 44> header{};
        std::memcpy(header.data(), "RIFF", 4);
        write_le(header.data() + 4, static_cast<uint32_t>(36 + data_bytes_ + padding), 4);
        std::memcpy(header.data() + 8, "WAVEfmt ", 8);
        write_le(header.data() + 16, 16, 4);
        write_le(header.data() + 20, 1, 2);
        write_le(header.data() + 22, wav_.channels, 2);
        write_le(header.data() + 24, rate_, 4);
        write_le(header.data() + 28, wav_.frame_bytes * rate_, 4);
        write_le(header.data() + 32, wav_.frame_bytes, 2);
        write_le(header.data() + 34, wav_.bits, 2);
        std::memcpy(header.data() + 36, "data", 4);
        write_le(header.data() + 40, static_cast<uint32_t>(data_bytes_), 4);
        write_at(fd_, 0, header.data(), header.size());
    }
    int fd_;
    const WavFormat& wav_;
    uint32_t rate_;
    uint64_t data_bytes_ = 0;
    size_t drop_ = 0;
    std::vector<uint8_t> bytes_;
    std::function<void(uint64_t)> progress_;
    const DsdTranscodeMonitor* ring_;
};

// The ZiSan and DC-Elite raw alternates use temporally MSB-first
// words: left 32 bits followed by right 32 bits. Keep partial words across blocks.
class DsdWirePacker {
public:
    template<class Planes>
    void append(const Planes& packed, size_t bits, std::vector<uint8_t>& out) {
        out.resize((bits + pending_) / 32 * 8);
        size_t written = 0;
        for (size_t position = 0; position < bits;) {
            if (!pending_ && !(position & 7u) && bits - position >= 32) {
                const size_t at = position / 8;
                std::memcpy(out.data() + written, packed[0].data() + at, 4);
                std::memcpy(out.data() + written + 4, packed[1].data() + at, 4);
                written += 8;
                position += 32;
                continue;
            }
            const unsigned offset = position & 7u;
            const unsigned count = std::min<size_t>({8u - offset, 32u - pending_, bits - position});
            const unsigned mask = (1u << count) - 1;
            for (unsigned ch = 0; ch < 2; ++ch) {
                const unsigned fragment = (packed[ch][position / 8] >> (8u - offset - count)) & mask;
                words_[ch] = (words_[ch] << count) | fragment;
            }
            pending_ += count;
            position += count;
            if (pending_ == 32) {
                emit(out.data() + written);
                written += 8;
            }
        }
    }

    void finish(std::vector<uint8_t>& out) {
        out.resize(pending_ ? 8 : 0);
        if (!pending_) return;
        const unsigned unused = 32 - pending_;
        const auto mask = (uint32_t{1} << unused) - 1;
        for (auto& word : words_) word = (word << unused) | (0x69696969u & mask);
        emit(out.data());
    }

private:
    void emit(uint8_t* out) {
        for (auto word : words_)
            for (int shift = 24; shift >= 0; shift -= 8) *out++ = static_cast<uint8_t>(word >> shift);
        pending_ = 0;
    }
    std::array<uint32_t, 2> words_{};
    unsigned pending_ = 0;
};

// Listen to the real rendered PCM through a separate linear-phase anti-alias FIR.
// Only monitor-rate samples reach the descriptor.
class MonitorPcm {
public:
    MonitorPcm(WavWriter& writer, const WavFormat& output, uint32_t high_rate, uint64_t trim = 0)
        : writer_(writer), output_(output), divisor_(high_rate / output.rate),
          filter_(request(output, high_rate)), trim_(trim), first_frame_(writer.frames()) {
        writer_.drop_head(static_cast<size_t>(std::llround(filter_.latencyInputSamples() / divisor_)) + trim_);
    }

    using Output = std::function<void(const std::array<std::vector<double>, 2>&, size_t)>;
    void set_output(Output output) { sample_output_ = std::move(output); }

    void append(const rta::audio::AudioBuffer& high, size_t frames,
                const std::vector<std::vector<double>>* floating = nullptr) {
        const size_t skip = std::min(skip_, frames);
        skip_ -= skip;
        frames -= skip;
        if (!frames) return;
        high_frames_ += frames;
        for (unsigned ch = 0; ch < output_.channels; ++ch) {
            input_[ch].resize(frames);
            for (size_t n = 0; n < frames; ++n) input_[ch][n] = floating ? (*floating)[ch][n + skip] : high.sample(n + skip, ch);
        }
        run(frames, UINT64_MAX);
    }

    void drop_head(size_t count) { skip_ = count; }

    void finish() {
        if (skip_) throw std::runtime_error("监听高倍率流未完整解出");
        const uint64_t full = (high_frames_ + divisor_ - 1) / divisor_;
        if (full < trim_) throw std::runtime_error("监听 PCM 裁剪超出生成范围");
        const uint64_t wanted = first_frame_ + full - trim_;
        const auto zeros = static_cast<size_t>(std::ceil(filter_.latencyInputSamples())) + divisor_;
        for (unsigned ch = 0; ch < output_.channels; ++ch) input_[ch].assign(zeros, 0.0);
        if (writer_.frames() < wanted) run(zeros, wanted);
        if (writer_.frames() != wanted) throw std::runtime_error("监听 FIR 尾部不完整");
    }

    uint64_t frames() const { return high_frames_; }

private:
    static rta::dsp::ResamplerConfig request(const WavFormat& output, uint32_t high_rate) {
        const unsigned ratio = high_rate / output.rate;
        rta::dsp::ResamplerConfig cfg;
        cfg.inRate = high_rate;
        cfg.outRate = output.rate;
        cfg.channels = static_cast<int>(output.channels);
        cfg.attenDb = 110;
        cfg.transition = .18;
        // Length is chosen at the input clock for a transition ending at the
        // listener's Nyquist. An odd prototype gives a defined linear delay.
        cfg.minTapsPerInput = rta::dsp::kaiser_taps_for(cfg.attenDb, .09 / ratio) | 1;
        return cfg;
    }

    void run(size_t count, uint64_t limit) {
        const auto cap = filter_.maxOutFrames(count);
        for (unsigned ch = 0; ch < output_.channels; ++ch) filtered_[ch].resize(cap);
        const double* in[] = {input_[0].data(), input_[1].data()};
        double* out[] = {filtered_[0].data(), filtered_[1].data()};
        const auto produced = filter_.process(in, count, out);
        const auto frames = limit == UINT64_MAX ? produced : static_cast<size_t>(std::min<uint64_t>(
            produced, limit - writer_.frames() + writer_.pending_head()));
        if (sample_output_) {
            sample_output_(filtered_, frames);
            return;
        }
        rta::audio::AudioBuffer block{output_.rate, static_cast<int>(output_.channels),
                                     static_cast<int>(output_.bits), false, {}};
        block.raw.resize(frames * output_.channels);
        const double* planes[] = {out[0], out[1]};
        rta::dsp::pack_pcm_planes(planes, block.channels, frames, block.bits, block.raw.data());
        writer_.append(block, frames);
    }

    WavWriter& writer_;
    const WavFormat& output_;
    unsigned divisor_;
    rta::dsp::PolyphaseResampler filter_;
    std::array<std::vector<double>, 2> input_, filtered_;
    size_t skip_ = 0;
    uint64_t high_frames_ = 0;
    const uint64_t trim_;
    const uint64_t first_frame_;
    Output sample_output_;
};

constexpr rta::dsp::Shaper kPcmShapers[] = {
    rta::dsp::Shaper::TPDF, rta::dsp::Shaper::RPDF, rta::dsp::Shaper::Gauss1,
    rta::dsp::Shaper::NS1, rta::dsp::Shaper::NS4, rta::dsp::Shaper::NS5,
    rta::dsp::Shaper::NS9, rta::dsp::Shaper::LNS15, rta::dsp::Shaper::Shaped,
};

rta::dsp::Shaper parse_pcm_shaper(std::string_view name, unsigned bits) {
    using namespace rta::dsp;
    if (name == "none" || name == "auto") return Shaper::None;
    for (auto mode : kPcmShapers) {
        if (name != shaper_name(mode)) continue;
        if (!pcm_shaper_precision_supported(mode, static_cast<int>(bits)))
            throw std::invalid_argument("NS9 和 LNS15 需要至少 16 位有效精度");
        return mode;
    }
    throw std::invalid_argument("未知的 PCM 抖动模式");
}

bool is_dither(rta::dsp::Shaper mode) {
    using rta::dsp::Shaper;
    return mode == Shaper::RPDF || mode == Shaper::TPDF || mode == Shaper::Gauss1 || mode == Shaper::Shaped;
}

struct PcmQuantization {
    rta::dsp::Shaper mode, additive_dither;
};

PcmQuantization pcm_quantization(std::string_view name, unsigned bits, uint32_t rate) {
    using rta::dsp::Shaper;
    const auto split = name.find('+');
    if (split == name.npos) return {parse_pcm_shaper(name, bits), Shaper::None};
    const auto dither_token = name.substr(0, split);
    const auto shaping_token = name.substr(split + 1);
    const auto automatic = dither_token == "auto" ? rta::dsp::auto_pcm_shaper(static_cast<int>(bits), rate) : Shaper::None;
    // An explicit shaping choice takes precedence over the PC auto policy's
    // shaping branch. Only its additive dither recommendation is used here.
    const auto dither = dither_token == "auto" ? (is_dither(automatic) ? automatic : Shaper::None)
                                                : parse_pcm_shaper(dither_token, bits);
    const auto shaping = parse_pcm_shaper(shaping_token, bits);
    if ((dither != Shaper::None && !is_dither(dither)) || is_dither(shaping) || shaping_token == "auto")
        throw std::invalid_argument("独立抖动和噪声整形模式不能互换");
    return shaping == Shaper::None ? PcmQuantization{dither, Shaper::None} :
                                    PcmQuantization{shaping, dither};
}

constexpr unsigned kMinimumTaps = 1024, kMaximumTaps = 4194304;

void validate_taps(unsigned taps) {
    if (taps && (taps < kMinimumTaps || taps > kMaximumTaps))
        throw std::invalid_argument("抽头预算须为 1024 到 4194304，或用 0 走预设自动设计");
}

struct PcmFilterFacts {
    rta::dsp::ResamplerPlan plan;
    unsigned configured_taps = 0;
    bool tap_change = false;
};

struct FirEnd { double latency = 0; double tail = 0; };

FirEnd planned_end(const rta::dsp::ResamplerPlan& plan, uint32_t output_rate) {
    double full = 0;
    FirEnd result;
    for (size_t i = 0; i < plan.stageCount; ++i) {
        const auto& stage = plan.stages[i];
        const double support = (static_cast<double>(stage.coefficientCount) - 1.0) /
                               stage.L * output_rate / stage.config.inRate;
        full += support;
        if (stage.config.phase == rta::dsp::PhaseKind::Linear) result.latency += support / 2;
    }
    result.tail = std::max(0.0, full - result.latency);
    return result;
}

PcmFilterFacts configure_filter(rta::engine::PipelineConfig& config,
                               const rta::dsp::FilterPreset& filter,
                               uint32_t source, uint32_t target, unsigned channels,
                               unsigned taps, unsigned stages = 0) {
    rta::engine::apply_filter_preset(config, filter);
    rta::dsp::ResamplerConfig request;
    request.inRate = source;
    request.outRate = target;
    request.channels = static_cast<int>(channels);
    request.autoTaps = true;
    request.allowAutomaticCascade = true;
    request.designPhaseMix = config.designPhaseMix;
    rta::dsp::apply_preset(request, filter);
    if (stages) config.twoStage = request.twoStage = stages == 2;
    const auto nominal = rta::dsp::plan_resampler(request);
    if (taps) config.taps = request.totalTaps = static_cast<int>(taps);
    const auto plan = taps ? rta::dsp::plan_resampler(request) : nominal;
    if (stages && plan.stageCount != stages)
        throw std::invalid_argument("此采样率组合无法采用所选的升频级数");
    const auto memory_budget = target > 384000 ? kMaxHighPcmDesignBytes : kMaxDesignBytes;
    if (plan.designPeakBytes > memory_budget)
        throw std::runtime_error("滤波器系数设计超过 Android 内存预算");
    bool changed = plan.stageCount != nominal.stageCount;
    for (size_t i = 0; i < plan.stageCount && i < nominal.stageCount; ++i)
        changed |= plan.stages[i].T != nominal.stages[i].T;
    return {plan, static_cast<unsigned>(config.taps), changed};
}

std::string filter_fields(const PcmFilterFacts& facts, unsigned requested,
                          bool planned_only, bool first_fixed,
                          const rta::dsp::PolyphaseResampler* prepared = nullptr) {
    const auto& plan = facts.plan;
    if (prepared && (prepared->coefficient_count() != plan.coefficientCount ||
                     prepared->two_stage() != (plan.stageCount == 2)))
        throw std::logic_error("实际 FIR 系数数目与计划不符");
    std::string stages;
    for (size_t i = 0; i < plan.stageCount; ++i) {
        const auto& stage = plan.stages[i];
        const auto* actual = prepared && prepared->two_stage()
            ? (i == 0 ? prepared->first_stage() : prepared->second_stage()) : prepared;
        const auto taps = actual ? actual->tapsPerPhase() : stage.T;
        const auto coeffs = actual ? actual->coefficient_count() : stage.coefficientCount;
        const bool fixed = actual ? actual->config().useFixed : (i == 0 && first_fixed);
        if (actual && (taps != stage.T || coeffs != stage.coefficientCount ||
                       actual->upFactor() != stage.L || actual->downFactor() != stage.M))
            throw std::logic_error("实际分级 FIR 与计划不符");
        if (i) stages += ',';
        stages += "{\"inputRate\":" + std::to_string(stage.config.inRate) +
                  ",\"outputRate\":" + std::to_string(stage.config.outRate) +
                  ",\"upFactor\":" + std::to_string(stage.L) +
                  ",\"downFactor\":" + std::to_string(stage.M) +
                  ",\"tapsPerPhase\":" + std::to_string(taps) +
                  ",\"coefficientCount\":" + std::to_string(coeffs) +
                  ",\"usesFixed\":" + (fixed ? "true}" : "false}");
    }
    return "\"tapsMode\":\"" + std::string(requested ? "pcBudget" : "auto") +
           "\",\"requestedTaps\":" + std::to_string(requested) +
           ",\"configuredTaps\":" + std::to_string(facts.configured_taps) +
           ",\"tapsChangedPlan\":" + (facts.tap_change ? "true" : "false") +
           ",\"plannedOnly\":" + (planned_only ? "true" : "false") +
           ",\"coefficientCount\":" + std::to_string(plan.coefficientCount) +
           ",\"resamplerStages\":" + std::to_string(plan.stageCount) +
           ",\"designPeakBytes\":" + std::to_string(plan.designPeakBytes) +
           ",\"stages\":[" + stages + "]";
}

std::string quote_json(std::string_view value) {
    std::string result = "\"";
    for (unsigned char ch : value) {
        if (ch == '"' || ch == '\\') result += '\\';
        if (ch >= 0x20) result += static_cast<char>(ch);
    }
    result += '"';
    return result;
}

constexpr bool verified_adreno_driver(std::string_view version) {
    return version == "OpenCL 3.0 QUALCOMM build: commit unknown Compiler E031.41.03.47";
}

static_assert(verified_adreno_driver("OpenCL 3.0 QUALCOMM build: commit unknown Compiler E031.41.03.47"));
static_assert(!verified_adreno_driver("E031.41.03.47"));
static_assert(!verified_adreno_driver("OpenCL 3.0 QUALCOMM build: commit unknown Compiler E031.41.03.48"));

bool verified_adreno_740(const adreno_fir::Session& session) {
    const auto is_model = [](std::string_view description) {
        constexpr std::string_view labels[] = {"Adreno(TM) 740", "Adreno (TM) 740", "Adreno 740"};
        for (auto label : labels) {
            const auto pos = description.find(label);
            if (pos == std::string_view::npos) continue;
            const auto end = pos + label.size();
            if (end == description.size() || description[end] == ' ' || description[end] == ')') return true;
        }
        return false;
    };
    return is_model(session.device_name()) || is_model(session.device_version());
}

constexpr bool verified_dsd_auto_monitor(unsigned source_rate, unsigned multiple, unsigned channels,
                                         unsigned rate, unsigned bits, bool ring) {
    return source_rate == 2822400 && multiple == 1024 && channels == 2 && rate == 176400 && bits == 24 && ring;
}
static_assert(verified_dsd_auto_monitor(2822400, 1024, 2, 176400, 24, true));
static_assert(!verified_dsd_auto_monitor(2822400, 1024, 2, 176400, 24, false));
static_assert(!verified_dsd_auto_monitor(2822400, 512, 2, 176400, 24, true));
static_assert(!verified_dsd_auto_monitor(2822400, 1024, 2, 176400, 32, true));
static_assert(!verified_dsd_auto_monitor(3072000, 1024, 2, 192000, 24, true));

std::string backend_fields(std::string_view requested, const adreno_fir::Session* session,
                           const fixed_fir::Usage& usage, unsigned stage_mask,
                           std::string_view fallback) {
    return "\"requestedBackend\":" + quote_json(requested) +
           ",\"usedGpu\":" + (usage.completed_blocks && stage_mask ? "true" : "false") +
           ",\"gpuStageMask\":" + std::to_string(stage_mask) +
           ",\"gpuDispatchBlocks\":" + std::to_string(usage.completed_blocks) +
           ",\"gpuAttemptedBlocks\":" + std::to_string(usage.attempted_blocks) +
           ",\"gpuComputedSamples\":" + std::to_string(usage.completed_samples) +
           ",\"gpuDevice\":" + quote_json(session ? session->device_name() : "") +
           ",\"gpuDeviceVersion\":" + quote_json(session ? session->device_version() : "") +
           ",\"gpuDriver\":" + quote_json(session ? session->driver_version() : "") +
           ",\"gpuSessionInitMs\":" + std::to_string(session ? session->session_init_ms() : 0.0) +
           ",\"gpuDispatchWallMs\":" + std::to_string(session ? session->dispatch_wall_ms() : 0.0) +
           ",\"gpuFallbackReason\":" + quote_json(fallback);
}

struct SourcePeak {
    uint64_t frames = 0, overs = 0;
    double peak = 0, trim = 0;
};

// Retain seven neighbouring samples across decoder blocks. Repeat endpoints
// only at the real scan boundaries, never at the internal chunk boundaries.
SourcePeak scan_peak(int fd, const WavFormat& wav, const StreamPcmInput* stream,
                     uint64_t first, bool preview, const std::function<bool()>& cancelled) {
    SourcePeak p;
    p.frames = preview ? std::min<uint64_t>(wav.frames, 10ULL * wav.rate) : wav.frames;
    const auto& kernel = rta::dsp::isp_kernel();
    rta::audio::AudioBuffer samples;
    samples.channels = wav.channels;
    samples.bits = wav.bits;
    samples.rate = wav.rate;
    std::vector<uint8_t> bytes;
    std::vector<std::array<double, 8>> windows(wav.channels);
    for (uint64_t pos = 0; pos < p.frames;) {
        check_cancelled(cancelled);
        const size_t count = std::min<uint64_t>(kChunkFrames, p.frames - pos);
        if (stream) stream->read(first + pos, count, samples.raw);
        else read_pcm(fd, wav, first + pos, count, bytes, samples);
        const size_t finish = pos + count == p.frames ? count + 4 : count;
        for (unsigned ch = 0; ch < wav.channels; ++ch) {
            auto& w = windows[ch];
            if (!pos) w.fill(samples.sample(0, ch));
            for (size_t i = 0; i < finish; ++i) {
                std::move(w.begin() + 1, w.end(), w.begin());
                w[7] = samples.sample(std::min(i, count - 1), ch);
                if (pos + i < 4) continue;
                for (const auto& phase : kernel) {
                    double y = 0;
                    for (int t = 0; t < 8; ++t) y += w[t] * phase[t];
                    p.peak = std::max(p.peak, std::abs(y));
                    if (std::abs(y) > 1) ++p.overs;
                }
            }
        }
        pos += count;
    }
    if (p.peak > 1) p.trim = -std::min(3., .1 + std::ceil(200 * std::log10(p.peak)) / 10.);
    return p;
}

struct HeadphoneIr {
    WavFormat wav;
    std::vector<std::vector<double>> taps;
    double trim = 0;
};

HeadphoneIr read_ir(int fd) {
    auto w = inspect_wav(fd, file_info(fd).size);
    if (w.channels > 2 || !w.frames || w.frames > 65536)
        throw std::invalid_argument("耳机响应只接受单声道或双声道 WAV，长度最多 65536 个采样点");
    rta::audio::AudioBuffer samples;
    samples.channels = w.channels;
    samples.bits = w.bits;
    samples.rate = w.rate;
    std::vector<uint8_t> bytes;
    read_pcm(fd, w, 0, w.frames, bytes, samples);
    HeadphoneIr ir{w, std::vector<std::vector<double>>(w.channels)};
    double bound = 1;
    for (unsigned ch = 0; ch < w.channels; ++ch) {
        double sum = 0;
        for (size_t i = 0; i < w.frames; ++i) {
            const double v = samples.sample(i, ch);
            ir.taps[ch].push_back(v);
            sum += std::abs(v);
        }
        if (!(sum > 0 && sum <= 1000)) throw std::invalid_argument("耳机响应的声道静音或增益异常");
        bound = std::max(bound, sum);
    }
    ir.trim = -20 * std::log10(bound);
    return ir;
}

size_t validate_effects(const Effects& effects, const WavFormat& wav) {
    validate_taps(effects.taps);
    if (effects.stages > 2) throw std::invalid_argument("升频级数须为自动、一级或两级");
    if (effects.pcm_backend != "cpu" && effects.pcm_backend != "auto" && effects.pcm_backend != "adreno")
        throw std::invalid_argument("未知的 PCM 运算后端");
    const auto in_range = [](double value, double low, double high) {
        return std::isfinite(value) && value >= low && value <= high;
    };
    if (!in_range(effects.volume_db, -60, 0) || !in_range(effects.headroom_db, 0, 24))
        throw std::invalid_argument("音量范围为 -60 到 0 dB，防削波余量范围为 0 到 24 dB");
    if (!in_range(effects.headphone_preamp_db, -60, 24))
        throw std::invalid_argument("耳机校正前级范围为 -60 到 24 dB");
    if (!in_range(effects.peq_preamp_db, 0, 24))
        throw std::invalid_argument("参数均衡前级提升范围为 0 到 24 dB");
    if (effects.crossfeed != "off" && effects.crossfeed != "light" && effects.crossfeed != "standard" && effects.crossfeed != "custom")
        throw std::invalid_argument("未知的耳机交叉馈送预设");
    if (!in_range(effects.cutoff(), 300, 1200) || !in_range(effects.level(), 3, 15))
        throw std::invalid_argument("交叉馈送频率须为 300–1200 Hz，衰减须为 3–15 dB");
    if (!in_range(effects.listen_db, -60, 0) || effects.cleanup < 0 || effects.cleanup > 2 ||
        !in_range(effects.noise_floor, -144, -40) || !in_range(effects.strength, .01, 1) ||
        !in_range(effects.max_reduction, .1, 12))
        throw std::invalid_argument("降噪或等响度参数超出范围");
    if (effects.crossfeed != "off" && (wav.channels != 2 || wav.rate < 8000))
        throw std::invalid_argument("耳机交叉馈送需要采样率至少 8 kHz 的双声道源文件");
    if (effects.phase_mix != -1.0 && !in_range(effects.phase_mix, 0, 1))
        throw std::invalid_argument("混合相位参数须在 0 到 1 之间");
    if (effects.eq.size() > (effects.combined_eq ? kMaxCombinedEqBands : kMaxEqBands))
        throw std::invalid_argument("参数均衡段数超出上限");
    size_t active = 0;
    for (const auto& band : effects.eq) {
        const bool typed = effects.combined_eq;
        if (!in_range(band.hz, typed ? 10 : 20, 20000) || band.hz > 0.49 * wav.rate ||
            std::abs(band.db) > (typed ? 24 : 18) || !std::isfinite(band.db) ||
            !in_range(band.q, typed ? 0.1 : 0.2, typed ? 20 : 12) || band.type > 2)
            throw std::invalid_argument("均衡频率、增益或 Q 超出当前 PCM 源格式允许范围");
        if (band.db != 0.0) ++active;
    }
    return active;
}

void configure_signal_effects(rta::engine::PipelineConfig& config, const Effects& effects,
                              const WavFormat& wav, size_t active_eq) {
    config.volumeDb = effects.volume_db - effects.headroom_db + effects.peq_preamp_db;
    config.volumeEnabled = config.volumeDb != 0.0;
    config.crossfeed.enabled = effects.crossfeed != "off";
    config.crossfeed.levelDb = effects.level();
    config.crossfeed.cutoffHz = effects.cutoff();
    if (effects.headphone_preamp_db) {
        config.channel.resize(wav.channels);
        for (auto& channel : config.channel) channel.gainDb = effects.headphone_preamp_db;
    }
    if (!active_eq) return;
    rta::dsp::PeqSettings settings;
    for (const auto& band : effects.eq) {
        if (!band.db) continue;
        const auto type = band.type == 1 ? rta::dsp::PeqBandType::LowShelf :
            band.type == 2 ? rta::dsp::PeqBandType::HighShelf : rta::dsp::PeqBandType::Peak;
        settings.bands.push_back({true, type, band.hz, band.db, band.q});
    }
    config.peq = std::make_shared<rta::dsp::PeqEngine>();
    config.peq->set_settings(settings);
    config.peq->prepare(wav.rate, static_cast<int>(wav.channels));
}

std::string render_result(const WavFormat& wav, uint32_t rate, uint64_t frames,
                          size_t delay, size_t tail, bool used_fixed, const std::string& filter,
                          const std::string& backend,
                          const Effects& effects, size_t active_eq, bool clipped_measured,
                          uint64_t clipped, uint64_t quantizer_overloads, double peak,
                          unsigned output_bits, unsigned valid_bits,
                          rta::dsp::Shaper shaper, bool zero_pad) {
    return "{\"ok\":true,\"inputRate\":" + std::to_string(wav.rate) +
           ",\"outputRate\":" + std::to_string(rate) +
           ",\"channels\":" + std::to_string(wav.channels) +
           ",\"inputFrames\":" + std::to_string(wav.frames) +
           ",\"outputFrames\":" + std::to_string(frames) +
           ",\"bits\":" + std::to_string(output_bits) +
           ",\"inputBits\":" + std::to_string(wav.bits) +
           ",\"validBits\":" + std::to_string(valid_bits) +
           ",\"requestedShaper\":\"" + effects.shaper + "\"" +
           ",\"shaper\":\"" + rta::dsp::shaper_name(shaper) + "\"" +
           ",\"zeroPadded\":" + (zero_pad ? "true" : "false") +
           ",\"delayFrames\":" + std::to_string(delay) +
           ",\"tailFrames\":" + std::to_string(tail) +
           "," + filter + "," + backend +
           ",\"usedFixed\":" + (used_fixed ? "true" : "false") +
           ",\"volumeDb\":" + std::to_string(effects.volume_db) +
           ",\"headroomDb\":" + std::to_string(effects.headroom_db) +
           ",\"appliedVolumeDb\":" + std::to_string(effects.volume_db - effects.headroom_db + effects.peq_preamp_db) +
           ",\"eqBands\":" + std::to_string(active_eq) +
           ",\"headphonePreampDb\":" + std::to_string(effects.headphone_preamp_db) +
           ",\"crossfeed\":\"" + effects.crossfeed + "\"" +
           ",\"phaseMix\":" + (effects.phase_mix < 0 ? "null" : std::to_string(effects.phase_mix)) +
           ",\"clippingMeasured\":" + (clipped_measured ? "true" : "false") +
           ",\"clippedSamples\":" + std::to_string(clipped) +
           ",\"quantizerOverloads\":" + std::to_string(quantizer_overloads) +
           ",\"peakLinear\":" + std::to_string(peak) + "}";
}

} // namespace

AnalysisInput analysis_wav(int fd) {
    const auto w = inspect_wav(fd, file_info(fd).size);
    return {w.rate, w.channels, w.bits, w.frames, w.floating,
        [fd, w, bytes = std::vector<uint8_t>{}](size_t pos, size_t n, rta::audio::AudioBuffer& out) mutable {
            read_pcm(fd, w, pos, n, bytes, out);
        }};
}

std::string inspect_headphone_ir(int fd) {
    const auto ir = read_ir(fd);
    return "{\"frames\":" + std::to_string(ir.wav.frames) + ",\"rate\":" + std::to_string(ir.wav.rate) +
           ",\"channels\":" + std::to_string(ir.wav.channels) + ",\"trim\":" + std::to_string(ir.trim) + "}";
}

std::vector<const char*> preset_names() {
    std::vector<const char*> names;
    for (const auto& preset : rta::dsp::filter_presets()) names.push_back(preset.name);
    return names;
}

std::vector<const char*> supported_preset_names() {
    return matching_presets(rate_bit(44100, 176400) | rate_bit(48000, 192000), &VerifiedPreset::supported);
}

std::vector<const char*> exact_preset_names() {
    return matching_presets(rate_bit(44100, 176400) | rate_bit(48000, 192000), &VerifiedPreset::exact);
}

std::vector<const char*> supported_preset_names_for_rate(uint32_t output_rate) {
    return supported_preset_names_for_rates(output_rate % 44100 == 0 ? 44100 : 48000, output_rate);
}

std::vector<const char*> exact_preset_names_for_rate(uint32_t output_rate) {
    return exact_preset_names_for_rates(output_rate % 44100 == 0 ? 44100 : 48000, output_rate);
}

std::vector<const char*> supported_preset_names_for_rates(uint32_t input_rate, uint32_t output_rate) {
    return matching_presets(rate_bit(input_rate, output_rate), &VerifiedPreset::supported);
}

std::vector<const char*> exact_preset_names_for_rates(uint32_t input_rate, uint32_t output_rate) {
    return matching_presets(rate_bit(input_rate, output_rate), &VerifiedPreset::exact);
}

std::vector<double> supported_phase_values(uint32_t input_rate, uint32_t output_rate, std::string_view name) {
    std::vector<double> values;
    for (const auto& option : kAvailablePhases) {
        if (option.source == input_rate && option.target == output_rate && option.name == name)
            values.push_back(option.mix);
    }
    return values;
}

std::vector<const char*> supported_pcm_shapers(unsigned effective_bits) {
    if (effective_bits < 8 || effective_bits > 32) return {};
    std::vector<const char*> names{"none", "auto"};
    for (auto mode : kPcmShapers)
        if (rta::dsp::pcm_shaper_precision_supported(mode, static_cast<int>(effective_bits)))
            names.push_back(rta::dsp::shaper_name(mode));
    return names;
}

#include "fir_measure.inc"

std::string pcm_filter_info(uint32_t input_rate, uint32_t output_rate, unsigned channels,
                            unsigned input_bits, std::string_view preset, unsigned taps, unsigned stages) {
    validate_taps(taps);
    if (stages > 2) throw std::invalid_argument("升频级数须为自动、一级或两级");
    if (!input_rate || !channels || channels > 2 ||
        (input_bits != 16 && input_bits != 24 && input_bits != 32))
        throw std::invalid_argument("请输入已知采样率和单/双声道 16、24 或 32 位 PCM");
    if (!output_rate || output_rate == input_rate) {
        if (taps) throw std::invalid_argument("原采样率输出不使用升频抽头");
        return "{\"ok\":true,\"delayFrames\":0,\"tailFrames\":0," + filter_fields({}, 0, true, false) + "}";
    }
    const auto mask = rate_bit(input_rate, output_rate);
    const auto verified = std::ranges::find(kExportPresets, preset, &VerifiedPreset::name);
    if (!mask || verified == std::end(kExportPresets) || !(verified->supported & mask))
        throw std::invalid_argument("当前采样率组合尚未开放指定滤波器");
    const auto* preset_config = rta::dsp::find_preset(std::string(preset), input_rate >= 88200);
    if (!preset_config) throw std::invalid_argument("未知滤波器");
    rta::engine::PipelineConfig config;
    const auto facts = configure_filter(config, *preset_config, input_rate, output_rate, channels, taps, stages);
    const auto& plan = facts.plan;
    const auto& first = plan.stages[0];
    const bool fixed = input_bits <= 24 &&
        double(first.T) * first.config.outRate * channels <= 250e6;
    const auto ending = planned_end(plan, output_rate);
    return "{\"ok\":true,\"delayFrames\":" + std::to_string(std::llround(ending.latency)) +
           ",\"tailFrames\":" + std::to_string(static_cast<uint64_t>(std::ceil(ending.tail))) +
           "," + filter_fields(facts, taps, true, fixed) + "}";
}

std::string render_cue_pcm(int input_fd, int output_fd, uint64_t first, uint64_t end, unsigned expected_rate,
                           const std::function<bool()>& cancelled, const std::function<void(uint64_t)>& progress,
                           const StreamPcmInput* streamed, bool downmix_for_dsd) {
    check_cancelled(cancelled);
    const auto files = check_render_files(input_fd, output_fd);
    WavFormat wav;
    if (!streamed) wav = inspect_wav(input_fd, files.size);
    else {
        wav.rate = streamed->rate;
        wav.channels = streamed->channels;
        wav.channel_mask = flac_surround_mask(wav.channels);
        wav.bits = wav.valid_bits = streamed->bits;
        wav.frame_bytes = wav.channels * (wav.bits / 8);
        wav.frames = streamed->frames;
    }
    const bool mix = downmix_for_dsd && known_stereo_mix(wav.channels, wav.channel_mask);
    WavFormat output = wav;
    if (mix) {
        output.channels = 2;
        output.bits = output.valid_bits = 32;
        output.frame_bytes = 8;
    }
    if (wav.floating || !wav.frame_bytes || (wav.channels > 2 && !mix) || wav.rate != expected_rate || first >= end || end > wav.frames
            || (wav.bits != 16 && wav.bits != 24 && wav.bits != 32)
            || wav.valid_bits != wav.bits || end - first > (UINT32_MAX - 37u) / output.frame_bytes)
        throw std::invalid_argument("CUE 音频分段或整数 PCM 格式超出当前可播放范围");
    WavWriter writer(output_fd, output, wav.rate, progress);
    std::vector<uint8_t> bytes(kChunkFrames * wav.frame_bytes);
    rta::audio::AudioBuffer pcm{wav.rate, static_cast<int>(wav.channels), static_cast<int>(wav.bits), false, {}};
    rta::audio::AudioBuffer stereo{wav.rate, 2, 32, false, {}};
    for (uint64_t frame = first; frame < end;) {
        check_cancelled(cancelled);
        const auto frames = static_cast<size_t>(std::min<uint64_t>(kChunkFrames, end - frame));
        if (streamed) streamed->read(frame, frames, pcm.raw);
        else read_pcm(input_fd, wav, frame, frames, bytes, pcm);
        if (mix) mix_stereo(pcm, stereo, frames);
        writer.append(mix ? stereo : pcm, frames);
        frame += frames;
    }
    writer.finish();
    return "{\"ok\":true,\"outputFrames\":" + std::to_string(writer.frames()) +
        ",\"monitorRate\":" + std::to_string(wav.rate) + ",\"monitorBits\":" + std::to_string(output.bits) +
        ",\"channels\":" + std::to_string(output.channels) + "}";
}

std::string render_wav(int input_fd, int output_fd, uint32_t output_rate,
                       std::string_view preset, bool audit_unverified, const Effects& effects,
                       const std::function<bool()>& cancelled,
                       uint32_t monitor_rate, const std::function<void(uint64_t)>& progress,
                       unsigned monitor_bits, const InitialFacts& initial_facts, uint64_t start_ms,
                       const StreamPcmInput* streamed, const DsdTranscodeMonitor* ring,
                       uint64_t source_first, uint64_t source_end) try {
    check_cancelled(cancelled);
    // Network backpressure can suspend a render for an entire user pause.
    std::unique_lock lock(render_mutex, std::defer_lock);
    if (!ring) lock.lock();
    check_cancelled(cancelled);
    const rta::dsp::DesignCancelCallbackScope design_cancel(cancelled ? +[](const void* context) {
        return (*static_cast<const std::function<bool()>*>(context))();
    } : nullptr, &cancelled);
    const auto input_info = check_render_files(input_fd, output_fd);
    const bool streaming_dsd = streamed && streamed->dsd;
    if (streamed && (!monitor_rate || !streamed->rate || !streamed->frames || !streamed->channels
            || streamed->channels > 2 || (streamed->bits != 16 && streamed->bits != 24 && !(streaming_dsd && streamed->bits == 32))
            || !streamed->read))
        throw std::invalid_argument("流式 PCM 监听输入参数无效");
    WavFormat wav;
    if (!streamed) wav = inspect_wav(input_fd, input_info.size);
    else {
        wav.rate = streamed->rate;
        wav.channels = streamed->channels;
        wav.bits = wav.valid_bits = streamed->bits;
        wav.frame_bytes = wav.channels * (wav.bits / 8);
        wav.frames = streamed->frames;
    }
    if (source_first || source_end) {
        if (!ring || source_first >= source_end || source_end > wav.frames)
            throw std::invalid_argument("RLNet 源样本范围无效");
        wav.frames = source_end - source_first;
    }
    const size_t active_eq = validate_effects(effects, wav);
    const std::string input_sample_format = ",\"inputSampleFormat\":\"" +
        std::string(wav.floating ? "ieee_float" : "pcm_int") + std::to_string(wav.bits) + "\"";
    const unsigned output_bits = effects.output_bits ? effects.output_bits : (wav.floating ? 32 : wav.bits);
    const unsigned quantizer_bits = wav.floating && monitor_bits ? monitor_bits : output_bits;
    if (output_bits != 16 && output_bits != 24 && output_bits != 32)
        throw std::invalid_argument("WAV 输出仅支持 16、24 或 32 位容器");
    const unsigned effective_bits = effects.valid_bits ? std::min(effects.valid_bits, quantizer_bits) : quantizer_bits;
    if (effective_bits < 8 || effects.valid_bits > output_bits)
        throw std::invalid_argument("有效位深须为 8 到容器位宽之间的整数");
    const auto quantization = pcm_quantization(effects.shaper, effective_bits, wav.floating && monitor_rate ? monitor_rate : (output_rate ? output_rate : wav.rate));
    const auto requested_shaper = quantization.mode;
    const bool explicit_quantization = effects.valid_bits || requested_shaper != rta::dsp::Shaper::None;
    const bool history = effects.cleanup || effects.loudness || effects.ir_fd >= 0;
    const bool signal_effects = history || effects.isp || effects.volume_db != 0.0 || effects.headroom_db != 0.0 ||
                                effects.crossfeed != "off" || active_eq != 0 || effects.headphone_preamp_db != 0 ||
                                effects.peq_preamp_db != 0;
    const bool resampling = output_rate != 0 && output_rate != wav.rate;
    if (!resampling && effects.taps)
        throw std::invalid_argument("原采样率输出不使用升频抽头");
    if (!resampling && effects.stages)
        throw std::invalid_argument("原采样率输出不使用升频级数");
    if (!resampling && effects.phase_mix >= 0)
        throw std::invalid_argument("混合相位调节须搭配混合相位预设与升频输出");
    if (!wav.floating && !monitor_rate && !resampling && !signal_effects && !explicit_quantization && output_bits == wav.bits) {
        copy_wav(input_fd, output_fd, input_info.size, cancelled);
        const auto backend = backend_fields(effects.pcm_backend, nullptr, {}, 0,
            effects.pcm_backend == "cpu" ? "" : "no_resampling");
        auto result = render_result(wav, wav.rate, wav.frames, 0, 0, false, filter_fields({}, 0, false, false), backend,
                             effects, active_eq, false, 0, 0, 0,
                             output_bits, wav.valid_bits, rta::dsp::Shaper::None, false);
        result.pop_back();
        return result + input_sample_format + ",\"dither\":\"none\",\"noiseShaping\":\"none\",\"noiseShapingOrder\":0}";
    }
    if (!resampling) output_rate = wav.rate;
    if (monitor_rate && (monitor_rate < 8000 || monitor_rate > output_rate || output_rate % monitor_rate ||
                         output_rate / monitor_rate > 32))
        throw std::invalid_argument("监听 PCM 率须为目标 PCM 率的同族整数分频");
    const uint32_t file_rate = monitor_rate ? monitor_rate : output_rate;
    const unsigned listen_divisor = output_rate / file_rate;
    const unsigned file_bits = monitor_bits ? monitor_bits : output_bits;
    if ((file_bits != 16 && file_bits != 24 && file_bits != 32) || (monitor_bits && !monitor_rate))
        throw std::invalid_argument("监听 PCM 位深须为 16、24 或 32 位");
    const auto mask = rate_bit(wav.rate, output_rate);
    if (resampling && !mask) throw std::runtime_error("当前源采样率与目标档不匹配");
    const unsigned ratio = output_rate / wav.rate;
    // At the same clock, a wider sink is an integer container expansion.
    // A ratio-one FIR changes samples and must not run on this path.
    const bool monitor_zero_padded = !wav.floating && listen_divisor == 1 && file_bits > output_bits;
    const bool monitor_converts = listen_divisor > 1 || (!wav.floating && file_bits < output_bits);
    const bool raw_passthrough = !wav.floating && !resampling && !monitor_converts && !signal_effects &&
        !explicit_quantization && output_bits == wav.bits;
    if (!raw_passthrough && (wav.channels > 2 || wav.valid_bits != wav.bits))
        throw std::runtime_error("DSP 支持单声道或双声道，WAV 有效位深须等于容器位深");
    auto output_format = wav;
    output_format.bits = file_bits;
    output_format.frame_bytes = wav.channels * (file_bits / 8);
    output_format.rate = file_rate;
    const auto output_size_fits = [&](uint64_t high_frames) {
        return ring || (high_frames + listen_divisor - 1) / listen_divisor * output_format.frame_bytes <= UINT32_MAX - 37u;
    };
    // Additive dither, an error-feedback quantizer, crossfeed and EQ have
    // state preceding the seek point. They must continue using the full path.
    const bool exact_seek = !history && monitor_rate && ratio % listen_divisor == 0
        && effects.crossfeed == "off" && active_eq == 0 && effects.shaper == "none"
        && !effects.valid_bits && !wav.floating && output_bits >= wav.bits;
    const bool seek_eligible = exact_seek || streaming_dsd && ring;
    const auto source_alignment = listen_divisor / std::gcd(ratio, listen_divisor);
    const uint64_t source_start = streaming_dsd && ring
        ? std::min(wav.frames - 1, ring->start_frame * listen_divisor / ratio) / source_alignment * source_alignment
        : exact_seek && start_ms
            ? std::min(wav.frames - 1, std::min(start_ms, wav.frames * 1000 / wav.rate + 1) * wav.rate / 1000)
            : 0;
    const uint64_t fast_monitor_start = source_start * ratio / listen_divisor;
    const uint64_t monitor_start = ring ? ring->start_frame : fast_monitor_start;
    if (ring && ((!streaming_dsd && (file_rate != output_rate || monitor_converts)) || !ring->before_write || !progress ||
            !ring->ring_frames || ring->ring_frames > 16ULL * file_rate ||
            monitor_start < fast_monitor_start || monitor_start >= (wav.frames * ratio + listen_divisor - 1) / listen_divisor))
        throw std::invalid_argument("RLNet PCM 环形缓存规格无效");
    const uint64_t trim_to_start = monitor_start - fast_monitor_start;
    if (!output_size_fits((wav.frames - source_start) * ratio))
        throw std::runtime_error("处理后的 WAV 超过 RIFF 容量");

    rta::engine::PipelineConfig config;
    config.outRate = output_rate;
    config.outBits = static_cast<int>(quantizer_bits);
    config.sourceBits = static_cast<int>(wav.bits);
    config.autoTaps = true;
    config.useFixed = !wav.floating;
    config.gpuResample = false;
    config.pcmValidBits = effects.valid_bits ? static_cast<int>(effective_bits) : 0;
    config.shaper = requested_shaper;
    config.pcmIndependentDither = quantization.additive_dither;
    config.pcmAutoDither = effects.shaper == "auto";
    config.monitorPcmPeak = wav.floating || signal_effects || explicit_quantization || (effects.output_bits && output_bits < wav.bits);
    configure_signal_effects(config, effects, wav, active_eq);
    const auto isp = effects.isp ? scan_peak(input_fd, wav, streamed, source_first, monitor_rate != 0, cancelled) : SourcePeak{};
    auto& cleanup = config.recordingCleanup;
    cleanup.enabled = effects.cleanup != 0;
    cleanup.noiseMode = effects.cleanup == 1 ? rta::dsp::RecordingCleanupNoiseMode::Auto
                                              : rta::dsp::RecordingCleanupNoiseMode::Manual;
    cleanup.strength = effects.strength;
    cleanup.maxReductionDb = effects.max_reduction;
    cleanup.noiseFloorDbfs = effects.noise_floor;
    config.loudnessEnabled = effects.loudness;
    const double bass = effects.loudness ? rta::dsp::loudness_effect_db(config.loudness, effects.listen_db) : 0;
    double boost = config.volumeDb + effects.headphone_preamp_db;
    for (const auto& band : effects.eq) boost += std::max(0., band.db);
    // Reserve both shelves in addition to positive EQ gains and tagged gain.
    const double loud_trim = bass > 0 ? -std::max(0., boost + 1.5 * bass) : 0;
    size_t ir_length = 0;
    double ir_trim = 0;
    if (effects.ir_fd >= 0) {
        const auto ir = read_ir(effects.ir_fd);
        if (ir.wav.rate != wav.rate || ir.wav.channels > wav.channels || wav.channels > 2)
            throw std::invalid_argument("耳机响应须与输入采样率相同，双声道响应只适用于双声道");
        ir_length = ir.wav.frames;
        ir_trim = ir.trim;
        config.channel.resize(wav.channels);
        for (unsigned c = 0; c < wav.channels; ++c)
            config.channel[c].ir = ir.taps[ir.wav.channels == 1 ? 0 : c];
    }
    config.preAttenDb = isp.trim + loud_trim + ir_trim;
    const auto tuning_facts = ",\"crossHz\":" + std::to_string(effects.cutoff())
        + ",\"crossDb\":" + std::to_string(effects.level())
        + ",\"ispScan\":\"" + (!isp.frames ? "off" : isp.frames < wav.frames ? "partial" : "full") + "\""
        + ",\"ispPeak\":" + std::to_string(isp.peak) + ",\"ispOvers\":" + std::to_string(isp.overs)
        + ",\"ispFrames\":" + std::to_string(isp.frames) + ",\"ispTrim\":" + std::to_string(isp.trim)
        + ",\"loudBass\":" + std::to_string(bass) + ",\"loudTrim\":" + std::to_string(loud_trim)
        + ",\"cleanup\":" + std::to_string(effects.cleanup)
        + ",\"irTaps\":" + std::to_string(ir_length) + ",\"irTrim\":" + std::to_string(ir_trim);
    PcmFilterFacts taps_facts;
    if (resampling) {
        const auto verified = std::ranges::find(kExportPresets, preset, &VerifiedPreset::name);
        if (!audit_unverified && (verified == std::end(kExportPresets) || !(verified->supported & mask)))
            throw std::runtime_error("此采样率组合尚未开放指定滤波器");
        const auto* filter = rta::dsp::find_preset(std::string(preset), wav.rate >= 88200);
        if (!filter) throw std::runtime_error("无法找到指定的 PC 3.4.0 滤波预设");
        if (effects.phase_mix >= 0 && filter->phase != rta::dsp::PhaseKind::Intermediate)
            throw std::invalid_argument("当前滤波器不接受混合相位调节");
        if (effects.phase_mix >= 0 && !audit_unverified) {
            const auto values = supported_phase_values(wav.rate, output_rate, preset);
            if (std::ranges::find(values, effects.phase_mix) == values.end())
                throw std::invalid_argument("当前采样率和滤波器组合未开放该混合相位值");
        }
        config.designPhaseMix = effects.phase_mix;
        taps_facts = configure_filter(config, tuned_filter(*filter, effects.atten_db,effects.transition), wav.rate, output_rate, wav.channels, effects.taps, effects.stages);
    }
    const auto fir_end = planned_end(taps_facts.plan, output_rate);
    const double crossfeed_tail = config.crossfeed.enabled
        ? static_cast<double>(rta::dsp::Crossfeed(config.crossfeed, wav.rate).tail_frames()) * ratio : 0.0;
    const auto planned_tail = static_cast<uint64_t>(std::ceil(fir_end.tail + crossfeed_tail + ratio *
        ((ir_length ? ir_length - 1 : 0) + (cleanup.enabled ? cleanup.fftSize - 1 : 0))));
    if (!output_size_fits((wav.frames - source_start) * ratio + planned_tail))
        throw std::runtime_error("计入滤波器尾部后，处理结果超过 WAV 的 4 GiB 容量");
    // Align to the ordinary input block lattice and restart both FIR stages
    // plus the listening FIR sufficiently far before the published origin.
    // All samples at and after source_start then have their real history.
    const double sink_history = monitor_converts
        ? 2.0 * rta::dsp::kaiser_taps_for(110, .09 / listen_divisor) + 2.0 * listen_divisor : 0.0;
    const uint64_t preroll = static_cast<uint64_t>(std::ceil((fir_end.latency + fir_end.tail + sink_history) / ratio))
                           + kChunkFrames;
    const uint64_t source_read = source_start > preroll ? (source_start - preroll) / kChunkFrames * kChunkFrames : 0;
    const uint64_t cut_high = (source_start - source_read) * ratio;
    const uint64_t cut_monitor = cut_high / listen_divisor;
    const std::string seek_facts = ",\"monitorStartFrame\":" + std::to_string(monitor_start)
        + ",\"monitorPrerollSourceFrames\":" + std::to_string(source_start - source_read)
        + ",\"monitorSourceReadStartFrame\":" + std::to_string(source_read)
        + ",\"monitorDirectFlac\":" + (streamed && !streaming_dsd ? "true" : "false")
        + ",\"monitorStreamingDsd\":" + (streaming_dsd ? "true" : "false")
        + ",\"monitorFastSeekEligible\":" + (seek_eligible ? "true" : "false");
    rta::engine::Pipeline pipeline(config);
    if (effects.loudness) pipeline.set_loudness_volume_db(effects.listen_db);
    std::unique_ptr<adreno_fir::Session> gpu;
    std::string fallback;
    if (effects.pcm_backend != "cpu") {
        const auto& first = taps_facts.plan.stages[0];
        const auto& second = taps_facts.plan.stages[1];
        const bool auto_profile = wav.rate == 44100 && wav.bits == 16 && wav.channels == 2 &&
            output_bits == 24 && (output_rate == 705600 || output_rate == 1411200) &&
            preset == "poly-sinc-short-2s" && !effects.taps && !effects.stages && effects.phase_mix < 0 &&
            effects.shaper == "none" && !effects.valid_bits && !signal_effects &&
            taps_facts.plan.stageCount == 2 && first.L == 4 && first.T == 211 &&
            first.coefficientCount == 844 && first.config.outRate == 176400 &&
            second.M == 1 && second.L == output_rate / 176400 && second.T == 64;
        if (!resampling) fallback = "no_resampling";
        else if (wav.floating || first.M != 1 || wav.bits > 24 || output_bits > 24 || pipeline.hasAnyProcessing() ||
                 double(first.T) * first.config.outRate * wav.channels > 250e6)
            fallback = "first_stage_not_fixed";
        else if (effects.pcm_backend == "auto" && !auto_profile)
            fallback = "auto_no_verified_speedup";
        else if (effects.pcm_backend == "auto" && wav.frames < 90ull * wav.rate)
            fallback = "auto_track_too_short";
        else {
            gpu = adreno_fir::Session::open();
            if (!gpu) fallback = "opencl_unavailable";
            else if (effects.pcm_backend == "auto" &&
                     (!verified_adreno_driver(gpu->driver_version()) || !verified_adreno_740(*gpu)))
                fallback = "auto_device_not_verified";
        }
    }
    fixed_fir::Scope dispatch(gpu && fallback.empty() ? adreno_fir::Session::dispatch : nullptr, gpu.get());
    rta::audio::AudioBuffer input;
    input.rate = wav.rate;
    input.channels = static_cast<int>(wav.channels);
    input.bits = static_cast<int>(wav.bits);
    std::vector<uint8_t> bytes(kChunkFrames * wav.frame_bytes);
    size_t delay = 0;
    size_t tail = 0;
    bool used_fixed = false;
    unsigned gpu_stage_mask = 0;
    bool initial_sent = false;
    const unsigned engine_valid_bits = raw_passthrough ? wav.valid_bits : effective_bits;
    const std::string precision_facts = input_sample_format + (wav.floating ?
        ",\"dspSampleFormat\":\"float64\",\"integerQuantizationStages\":1,\"quantizationOutputBits\":" +
        std::to_string(quantizer_bits) : std::string{});
    std::function<void(uint64_t)> publish = progress;
    if (initial_facts || ring) publish = [&](uint64_t frames) {
        if (initial_facts && !initial_sent) {
            initial_sent = true;
            const auto& usage = dispatch.usage();
            const auto backend = usage.completed_blocks
                ? "," + backend_fields(effects.pcm_backend, gpu.get(), usage, gpu_stage_mask, fallback)
                : std::string{};
            initial_facts("{\"ok\":true,\"inputRate\":" + std::to_string(wav.rate) +
                ",\"inputBits\":" + std::to_string(wav.bits) + ",\"channels\":" + std::to_string(wav.channels) +
                ",\"inputFrames\":" + std::to_string(wav.frames) + ",\"outputRate\":" + std::to_string(file_rate) +
                ",\"targetRate\":" + std::to_string(output_rate) + ",\"monitorRate\":" + std::to_string(file_rate) +
                ",\"bits\":" + std::to_string(file_bits) + ",\"monitorBits\":" + std::to_string(file_bits) +
                ",\"engineBits\":" + std::to_string(output_bits) + ",\"engineValidBits\":" + std::to_string(engine_valid_bits) +
                ",\"generatedDsdRate\":0,\"monitorAntiAliased\":" + (listen_divisor > 1 ? "true" : "false") +
                ",\"preset\":\"" + (resampling ? std::string(preset) : std::string()) + "\"," +
                filter_fields(taps_facts, effects.taps, false, used_fixed, pipeline.prepared_resampler()) + backend + seek_facts + precision_facts + tuning_facts + "}");
        }
        if (progress) progress(frames - (ring ? monitor_start : 0));
    };
    WavWriter writer(output_fd, output_format, file_rate, publish, ring, ring != nullptr);
    std::unique_ptr<MonitorPcm> listener;
    if (monitor_converts) listener = std::make_unique<MonitorPcm>(writer, output_format, output_rate, cut_monitor + trim_to_start);
    const bool floating_listener = wav.floating && listener != nullptr;
    std::vector<std::vector<double>> floating_planes;
    auto* unquantized = floating_listener ? &floating_planes : nullptr;
    const auto append = [&](const rta::audio::AudioBuffer& buffer, size_t count) {
        if (listener) listener->append(buffer, count, unquantized);
        else writer.append(buffer, count);
    };
    uint64_t clipped = 0;
    uint64_t quantizer_overloads = 0;
    double peak = 0;
    bool zero_pad = false;
    auto actual_shaper = rta::dsp::Shaper::None;
    int shaping_order = 0;
    const auto capture = [&](const rta::engine::PipelineStats& stats) {
        peak = std::max(peak, stats.pcmPeak);
        clipped += stats.pcmClippedSamples;
        quantizer_overloads += stats.pcmQuantizerOverloads;
        gpu_stage_mask |= stats.gpuResampleStageMask;
        if (stats.pcmShaper != rta::dsp::Shaper::None) actual_shaper = stats.pcmShaper;
        shaping_order = std::max(shaping_order, stats.pcmNoiseShapingOrder);
    };
    std::unique_ptr<rta::engine::Pipeline> sink;
    if (floating_listener) {
        rta::engine::PipelineConfig sink_config;
        sink_config.outRate = file_rate;
        sink_config.outBits = static_cast<int>(file_bits);
        sink_config.useFixed = false;
        sink_config.pcmValidBits = config.pcmValidBits;
        sink_config.shaper = config.shaper;
        sink_config.pcmIndependentDither = config.pcmIndependentDither;
        sink_config.pcmAutoDither = config.pcmAutoDither;
        sink_config.monitorPcmPeak = true;
        sink = std::make_unique<rta::engine::Pipeline>(sink_config);
        listener->set_output([&](const auto& planes, size_t frames) {
            if (!frames) return;
            rta::audio::AudioBuffer samples;
            samples.rate = file_rate;
            samples.channels = static_cast<int>(wav.channels);
            samples.bits = 64;
            samples.isFloat = true;
            samples.float64.resize(frames * wav.channels);
            for (size_t n = 0; n < frames; ++n)
                for (unsigned ch = 0; ch < wav.channels; ++ch)
                    samples.float64[n * wav.channels + ch] = planes[ch][n];
            rta::engine::PipelineStats stats;
            const auto quantized = sink->process(samples, &stats);
            capture(stats);
            writer.append(quantized, quantized.frames());
        });
    }
    for (uint64_t frame = source_read; frame < wav.frames;) {
        check_cancelled(cancelled);
        const auto count = static_cast<size_t>(std::min<uint64_t>(kChunkFrames, wav.frames - frame));
        if (streamed) streamed->read(source_first + frame, count, input.raw);
        else read_pcm(input_fd, wav, source_first + frame, count, bytes, input);
        rta::engine::PipelineStats stats;
        const auto processed = pipeline.process(input, &stats, unquantized);
        if (frame == source_read) {
            if (resampling && !stats.usedResample) throw std::runtime_error("未能启动 PCM 重采样");
            delay = static_cast<size_t>(std::llround(pipeline.algorithmic_latency_out_frames()));
            tail = static_cast<size_t>(std::ceil(pipeline.resampler_tail_out_frames() +
                                                pipeline.crossfeed_tail_out_frames() + pipeline.recording_cleanup_tail_out_frames() +
                                                pipeline.convolution_tail_out_frames()));
            used_fixed = stats.usedFixed;
            zero_pad = stats.zeroPad;
            if (listener) listener->drop_head(delay);
            else writer.drop_head(delay + cut_high + trim_to_start);
            if (!output_size_fits((wav.frames - source_start) * ratio + tail))
                throw std::runtime_error("计入滤波器尾部后，升频结果超过 WAV 的 4 GiB 容量");
        }
        capture(stats);
        append(processed, stats.outFrames);
        frame += count;
    }

    // 3.4.0 CLI export keeps the causal FIR tail and trims compensable head delay.
    for (size_t remaining = delay + tail; remaining > 0;) {
        check_cancelled(cancelled);
        const auto zero_frames = std::min(kChunkFrames, (remaining + ratio - 1) / ratio);
        rta::engine::PipelineStats stats;
        const auto drained = pipeline.drain_chunk(zero_frames, unquantized, &stats);
        if (!stats.outFrames) throw std::runtime_error("WAV 滤波尾部排空失败");
        const auto take = std::min(remaining, stats.outFrames);
        capture(stats);
        append(drained, take);
        remaining -= take;
    }
    const auto written = writer.frames() - (ring ? monitor_start : 0);
    if ((listener ? listener->frames() : written + cut_high + trim_to_start) != (wav.frames - source_read) * ratio + tail)
        throw std::runtime_error("WAV 升频结果的帧数与 PC 3.4.0 导出规则不符");
    check_cancelled(cancelled);
    if (listener) listener->finish();
    const auto filter = filter_fields(taps_facts, effects.taps, false, used_fixed, pipeline.prepared_resampler());
    const auto& usage = dispatch.usage();
    if (gpu && usage.attempted_blocks > usage.completed_blocks)
        fallback = gpu->fallback_reason().empty() ? "opencl_dispatch_fallback" : gpu->fallback_reason();
    if (gpu && fallback.empty() && !usage.attempted_blocks) fallback = "no_eligible_fixed_block";
    const auto backend = backend_fields(effects.pcm_backend, gpu.get(), usage, gpu_stage_mask, fallback);
    writer.finish();
    auto result = render_result(wav, file_rate, writer.frames() - (ring ? monitor_start : 0), delay, tail, used_fixed, filter, backend,
                         effects, active_eq, config.monitorPcmPeak, clipped, quantizer_overloads, peak,
                         file_bits, listen_divisor > 1 ? file_bits : std::min(engine_valid_bits, file_bits),
                         actual_shaper, zero_pad);
    result.pop_back();
    result += tuning_facts;
    if (const auto* stats = pipeline.prepared_recording_cleanup_stats()) {
        result += ",\"cleanupState\":\"" + std::string(rta::dsp::recording_cleanup_auto_state_name(stats->autoState))
            + "\",\"cleanupMeanDb\":" + std::to_string(stats->meanReductionDb)
            + ",\"cleanupMaxDb\":" + std::to_string(stats->maxReductionDb)
            + ",\"cleanupRejected\":" + std::to_string(stats->autoRejectedMusicFrames)
            + ",\"cleanupFloor\":" + (stats->autoEstimateValid ? std::to_string(stats->estimatedNoiseFloorDbfs) : "null");
    }
    const auto actual_dither = is_dither(actual_shaper) ? actual_shaper :
        actual_shaper == rta::dsp::Shaper::None ? rta::dsp::Shaper::None : quantization.additive_dither;
    const auto actual_noise = shaping_order > 0 ? actual_shaper : rta::dsp::Shaper::None;
    result += ",\"dither\":\"" + std::string(rta::dsp::shaper_name(actual_dither)) +
              "\",\"noiseShaping\":\"" + rta::dsp::shaper_name(actual_noise) +
              "\",\"noiseShapingOrder\":" + std::to_string(shaping_order) + precision_facts + "}";
    if (monitor_rate) {
        result.pop_back();
        result += ",\"targetRate\":" + std::to_string(output_rate) +
                  ",\"monitorRate\":" + std::to_string(file_rate) +
                  ",\"engineBits\":" + std::to_string(output_bits) +
                  ",\"engineValidBits\":" + std::to_string(engine_valid_bits) +
                  ",\"monitorBits\":" + std::to_string(file_bits) +
                  ",\"generatedDsdRate\":0,\"monitorAntiAliased\":" + (listen_divisor > 1 ? "true" : "false") +
                  ",\"monitorZeroPadded\":" + (monitor_zero_padded ? "true" : "false") + seek_facts + "}";
    }
    return result;
} catch (const rta::dsp::DesignCancelled&) {
    throw RenderInterrupted();
}

namespace {

constexpr size_t kDsdSourceFrames = 256;
constexpr char kDsdPreset[] = "poly-sinc-short-2s";
const rta::dsp::FilterPreset* dsd_filter(std::string_view choice) {
    if (choice.empty()) choice = kDsdPreset;
    const auto* preset = rta::dsp::find_preset(std::string(choice));
    if (!preset) throw std::invalid_argument("未知的 PC 3.4.0 SDM 滤波器");
    return preset;
}
constexpr std::array<unsigned, 5> kDsdMultiples{64, 128, 256, 512, 1024};

unsigned dsd_rate_flag(unsigned multiple) {
    const auto index = std::ranges::find(kDsdMultiples, multiple) - kDsdMultiples.begin();
    return index < kDsdMultiples.size() ? 1u << index : 0u;
}

auto plan_dsd(const WavFormat& wav, uint32_t dsd_rate, const rta::dsp::FilterPreset& preset, unsigned stages) {
    rta::dsp::ResamplerConfig request;
    request.inRate = wav.rate;
    request.outRate = dsd_rate;
    request.channels = static_cast<int>(wav.channels);
    request.autoTaps = true;
    request.allowAutomaticCascade = true;
    rta::dsp::apply_preset(request, preset);
    if (stages) request.twoStage = stages == 2;
    const auto plan = rta::dsp::plan_resampler(request);
    if (stages && plan.stageCount != stages)
        throw std::invalid_argument("无法采用所选的 DSD 升频级数");
    if (plan.designPeakBytes > kMaxDesignBytes || !plan.stageCount)
        throw std::runtime_error("此 DSD 滤波设计超出 Android 内存预算");
    return plan;
}

std::string dsd_filter_identity(const rta::dsp::FilterPreset& preset) {
    return "\"preset\":\"" + std::string(preset.name) + "\",\"filterWindow\":\"" +
        rta::dsp::window_name(preset.window) + "\",\"filterPhase\":\"" +
        rta::dsp::phase_name(preset.phase) + "\",\"filterApodizing\":" + (preset.apodizing ? "true" : "false");
}

size_t validate_dsd_effects(const Effects& effects, const WavFormat& wav) {
    if (effects.taps || effects.phase_mix >= 0 || effects.valid_bits || effects.shaper != "none")
        throw std::invalid_argument("DSD 调制不接受 PCM 混合相位、抽头预算、有效位深或整形选项");
    return validate_effects(effects, wav);
}

// PC offline export retains the FIR tail and trims its compensable head delay.
// Each pass processes one bounded block and resets all pipeline state.
template<typename Sink>
uint64_t stream_dsd_source(int fd, const WavFormat& wav,
                           const rta::engine::PipelineConfig& config, unsigned ratio, Sink sink,
                           const std::function<bool()>& cancelled,
                           const std::function<void(const rta::dsp::PolyphaseResampler&)>& prepared = {},
                           uint64_t* input_frames_read = nullptr,
                           std::chrono::steady_clock::duration* source_fir_time = nullptr,
                           const StreamPcmInput* streamed = nullptr, uint64_t first = 0,
                           const dsd_cpu_probe::PlaybackCores* cores = nullptr, uint64_t* simd_outputs = nullptr,
                           bool overlaps_modulation = false) {
    using Clock = std::chrono::steady_clock;
    const dsd_cpu_probe::ScopedInterpolationPlacement placement({cores, overlaps_modulation, overlaps_modulation});
    rta::engine::Pipeline pipeline(config);
    rta::audio::AudioBuffer input;
    input.rate = wav.rate;
    input.channels = static_cast<int>(wav.channels);
    input.bits = static_cast<int>(wav.bits);
    std::vector<uint8_t> bytes(kDsdSourceFrames * wav.frame_bytes);
    std::vector<std::vector<double>> planes;
    size_t drop = 0, drain = 0, tail = 0;
    uint64_t delivered = 0;
    const auto deliver = [&](size_t count) {
        const size_t skip = std::min(drop, count);
        drop -= skip;
        sink(planes, skip, count);
        delivered += count - skip;
    };

    for (uint64_t offset = 0; offset < wav.frames;) {
        check_cancelled(cancelled);
        const auto count = static_cast<size_t>(std::min<uint64_t>(kDsdSourceFrames, wav.frames - offset));
        const auto started = source_fir_time ? Clock::now() : Clock::time_point{};
        if (streamed) streamed->read(first + offset, count, input.raw);
        else read_pcm(fd, wav, first + offset, count, bytes, input);
        if (input_frames_read) *input_frames_read = offset + count;
        pipeline.process(input, nullptr, &planes);
        if (simd_outputs && pipeline.prepared_resampler())
            *simd_outputs += pipeline.prepared_resampler()->cpu_simd_outputs_last_block();
        if (source_fir_time) *source_fir_time += Clock::now() - started;
        if (!offset) {
            const auto* resampler = pipeline.prepared_resampler();
            if (!resampler) throw std::runtime_error("DSD 升频滤波未启动");
            if (prepared) prepared(*resampler);
            drop = static_cast<size_t>(std::llround(pipeline.algorithmic_latency_out_frames()));
            tail = static_cast<size_t>(std::ceil(pipeline.resampler_tail_out_frames() +
                                                pipeline.crossfeed_tail_out_frames() + pipeline.recording_cleanup_tail_out_frames() +
                                                pipeline.convolution_tail_out_frames()));
            drain = drop + tail;
        }
        deliver(planes.front().size());
        offset += count;
    }
    while (drain) {
        check_cancelled(cancelled);
        const size_t zeros = std::min(kDsdSourceFrames, (drain + ratio - 1) / ratio);
        planes.clear();
        const auto started = source_fir_time ? Clock::now() : Clock::time_point{};
        pipeline.drain_chunk(zeros, &planes);
        if (source_fir_time) *source_fir_time += Clock::now() - started;
        if (planes.empty() || planes.front().empty()) throw std::runtime_error("DSD 尾部排空失败");
        const auto take = std::min(drain, planes.front().size());
        deliver(take);
        drain -= take;
    }
    if (drop || delivered != wav.frames * ratio + tail)
        throw std::runtime_error("DSD 帧数与 PC 导出规则不符");
    return delivered;
}

class DsfWriter {
public:
    DsfWriter(int fd, uint32_t rate, unsigned channels) : fd_(fd), rate_(rate), channels_(channels) {}

    void append(const std::array<bool, 2>& values) {
        for (unsigned c = 0; c < channels_; ++c) {
            if (values[c]) block_[c][block_frames_ / 8] |= static_cast<uint8_t>(1u << (block_frames_ % 8));
        }
        ++frames_;
        if (++block_frames_ == 8 * kBlockBytes) flush();
    }

    void append_msb(const std::vector<std::vector<uint8_t>>& planes, uint64_t count) {
        uint64_t bit = 0;
        if ((block_frames_ & 7) == 0) {
            while (count - bit >= 8) {
                const size_t offset = block_frames_ / 8;
                const size_t bytes = static_cast<size_t>(std::min<uint64_t>((count - bit) / 8, kBlockBytes - offset));
                for (unsigned ch = 0; ch < channels_; ++ch)
                    for (size_t i = 0; i < bytes; ++i)
                        block_[ch][offset + i] = rta::audio::dsd_detail::reverse_bits8(planes[ch][bit / 8 + i]);
                bit += bytes * 8;
                frames_ += bytes * 8;
                block_frames_ += bytes * 8;
                if (block_frames_ == 8 * kBlockBytes) flush();
            }
        }
        for (; bit < count; ++bit) {
            std::array<bool, 2> values{};
            for (unsigned ch = 0; ch < channels_; ++ch)
                values[ch] = (planes[ch][bit / 8] & (0x80u >> (bit & 7))) != 0;
            append(values);
        }
    }

    void finish(uint64_t expected) {
        if (!frames_ || frames_ != expected) throw std::runtime_error("DSF 输出帧数不完整");
        if (block_frames_) flush();
        // Same DSF header and planar blocks as upstream write_dsf. Pack LSB-first
        // directly so this path need not keep the entire MSB-first DsdStream.
        using namespace rta::audio::dsd_detail;
        std::vector<uint8_t> header;
        wrTag(header, "DSD "); wrl64(header, 28); wrl64(header, kHeaderBytes + payload_); wrl64(header, 0);
        wrTag(header, "fmt "); wrl64(header, 52); wrl32(header, 1); wrl32(header, 0);
        wrl32(header, static_cast<uint32_t>(dsf_channel_type(channels_)));
        wrl32(header, channels_); wrl32(header, rate_); wrl32(header, 1); wrl64(header, frames_);
        wrl32(header, kBlockBytes); wrl32(header, 0);
        wrTag(header, "data"); wrl64(header, 12 + payload_);
        if (header.size() != kHeaderBytes) throw std::logic_error("incorrect DSF header length");
        write_at(fd_, 0, header.data(), header.size());
        set_size(fd_, kHeaderBytes + payload_);
    }

    uint64_t bytes() const { return kHeaderBytes + payload_; }

private:
    void flush() {
        for (unsigned c = 0; c < channels_; ++c) {
            write_at(fd_, kHeaderBytes + payload_, block_[c].data(), kBlockBytes);
            payload_ += kBlockBytes;
            block_[c].fill(0);
        }
        block_frames_ = 0;
    }

    static constexpr uint32_t kBlockBytes = 4096;
    static constexpr uint64_t kHeaderBytes = 92;
    int fd_;
    uint32_t rate_;
    unsigned channels_;
    std::array<std::array<uint8_t, kBlockBytes>, 2> block_{};
    size_t block_frames_ = 0;
    uint64_t frames_ = 0, payload_ = 0;
};

struct DsdGain {
    uint64_t frames;
    double peak, decibels, linear;
};

struct DsdMonitorEnvelope {
    explicit DsdMonitorEnvelope(uint32_t rate)
        : baseline_db(rta::dsp::sdm_headroom_db_for_fs(1.05, rate)),
          baseline(std::pow(10.0, baseline_db / 20.0)), minimum_gain(baseline) {}

    const double baseline_db, baseline;
    double input_peak = 0, modulator_peak = 0, minimum_gain;
    uint64_t triggered_blocks = 0, protected_blocks = 0, protected_frames = 0;
    std::chrono::steady_clock::duration source_fir_time{}, modulation_time{};
};

struct DsdStreamResult {
    uint64_t frames;
    int order;
};

struct DsdModulation {
    const char* name;
    const char* dither;
    rta::dsp::SdmConfig config;
};

DsdModulation dsd_modulation(const Effects& effects, uint32_t rate, unsigned multiple) {
    const auto& choice = effects.sdm_modulator;
    const bool ec = choice == "ec5" || choice == "ec7";
    const int order = choice == "ec7" ? 7 : 5;
    if (!ec && !choice.empty() && choice != "dsd5")
        throw std::invalid_argument("未知的 DSD 调制器");
    if (order == 7 && multiple < 128)
        throw std::invalid_argument("EC 七阶调制需要 DSD128 或更高倍率");
    const auto& selected_dither = effects.sdm_dither;
    const bool off = selected_dither == "off";
    const bool light = selected_dither == "light";
    const bool custom = selected_dither.starts_with("custom:");
    if (!custom && !off && !light && !selected_dither.empty() && selected_dither != "auto")
        throw std::invalid_argument("未知的 DSD 调制器抖动选项");
    rta::dsp::SdmConfig sdm;
    sdm.fs = rate;
    sdm.order = order;
    sdm.family = ec ? rta::dsp::ModulatorFamily::Ec : rta::dsp::ModulatorFamily::Dsd;
    sdm.levels = 2;
    sdm.oneBitOutput = true;
    sdm.cutoffHz = 100000;
    sdm.oobGainDb = 5;
    sdm.ditherLsb = off ? 0.0 : light ? .00025 : .0005;
    if (custom) {
        const char *start=selected_dither.data()+7, *end=selected_dither.data()+selected_dither.size();
        int hz=0, micros=0;
        auto c=std::from_chars(start,end,hz);
        if(c.ec!=std::errc{}||c.ptr==end||*c.ptr!=':')throw std::invalid_argument("拐点格式错误");
        auto d=std::from_chars(c.ptr+1,end,micros);
        if(d.ec!=std::errc{}||d.ptr!=end||micros<0||micros>1000||hz<100000||hz>200000)
            throw std::invalid_argument("拐点限 100–200 kHz，抖动限 0–0.001 LSB");
        if(ec&&hz!=100000)throw std::invalid_argument("EC 自动设计噪声整形，请先恢复默认拐点");
        sdm.cutoffHz=hz;
        sdm.ditherLsb=micros*1e-6;
    }
    rta::dsp::validate_one_bit_sdm_corner(sdm.family,false,sdm.cutoffHz);
    return {ec ? order == 7 ? "ec7" : "ec5" : "dsd5", custom ? "custom" : off ? "off" : light ? "light" : "auto", sdm};
}

std::string dsd_modulation_fields(const DsdModulation& modulation, int order) {
    return "\"modulator\":\"" + std::string(rta::dsp::modulator_family_name(modulation.config.family)) +
        "\",\"sdmModulator\":\"" + modulation.name + "\",\"effectiveOrder\":" + std::to_string(order) +
        ",\"sdmDither\":\"" + modulation.dither + "\",\"sdmDitherLsb\":" +
        std::to_string(modulation.config.ditherLsb) + ",\"sdmCornerHz\":" +
        (modulation.config.family==rta::dsp::ModulatorFamily::Ec ? "null":std::to_string(modulation.config.cutoffHz));
}

DsdGain measure_dsd_gain(int fd, const WavFormat& wav, const rta::engine::PipelineConfig& config,
                         unsigned multiple, const std::function<bool()>& cancelled) {
    double peak = 0;
    const auto frames = stream_dsd_source(fd, wav, config, multiple,
        [&](const auto& planes, size_t start, size_t end) {
            for (const auto& plane : planes) {
                for (size_t n = start; n < end; ++n) {
                    if (!std::isfinite(plane[n])) throw std::runtime_error("DSD 调制前出现非有限样本");
                    peak = std::max(peak, std::abs(plane[n]));
                }
            }
        }, cancelled);
    const double db = rta::dsp::sdm_headroom_db_for_fs(peak, config.outRate);
    return {frames, peak, db, std::pow(10.0, db / 20.0)};
}

// The render thread retains input, gain lookahead, the JNI callbacks and the sink.
class DsdEncodeWorker {
public:
    DsdEncodeWorker() : thread_([this] { run(); }) {}
    ~DsdEncodeWorker() {
        {
            std::lock_guard lock(mutex_);
            stopping_ = true;
        }
        changed_.notify_one();
        thread_.join();
    }

    std::future<void> next(std::packaged_task<void()> task) {
        auto complete = task.get_future();
        {
            std::lock_guard lock(mutex_);
            work_ = std::move(task);
        }
        changed_.notify_one();
        return complete;
    }

private:
    void run() {
        std::unique_lock lock(mutex_);
        for (;;) {
            changed_.wait(lock, [&] { return stopping_ || work_.valid(); });
            if (stopping_) return;
            auto task = std::move(work_);
            lock.unlock();
            task();
            lock.lock();
        }
    }

    std::mutex mutex_;
    std::condition_variable changed_;
    std::packaged_task<void()> work_;
    bool stopping_ = false;
    std::thread thread_;
};

// Export and monitoring reuse the same SDM and MSB-first packer, with distinct gain policies.
template<typename Sink>
DsdStreamResult stream_dsd_bits(int fd, const WavFormat& wav, const rta::engine::PipelineConfig& config,
                    unsigned multiple, const double& gain, const rta::dsp::SdmConfig& sdm, Sink sink,
                    const std::function<bool()>& cancelled,
                    const std::function<void(const rta::dsp::PolyphaseResampler&)>& prepared = {},
                    uint64_t* input_frames_read = nullptr, DsdMonitorEnvelope* envelope = nullptr,
                    const StreamPcmInput* streamed = nullptr, uint64_t first_frame = 0,
                    rta::dsp::ParallelFor* channel_workers = nullptr,
                    const dsd_cpu_probe::PlaybackCores* cores = nullptr, uint64_t* simd_outputs = nullptr, uint64_t* overlapped_blocks = nullptr) {
    using Clock = std::chrono::steady_clock;
    const rta::dsp::SdmModulator prototype(sdm);
    if (prototype.effectiveOrder() != sdm.order)
        throw std::invalid_argument("调制器稳定性检查未通过：" + prototype.stepDownReason());
    std::array<rta::dsp::SdmModulator, 2> modulators{prototype, prototype};
    std::array<std::vector<uint8_t>, 2> packed;
    std::array<std::vector<double>, 2> scaled;
    const double ceiling = rta::dsp::sdm_target_peak(config.outRate);
    struct EncodeStats { double peak = 0; Clock::duration active{}; };
    const auto encode = [&](const auto& planes, size_t start, size_t end, double begin_gain, double end_gain) {
            const size_t count = end - start;
            if (!count) return EncodeStats{};
            const auto started = envelope ? Clock::now() : Clock::time_point{};
            std::array<double, 2> modulator_peaks{};
            const auto encode_channel = [&](size_t ch) {
                const dsd_cpu_probe::ScopedCore placement(cores ? cores->channel(ch) : -1);
                packed[ch].assign((count + 7) / 8, 0);
                if (channel_workers) scaled[ch].resize(count);
                for (size_t i = 0; i < count; ++i) {
                    const double factor = begin_gain == end_gain ? begin_gain :
                        std::lerp(begin_gain, end_gain, static_cast<double>(i) / count);
                    const auto sample = planes[ch][start + i] * factor;
                    if (!std::isfinite(sample) || std::abs(sample) > ceiling + 1e-12)
                        throw std::runtime_error("DSD 调制输入超出安全电平");
                    if (envelope) modulator_peaks[ch] = std::max(modulator_peaks[ch], std::abs(sample));
                    if (channel_workers) {
                        scaled[ch][i] = sample;
                    } else if (modulators[ch].process(sample) > 0.0) {
                        packed[ch][i / 8] |= static_cast<uint8_t>(1u << (7 - (i & 7)));
                    }
                }
                if (channel_workers)
                    modulators[ch].process_binary_packed(scaled[ch].data(), count, packed[ch].data(), 0);
                if (modulators[ch].overload()) throw std::runtime_error("检测到 DSD 调制过载");
            };
            if (channel_workers) channel_workers->run(wav.channels, encode_channel);
            else for (unsigned ch = 0; ch < wav.channels; ++ch) encode_channel(ch);
            return EncodeStats{std::max(modulator_peaks[0], modulator_peaks[1]),
                               envelope ? Clock::now() - started : Clock::duration{}};
    };

    const auto publish = [&](size_t count, const EncodeStats& stats) {
        if (!count) return;
        if (envelope) {
            envelope->modulator_peak = std::max(envelope->modulator_peak, stats.peak);
            envelope->modulation_time += stats.active;
        }
        sink(packed, count);
    };
    std::array<std::vector<double>, 2> pending, in_flight;
    size_t in_flight_count = 0;
    EncodeStats in_flight_stats{};
    std::future<void> finished;
    std::unique_ptr<DsdEncodeWorker> worker;
    if (cores && channel_workers && envelope && overlapped_blocks) {
        try { worker = std::make_unique<DsdEncodeWorker>(); }
        catch (const std::system_error&) { /* Use serial block scheduling when thread creation fails. */ }
    }
    const auto harvest = [&] {
        if (!finished.valid()) return;
        finished.get();
        check_cancelled(cancelled);
        publish(in_flight_count, in_flight_stats);
    };
    double current_gain = 0, pending_limit = 0;
    bool first = true;
    const auto flush = [&](double next_limit) {
        const auto count = pending[0].size();
        if (!count) return;
        // Every sample in this block uses a linear interpolation between two
        // gains <= its exact per-block limit. The right endpoint is also the
        // next block's first gain. A six dB/s release avoids pumping.
        const double release = std::min(envelope->baseline, current_gain *
            std::pow(10.0, (6.0 / 20.0) * double(count) / config.outRate));
        const double endpoint = std::min({pending_limit, next_limit, release});
        const double smallest = std::min(current_gain, endpoint);
        envelope->minimum_gain = std::min(envelope->minimum_gain, smallest);
        if (smallest < envelope->baseline) {
            ++envelope->protected_blocks;
            envelope->protected_frames += count;
        }
        if (worker) {
            harvest();
            in_flight.swap(pending);
            in_flight_count = count;
            finished = worker->next(std::packaged_task<void()>([&, count, begin_gain = current_gain, endpoint] {
                in_flight_stats = encode(in_flight, 0, count, begin_gain, endpoint);
            }));
            ++*overlapped_blocks;
        } else {
            publish(count, encode(pending, 0, count, current_gain, endpoint));
        }
        current_gain = endpoint;
    };

    const auto produced = stream_dsd_source(fd, wav, config, multiple,
        [&](const auto& planes, size_t start, size_t end) {
            if (!envelope) {
                publish(end - start, encode(planes, start, end, gain, gain));
                return;
            }
            if (start == end) return;
            auto started = Clock::now();
            double peak = 0;
            for (const auto& channel : planes)
                for (size_t i = start; i < end; ++i) {
                    if (!std::isfinite(channel[i])) throw std::runtime_error("DSD 试听插值样本无效");
                    peak = std::max(peak, std::abs(channel[i]));
                }
            envelope->input_peak = std::max(envelope->input_peak, peak);
            double limit = envelope->baseline;
            if (peak * limit > ceiling) {
                limit = std::nextafter(ceiling / peak, 0.0);
                ++envelope->triggered_blocks;
            }
            envelope->modulation_time += Clock::now() - started;
            if (first) {
                current_gain = limit;
                first = false;
            } else flush(limit);
            started = Clock::now();
            pending_limit = limit;
            for (unsigned ch = 0; ch < wav.channels; ++ch)
                pending[ch].assign(planes[ch].begin() + start, planes[ch].begin() + end);
            envelope->modulation_time += Clock::now() - started;
        }, cancelled, prepared, input_frames_read, envelope ? &envelope->source_fir_time : nullptr, streamed, first_frame, cores, simd_outputs, static_cast<bool>(worker));
    if (envelope) {
        check_cancelled(cancelled);
        flush(envelope->baseline);
        harvest();
    }
    return {produced, prototype.effectiveOrder()};
}

} // namespace

std::vector<const char*> supported_sdm_preset_names() {
    return supported_sdm_preset_names_for_level(64);
}

std::vector<const char*> supported_sdm_preset_names_for_source(uint32_t rate, unsigned multiple,
                                                              unsigned channels, unsigned stages) {
    if (!dsd_rate_flag(multiple) || (rate != 44100 && rate != 48000) ||
        channels < 1 || channels > 2 || stages > 2) return {};
    WavFormat source{};
    source.rate = rate;
    source.channels = channels;
    std::vector<const char*> names;
    for (const auto* name : preset_names()) {
        if (std::ranges::find(names, std::string_view(name)) != names.end()) continue;
        try {
            plan_dsd(source, rate * multiple, *dsd_filter(name), stages);
            names.push_back(name);
        } catch (const std::invalid_argument&) {
        } catch (const std::runtime_error&) {
        }
    }
    return names;
}

std::vector<const char*> supported_sdm_preset_names_for_level(unsigned multiple) {
    auto names = supported_sdm_preset_names_for_source(44100, multiple, 2, 0);
    const auto second = supported_sdm_preset_names_for_source(48000, multiple, 2, 0);
    std::erase_if(names, [&](std::string_view name) { return std::ranges::find(second, name) == second.end(); });
    return names;
}

std::vector<const char*> supported_sdm_modulator_names(unsigned multiple) {
    if (!dsd_rate_flag(multiple)) return {};
    if (multiple == 64) return {"dsd5", "ec5"};
    return {"dsd5", "ec5", "ec7"};
}

std::string sdm_filter_info(uint32_t rate, unsigned multiple, unsigned channels, unsigned bits,
                            std::string_view preset, unsigned stages) {
    if (!dsd_rate_flag(multiple) || (rate != 44100 && rate != 48000) || channels < 1 || channels > 2 ||
        (bits != 16 && bits != 24 && bits != 32) || stages > 2)
        throw std::invalid_argument("此 PCM 格式或 DSD 倍率无滤波计划");
    WavFormat input{};
    input.rate = rate;
    input.channels = channels;
    const auto* filter = dsd_filter(preset);
    const auto plan = plan_dsd(input, rate * multiple, *filter, stages);
    return "{\"ok\":true," + dsd_filter_identity(*filter) + "," +
           filter_fields({plan, 0, false}, 0, true, false) + "}";
}

std::string render_pcm_dsd_wire(int in, int out, unsigned multiple, const Effects& effects,
                                const DsdTranscodeMonitor& ring, const std::function<bool()>& cancelled,
                                const StreamPcmInput* streamed, uint64_t first, uint64_t end) {
    check_cancelled(cancelled);
    using Clock = std::chrono::steady_clock;
    const auto started = Clock::now();
    const rta::dsp::DesignCancelCallbackScope design_cancel(cancelled ? +[](const void* context) {
        return (*static_cast<const std::function<bool()>*>(context))();
    } : nullptr, &cancelled);
    const auto files = check_render_files(in, out);
    auto wav = streamed ? WavFormat{} : inspect_wav(in, files.size);
    if (streamed) {
        wav.rate = streamed->rate;
        wav.channels = streamed->channels;
        wav.bits = wav.valid_bits = streamed->bits;
        wav.frame_bytes = wav.channels * (wav.bits / 8);
        wav.frames = streamed->frames;
    }
    if (!end) end = wav.frames;
    if (streamed && (!streamed->read || (wav.bits != 16 && wav.bits != 24)))
        throw std::invalid_argument("Native DSD supports 16- or 24-bit FLAC");
    if (first >= end || end > wav.frames || !dsd_rate_flag(multiple) || wav.channels != 2 ||
        wav.valid_bits != wav.bits || (wav.rate != 44100 && wav.rate != 48000))
        throw std::invalid_argument("USB native DSD requires a valid stereo 44.1 or 48 kHz PCM range");
    wav.frames = end - first;
    const uint32_t dsd_rate = wav.rate * multiple;
    const auto exact = wav.frames * multiple;
    const auto words = exact / 32;
    if (ring.rate != dsd_rate / 32 || ring.bits != 32 || !ring.before_write || !ring.progress ||
        ring.start_frame >= words || !ring.ring_frames || ring.ring_frames > 16ULL * ring.rate)
        throw std::invalid_argument("Invalid native DSD ring plan");
    const auto active_eq = validate_dsd_effects(effects, wav);
    const auto modulation = dsd_modulation(effects, dsd_rate, multiple);
    const auto* preset = dsd_filter(effects.sdm_preset);
    const auto plan = plan_dsd(wav, dsd_rate, *preset, effects.stages);
    rta::engine::PipelineConfig config;
    config.outRate = dsd_rate;
    config.outBits = static_cast<int>(wav.bits);
    config.autoTaps = true;
    config.gpuResample = false;
    const bool use_packed = multiple >= 256 && ring.sdm_execution != "reference";
    config.nativeDsdPcmPhaseNeon = use_packed;
    rta::engine::apply_filter_preset(config, *preset);
    if (effects.stages) config.twoStage = effects.stages == 2;
    configure_signal_effects(config, effects, wav, active_eq);

    DsdMonitorEnvelope envelope(dsd_rate);
    auto format = wav;
    format.rate = ring.rate;
    format.bits = 32;
    format.frame_bytes = 8;
    uint64_t generated = 0, source_read = 0, first_source_read = 0, skip_to_start = ring.start_frame;
    std::string actual_filter;
    rta::dsp::ParallelFor channel_workers;
    uint64_t simd_outputs = 0, overlapped_blocks = 0;
    const dsd_cpu_probe::PlaybackCores cores(use_packed, true);
    const auto* placement = cores.enabled() ? &cores : nullptr;
    const auto facts = [&](const char* scope, uint64_t frames) {
        return "{\"ok\":true,\"scope\":\"" + std::string(scope) +
            "\",\"format\":\"DSD_U32_BE\",\"sourceFormat\":\"" + (streamed ? "FLAC" : "WAV") +
            "\",\"inputRate\":" + std::to_string(wav.rate) + ",\"inputBits\":" + std::to_string(wav.bits) +
            ",\"inputFrames\":" + std::to_string(wav.frames) + ",\"channels\":2,\"engineBits\":1,\"engineValidBits\":1" +
            ",\"rawDsdWire\":true,\"monitorAntiAliased\":false,\"monitorRate\":" + std::to_string(ring.rate) +
            ",\"monitorBits\":32,\"generatedDsdRate\":" + std::to_string(dsd_rate) +
            ",\"dsdLevel\":" + std::to_string(multiple) + ",\"generatedDsdFrames\":" + std::to_string(generated) +
            ",\"monitorStartFrame\":" + std::to_string(ring.start_frame) + ",\"outputFrames\":" + std::to_string(frames) +
            ",\"firstOutputSourceFrames\":" + std::to_string(first_source_read) +
            ",\"gainPolicy\":\"reference_headroom_linked_lookahead\",\"dsdMonitorGainDb\":" + std::to_string(envelope.baseline_db) +
            ",\"dsdMonitorTriggeredBlocks\":" + std::to_string(envelope.triggered_blocks) +
            ",\"targetRate\":" + std::to_string(dsd_rate) +
            ",\"inputSampleFormat\":\"" + (wav.floating ? (wav.bits == 32 ? "float32" : "float64") :
                (wav.bits == 16 ? "pcm16" : wav.bits == 24 ? "pcm24" : "pcm32")) +
            "\",\"dspSampleFormat\":\"float64\",\"integerQuantizationStages\":0" +
            ",\"elapsedMs\":" + std::to_string(std::chrono::duration<double, std::milli>(Clock::now() - started).count()) +
            ",\"sourceFirMs\":" + std::to_string(std::chrono::duration<double, std::milli>(envelope.source_fir_time).count()) +
            ",\"modulationMs\":" + std::to_string(std::chrono::duration<double, std::milli>(envelope.modulation_time).count()) +
            ",\"sdmExecution\":\"" + (use_packed ? "direct_packed" : "reference") + "\"" +
            ",\"pcmDsdCoreTargets\":[" + std::to_string(cores.channel(0)) + "," +
                std::to_string(cores.channel(1)) + "]" +
            ",\"overlappedInterpolationBlocks\":" + std::to_string(overlapped_blocks) +
            ",\"pcmDsdFirSimdOutputs\":" + std::to_string(simd_outputs) +
            ",\"modulationWorkerThreads\":" + std::to_string(1 + channel_workers.helper_count()) +
            ",\"backend\":\"cpu\",\"usedGpu\":false,\"gpuDispatchBlocks\":0" +
            ",\"requestedBackend\":\"" + (effects.pcm_backend == "adreno" ? "adreno" : effects.pcm_backend == "auto" ? "auto" : "cpu") +
            "\",\"gpuFallbackReason\":\"pcm_dsd_float_filter_cpu\"," + dsd_filter_identity(*preset) + "," +
            actual_filter + "," + dsd_modulation_fields(modulation, modulation.config.order) + "}";
    };
    auto last_snapshot = std::chrono::steady_clock::time_point{};
    WavWriter writer(out, format, ring.rate, [&](uint64_t frames) {
        const auto now = std::chrono::steady_clock::now();
        if (!first_source_read) {
            first_source_read = source_read;
            last_snapshot = now;
            if (ring.initial) ring.initial(facts("first", frames - ring.start_frame));
        } else if (ring.initial && now - last_snapshot >= std::chrono::seconds(1)) {
            last_snapshot = now;
            ring.initial(facts("running", frames - ring.start_frame));
        }
        ring.progress(frames);
    }, &ring, true);
    DsdWirePacker packer;
    std::vector<uint8_t> wire;
    stream_dsd_bits(in, wav, config, multiple, envelope.baseline, modulation.config,
        [&](const auto& packed, size_t count) {
            count = static_cast<size_t>(std::min<uint64_t>(count, exact - generated));
            if (!count) return;
            packer.append(packed, count, wire);
            generated += count;
            const auto words_written = wire.size() / 8;
            const auto skip = static_cast<size_t>(std::min<uint64_t>(skip_to_start, words_written));
            skip_to_start -= skip;
            if (words_written > skip)
                writer.append_bytes(wire.data() + skip * 8, (words_written - skip) * 8);
        }, cancelled, [&](const auto& prepared) {
            actual_filter = filter_fields({plan, static_cast<unsigned>(config.taps), false},
                                         0, false, false, &prepared);
        }, &source_read, &envelope, streamed, first, use_packed ? &channel_workers : nullptr, placement, &simd_outputs, &overlapped_blocks);
    check_cancelled(cancelled);
    packer.finish(wire);
    writer.finish();
    if (!wire.empty() || skip_to_start || generated != exact || writer.frames() != words)
        throw std::runtime_error("Native DSD word count does not match the PCM range");
    return facts("final", writer.frames() - ring.start_frame);
}

std::string render_dsd_monitor(int input_fd, int output_fd, unsigned multiple, uint32_t monitor_rate,
                              const Effects& effects, const std::function<bool()>& cancelled,
                              const std::function<void(uint64_t)>& progress,
                              const std::function<void(uint64_t)>& /*legacy_peak_progress*/,
                              const InitialFacts& initial_facts) try {
    check_cancelled(cancelled);
    std::lock_guard lock(render_mutex);
    using Clock = std::chrono::steady_clock;
    const auto began = Clock::now();
    check_cancelled(cancelled);
    const rta::dsp::DesignCancelCallbackScope design_cancel(cancelled ? +[](const void* context) {
        return (*static_cast<const std::function<bool()>*>(context))();
    } : nullptr, &cancelled);
    const auto wav = inspect_wav(input_fd, check_render_files(input_fd, output_fd).size);
    if (!dsd_rate_flag(multiple) || (wav.rate != 44100 && wav.rate != 48000) ||
        wav.channels > 2 || wav.valid_bits != wav.bits)
        throw std::invalid_argument("DSD 试听需要 44.1 或 48 kHz 的单/双声道整数 PCM");
    if (!monitor_rate || monitor_rate > wav.rate * 8 || monitor_rate < 8000 ||
        (wav.rate * 8) % monitor_rate != 0 || (wav.rate * multiple) % monitor_rate != 0)
        throw std::invalid_argument("请选择同采样率族的 DSD 转 PCM 监听档");
    const auto active_eq = validate_dsd_effects(effects, wav);
    const unsigned out_bits = effects.output_bits ? effects.output_bits : 24;
    if (out_bits != 16 && out_bits != 24 && out_bits != 32)
        throw std::invalid_argument("监听 PCM 仅支持 16、24 或 32 位");
    const uint32_t dsd_rate = wav.rate * multiple;
    const auto modulation = dsd_modulation(effects, dsd_rate, multiple);
    const uint32_t decode_rate = std::max(monitor_rate, wav.rate * 4);
    const auto* preset = dsd_filter(effects.sdm_preset);
    const auto plan = plan_dsd(wav, dsd_rate, *preset, effects.stages);
    const auto ending = planned_end(plan, dsd_rate);
    const auto crossfeed_tail = effects.crossfeed == "off" ? 0 :
        rta::dsp::Crossfeed({true, effects.cutoff(), effects.level()}, wav.rate).tail_frames();
    const uint64_t dsd_limit = (wav.frames + crossfeed_tail) * multiple + static_cast<uint64_t>(std::ceil(ending.tail));
    const auto divisor = dsd_rate / monitor_rate;
    WavFormat output = wav;
    output.rate = monitor_rate;
    output.bits = out_bits;
    output.frame_bytes = wav.channels * (out_bits / 8);
    if ((dsd_limit + divisor - 1) / divisor * output.frame_bytes > UINT32_MAX - 37u)
        throw std::runtime_error("DSD 监听 PCM 超过 WAV 的 4 GiB 容量");
    uint64_t source_frames_read = 0, first_output_source_frames = 0;
    DsdMonitorEnvelope envelope(dsd_rate);
    std::string actual_filter;
    WavWriter writer(output_fd, output, monitor_rate, [&](uint64_t frames) {
        if (!first_output_source_frames) {
            first_output_source_frames = source_frames_read;
            if (initial_facts) initial_facts("{\"ok\":true,\"inputRate\":" + std::to_string(wav.rate) +
                ",\"inputBits\":" + std::to_string(wav.bits) + ",\"channels\":" + std::to_string(wav.channels) +
                ",\"inputFrames\":" + std::to_string(wav.frames) + ",\"outputRate\":" + std::to_string(monitor_rate) +
                ",\"targetRate\":0,\"monitorRate\":" + std::to_string(monitor_rate) +
                ",\"bits\":" + std::to_string(out_bits) + ",\"monitorBits\":" + std::to_string(out_bits) +
                ",\"engineBits\":1,\"engineValidBits\":1,\"generatedDsdRate\":" + std::to_string(dsd_rate) +
                ",\"monitorAntiAliased\":true,\"dsdLevel\":" + std::to_string(multiple) +
                ",\"gainPolicy\":\"reference_headroom_linked_lookahead\",\"dsdMonitorGainDb\":" + std::to_string(envelope.baseline_db) +
                "," + dsd_filter_identity(*preset) + "," + actual_filter + "," +
                dsd_modulation_fields(modulation, modulation.config.order) + "}");
        }
        if (progress) progress(frames);
    });
    std::unique_ptr<MonitorPcm> listener;
    if (decode_rate != monitor_rate) listener = std::make_unique<MonitorPcm>(writer, output, decode_rate);

    rta::engine::PipelineConfig config;
    config.outRate = dsd_rate;
    config.outBits = static_cast<int>(wav.bits);
    config.autoTaps = true;
    config.gpuResample = false;
    rta::engine::apply_filter_preset(config, *preset);
    if (effects.stages) config.twoStage = effects.stages == 2;
    configure_signal_effects(config, effects, wav, active_eq);
    Clock::duration extract_time{};
    const auto fir = rta::dsp::conversion_integrator(rta::dsp::IntegratorKind::Fir,
        rta::dsp::DsdConversion::Narrow, dsd_rate, decode_rate, 120.0, true);
    std::array<rta::dsp::DsdDecimator, 2> decimators{rta::dsp::DsdDecimator(fir), rta::dsp::DsdDecimator(fir)};
    const auto decode_divisor = dsd_rate / decode_rate;
    const size_t decode_delay = static_cast<size_t>(std::llround(decimators[0].latencyInputBits() / decode_divisor));
    size_t discard = decode_delay;
    uint64_t decoded_frames = 0;
    std::array<std::vector<double>, 2> decoded;
    const auto publish = [&](uint64_t wanted) {
        const size_t skip = std::min(discard, decoded[0].size());
        discard -= skip;
        const auto count = static_cast<size_t>(std::min<uint64_t>(wanted - decoded_frames, decoded[0].size() - skip));
        if (!count) return;
        const int bits = listener ? 32 : static_cast<int>(out_bits);
        rta::audio::AudioBuffer block{decode_rate, static_cast<int>(wav.channels), bits, false, {}};
        block.raw.resize(count * wav.channels);
        const double* planes[] = {decoded[0].data() + skip,
            wav.channels > 1 ? decoded[1].data() + skip : nullptr};
        rta::dsp::pack_pcm_planes(planes, block.channels, count, bits, block.raw.data());
        if (listener) listener->append(block, count);
        else writer.append(block, count);
        decoded_frames += count;
    };
    const auto stream = stream_dsd_bits(input_fd, wav, config, multiple, envelope.baseline, modulation.config,
        [&](const auto& packed, size_t count) {
            const auto start = Clock::now();
            for (unsigned ch = 0; ch < wav.channels; ++ch) {
                decoded[ch].clear();
                decimators[ch].process_bits(packed[ch].data(), count, decoded[ch]);
            }
            extract_time += Clock::now() - start;
            publish(UINT64_MAX);
        }, cancelled, [&](const rta::dsp::PolyphaseResampler& prepared) {
            actual_filter = filter_fields({plan, static_cast<unsigned>(config.taps), false},
                                          0, false, false, &prepared);
        }, &source_frames_read, &envelope);
    check_cancelled(cancelled);
    const auto wanted = (stream.frames + decode_divisor - 1) / decode_divisor;
    const auto drain_start = Clock::now();
    for (unsigned ch = 0; ch < wav.channels; ++ch) {
        decoded[ch].clear();
        decimators[ch].process_zeros(static_cast<size_t>(std::ceil(decimators[ch].latencyInputBits())) +
                                     decode_divisor, decoded[ch]);
    }
    extract_time += Clock::now() - drain_start;
    publish(wanted);
    if (decoded_frames != wanted || discard) throw std::runtime_error("DSD 监听 FIR 尾部不完整");
    if (listener) listener->finish();
    writer.finish();
    const double total_ms = std::chrono::duration<double, std::milli>(Clock::now() - began).count();
    const double source_fir_ms = std::chrono::duration<double, std::milli>(envelope.source_fir_time).count();
    const double modulation_ms = std::chrono::duration<double, std::milli>(envelope.modulation_time).count();
    const double extract_ms = std::chrono::duration<double, std::milli>(extract_time).count();
    return "{\"ok\":true,\"format\":\"WAV\",\"sourceFormat\":\"PCM\",\"inputRate\":" +
           std::to_string(wav.rate) + ",\"inputFrames\":" + std::to_string(wav.frames) +
           ",\"outputRate\":" + std::to_string(monitor_rate) +
           ",\"monitorRate\":" + std::to_string(monitor_rate) +
           ",\"targetRate\":0,\"generatedDsdRate\":" + std::to_string(dsd_rate) +
           ",\"dsdLevel\":" + std::to_string(multiple) + ",\"generatedDsdFrames\":" + std::to_string(stream.frames) +
           ",\"channels\":" + std::to_string(wav.channels) + ",\"bits\":" + std::to_string(out_bits) +
           ",\"engineBits\":1,\"engineValidBits\":1,\"monitorBits\":" + std::to_string(out_bits) +
           ",\"outputFrames\":" + std::to_string(writer.frames()) +
           ",\"monitorAntiAliased\":true,\"gainPolicy\":\"reference_headroom_linked_lookahead\",\"dsdMonitorGainDb\":" + std::to_string(envelope.baseline_db) +
           ",\"dsdMonitorPeakLinear\":" + std::to_string(envelope.input_peak) +
           ",\"dsdMonitorModulatorPeakLinear\":" + std::to_string(envelope.modulator_peak) +
           ",\"dsdMonitorTargetPeakLinear\":" + std::to_string(rta::dsp::sdm_target_peak(dsd_rate)) +
           ",\"dsdMonitorExtraAttenuationDb\":" + std::to_string(20 * std::log10(envelope.baseline / envelope.minimum_gain)) +
           ",\"dsdMonitorTriggeredBlocks\":" + std::to_string(envelope.triggered_blocks) +
           ",\"dsdMonitorProtectedBlocks\":" + std::to_string(envelope.protected_blocks) +
           ",\"dsdMonitorProtectedSamples\":" + std::to_string(envelope.protected_frames) +
           ",\"dsdMonitorTotalMs\":" + std::to_string(total_ms) +
           ",\"dsdMonitorSourceFirMs\":" + std::to_string(source_fir_ms) +
           ",\"dsdMonitorModulationMs\":" + std::to_string(modulation_ms) +
           ",\"dsdMonitorExtractMs\":" + std::to_string(extract_ms) +
           ",\"dsdMonitorOtherMs\":" + std::to_string(std::max(0.0, total_ms - source_fir_ms - modulation_ms - extract_ms)) +
           ",\"dsdMonitorFirstOutputSourceFrames\":" + std::to_string(first_output_source_frames) +
           ",\"dsdMonitorDecimatorDelayFrames\":" + std::to_string(decode_delay) +
           ",\"dsdMonitorDecodeRate\":" + std::to_string(decode_rate) +
           ",\"dsdMonitorMatchesExportProfile\":false," + dsd_modulation_fields(modulation, stream.order) +
           "," + dsd_filter_identity(*preset) + ",\"eqBands\":" + std::to_string(active_eq) +
           ",\"headphonePreampDb\":" + std::to_string(effects.headphone_preamp_db) +
           ",\"appliedVolumeDb\":" + std::to_string(config.volumeDb) + "," + actual_filter + "}";
} catch (const rta::dsp::DesignCancelled&) {
    throw RenderInterrupted();
}

std::string render_dsd64(int input_fd, int output_fd, const std::function<bool()>& cancelled) {
    return render_dsd(input_fd, output_fd, 64, cancelled);
}

unsigned supported_dsd_export_mask(uint32_t input_rate, unsigned channels) {
    return (input_rate == 44100 || input_rate == 48000) && (channels == 1 || channels == 2) ? 0x1f : 0u;
}

std::string render_dsd(int input_fd, int output_fd, unsigned multiple, const std::function<bool()>& cancelled,
                       std::string_view sdm_preset, const Effects& effects) try {
    check_cancelled(cancelled);
    const rta::dsp::DesignCancelCallbackScope design_cancel(cancelled ? +[](const void* context) {
        return (*static_cast<const std::function<bool()>*>(context))();
    } : nullptr, &cancelled);
    std::lock_guard lock(render_mutex);
    check_cancelled(cancelled);
    const auto started = std::chrono::steady_clock::now();
    const auto input_file = check_render_files(input_fd, output_fd);
    const auto wav = inspect_wav(input_fd, input_file.size);
    if (!(supported_dsd_export_mask(wav.rate, wav.channels) & dsd_rate_flag(multiple)) || wav.valid_bits != wav.bits)
        throw std::invalid_argument("该倍率需要已验证的 44.1 或 48 kHz 单声道或双声道整数 PCM 源");
    const auto active_eq = validate_dsd_effects(effects, wav);
    const uint32_t dsd_rate = wav.rate * multiple;
    const auto modulation = dsd_modulation(effects, dsd_rate, multiple);
    const auto* preset = dsd_filter(sdm_preset);
    const auto plan = plan_dsd(wav, dsd_rate, *preset, effects.stages);
    rta::engine::PipelineConfig config;
    config.outRate = dsd_rate;
    config.outBits = static_cast<int>(wav.bits);
    config.autoTaps = true;
    config.gpuResample = false;
    rta::engine::apply_filter_preset(config, *preset);
    if (effects.stages) config.twoStage = effects.stages == 2;
    configure_signal_effects(config, effects, wav, active_eq);

    const auto gain = measure_dsd_gain(input_fd, wav, config, multiple, cancelled);
    if (config.peq) config.peq->reset_state();
    DsfWriter writer(output_fd, dsd_rate, wav.channels);
    std::string actual_filter;
    const auto stream = stream_dsd_bits(input_fd, wav, config, multiple, gain.linear, modulation.config,
        [&](const auto& packed, size_t count) {
            for (size_t i = 0; i < count; ++i) {
                std::array<bool, 2> bits{};
                for (unsigned ch = 0; ch < wav.channels; ++ch)
                    bits[ch] = (packed[ch][i / 8] & (1u << (7 - (i & 7)))) != 0;
                writer.append(bits);
            }
        }, cancelled, [&](const rta::dsp::PolyphaseResampler& prepared) {
            actual_filter = filter_fields({plan, static_cast<unsigned>(config.taps), false},
                                          0, false, false, &prepared);
        });
    if (stream.frames != gain.frames) throw std::runtime_error("DSD 两遍读取的帧数不一致");
    check_cancelled(cancelled);
    writer.finish(gain.frames);
    const auto elapsed_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count();
    return "{\"ok\":true,\"format\":\"DSF\",\"dsdRate\":" + std::to_string(dsd_rate) +
           ",\"dsdLevel\":" + std::to_string(multiple) + ",\"fileBytes\":" + std::to_string(writer.bytes()) +
           ",\"inputRate\":" + std::to_string(wav.rate) + ",\"outputRate\":" + std::to_string(dsd_rate) +
           ",\"channels\":" + std::to_string(wav.channels) + ",\"inputBits\":" + std::to_string(wav.bits) +
           ",\"inputFrames\":" + std::to_string(wav.frames) + ",\"outputFrames\":" + std::to_string(gain.frames) +
           "," + actual_filter + ",\"filter\":\"" + preset->name + "\"," + dsd_filter_identity(*preset) + "," +
           dsd_modulation_fields(modulation, stream.order) +
           ",\"eqBands\":" + std::to_string(active_eq) + ",\"appliedVolumeDb\":" + std::to_string(config.volumeDb) +
           ",\"headphonePreampDb\":" + std::to_string(effects.headphone_preamp_db) +
           ",\"elapsedMs\":" + std::to_string(elapsed_ms) +
           ",\"overloadCount\":0,\"peakLinear\":" + std::to_string(gain.peak) +
           ",\"headroomDb\":" + std::to_string(gain.decibels) + "}";
} catch (const rta::dsp::DesignCancelled&) {
    throw RenderInterrupted();
}

namespace {

// Lazily build a sparse, monotone index. A seek skips compressed frames
// without decoding them; retain only the one frame intersecting a block.
struct DstFrames {
    uint64_t next=0, end=0, cached=UINT64_MAX;
    uint32_t frames=0;
    struct Entry {uint64_t pos;uint32_t size;};
    std::vector<Entry> entries;
    std::vector<uint8_t> decoded;

    void scan_one(int fd){
        using namespace rta::audio::dsd_detail;
        uint8_t h[12];
        if(end-next<12)throw std::runtime_error("DST 帧数少于声明的时长");
        read_at(fd,next,h,12);
        auto length=rdb64(h+4);
        next+=12;
        if(length>end-next || (length&1)>end-next-length)throw std::runtime_error("DST 帧已被截断");
        if(std::memcmp(h,"FRTE",4)==0){
            if(frames || length!=6)throw std::runtime_error("DST 帧率信息有误");
            read_at(fd,next,h,6);frames=rdb32(h);
            if(!frames || frames>2000000 || rdb16(h+4)!=75)throw std::runtime_error("DST 帧率或长度不受支持");
        } else if(std::memcmp(h,"DSTF",4)==0){
            if(!frames || !length || length>65536 || entries.size()>=frames)throw std::runtime_error("DST 帧序列无效");
            entries.push_back({next,uint32_t(length)});
        }
        next+=length+(length&1);
    }

    void read(int fd,uint64_t byte,size_t count,unsigned channels,uint8_t* out,
              const std::function<bool()>& cancelled){
        while(count){
            uint64_t index=byte/4704;
            if(index>=frames)throw std::runtime_error("DST 读取位置越界");
            if(index!=cached){
                while(index>=entries.size() || (index==frames-1 && next<end)){
                    check_cancelled(cancelled);scan_one(fd);
                }
                auto entry=entries[index];
                std::vector<uint8_t> encoded(entry.size);
                read_at(fd,entry.pos,encoded.data(),encoded.size());
                decoded=rta::audio::dst::decode(encoded,channels,4704);
                if(decoded.size()!=4704*channels)throw std::runtime_error("DST 解码长度不正确");
                cached=index;
            }
            size_t take=std::min<size_t>(count,4704-byte%4704);
            std::memcpy(out,decoded.data()+byte%4704*channels,take*channels);
            byte+=take;out+=take*channels;count-=take;
        }
    }
};

struct DsdLayout {
    bool dst_marker=false;
    std::shared_ptr<DstFrames> dst;
    void read_dff(int fd,uint64_t byte,size_t count,uint8_t* data,const std::function<bool()>& cancel) const {
        if(dst)dst->read(fd,byte,count,channels,data,cancel);
        else read_at(fd,offset+byte*channels,data,count*channels);
    }
    bool dsf = false;
    bool lsb_first = false;
    uint32_t rate = 0, channels = 0, block = 4096, pcm_rate = 0, level = 0;
    uint64_t bits = 0, offset = 0, data_bytes = 0;
    bool padded = false;
};

bool is_tag(const uint8_t* bytes, const char* tag) { return std::memcmp(bytes, tag, 4) == 0; }

DsdLayout inspect_dsf(int fd, uint64_t file_size) {
    using namespace rta::audio::dsd_detail;
    DsdLayout layout;
    layout.dsf = true;
    std::array<uint8_t, 40> bytes{};
    read_at(fd, 0, bytes.data(), 28);
    const auto declared_size = rdl64(bytes.data() + 12);
    if (rdl64(bytes.data() + 4) != 28 || declared_size < 92 || declared_size > file_size)
        throw std::runtime_error("DSF 头部或文件大小异常");
    bool have_fmt = false;
    uint64_t pos = 28;
    for (unsigned chunk = 0; chunk < 128 && pos + 12 <= declared_size; ++chunk) {
        read_at(fd, pos, bytes.data(), 12);
        const uint64_t length = rdl64(bytes.data() + 4);
        if (length < 12 || length > declared_size - pos) throw std::runtime_error("DSF 数据块截断");
        if (is_tag(bytes.data(), "fmt ")) {
            if (have_fmt || length < 52) throw std::runtime_error("DSF 格式块异常");
            read_at(fd, pos + 12, bytes.data(), 40);
            const auto order = rdl32(bytes.data() + 20);
            if (rdl32(bytes.data()) != 1 || rdl32(bytes.data() + 4) != 0 || (order != 1 && order != 8))
                throw std::runtime_error("仅支持标准未压缩的 1-bit DSF");
            layout.lsb_first = order == 1;
            layout.channels = rdl32(bytes.data() + 12);
            layout.rate = rdl32(bytes.data() + 16);
            layout.bits = rdl64(bytes.data() + 24);
            layout.block = rdl32(bytes.data() + 32);
            have_fmt = true;
        } else if (is_tag(bytes.data(), "data")) {
            layout.offset = pos + 12;
            layout.data_bytes = length - 12;
            break;
        }
        pos += length;
    }
    if (!have_fmt || !layout.offset || !layout.channels || layout.channels > 2 ||
        !layout.block || layout.block > (1u << 20) || layout.bits < 16 ||
        layout.bits > (layout.data_bytes / layout.channels) * 8)
        throw std::runtime_error("DSF 缺少数据或声道、块长、帧数异常");
    const uint64_t per_channel = (layout.bits + 7) / 8;
    const uint64_t padded = ((per_channel + layout.block - 1) / layout.block) *
                            layout.block * layout.channels;
    layout.padded = layout.data_bytes >= padded;
    if (!layout.padded && layout.data_bytes != per_channel * layout.channels)
        throw std::runtime_error("DSF 最后一个声道数据块未读全");
    return layout;
}

void parse_dff_properties(int fd, uint64_t start, uint64_t end,
                          DsdLayout& layout, bool& uncompressed) {
    using namespace rta::audio::dsd_detail;
    std::array<uint8_t, 12> bytes{};
    if (end - start < 4) throw std::runtime_error("DFF 缺少声音属性块");
    read_at(fd, start, bytes.data(), 4);
    if (!is_tag(bytes.data(), "SND ")) throw std::runtime_error("DFF 声音属性无效");
    unsigned chunks = 0;
    for (uint64_t pos = start + 4; pos + 12 <= end;) {
        if (++chunks > 4096) throw std::runtime_error("DFF 声音属性块过多");
        read_at(fd, pos, bytes.data(), 12);
        const uint64_t length = rdb64(bytes.data() + 4);
        const uint64_t body = pos + 12;
        if (length > end - body) throw std::runtime_error("DFF 声音属性被截断");
        if (is_tag(bytes.data(), "FS  ") && length >= 4) {
            read_at(fd, body, bytes.data(), 4);
            layout.rate = rdb32(bytes.data());
        } else if (is_tag(bytes.data(), "CHNL") && length >= 2) {
            read_at(fd, body, bytes.data(), 2);
            layout.channels = rdb16(bytes.data());
        } else if (is_tag(bytes.data(), "CMPR") && length >= 4) {
            read_at(fd, body, bytes.data(), 4);
            if (uncompressed || layout.dst_marker)throw std::runtime_error("DFF 重复声明压缩格式");
            uncompressed=is_tag(bytes.data(),"DSD ");
            layout.dst_marker=is_tag(bytes.data(),"DST ");
            if(!uncompressed&&!layout.dst_marker)throw std::runtime_error("未知 DFF 压缩格式");
        }
        pos = body + length + (length & 1);
    }
}

DsdLayout inspect_dff(int fd, uint64_t file_size) {
    using namespace rta::audio::dsd_detail;
    std::array<uint8_t, 16> bytes{};
    read_at(fd, 0, bytes.data(), 16);
    const auto form_size = rdb64(bytes.data() + 4);
    if (form_size > file_size - 12 || form_size < 4) throw std::runtime_error("DFF 容器被截断");
    if (!is_tag(bytes.data() + 12, "DSD ")) throw std::runtime_error("DFF 文件头无效");
    const uint64_t end = 12 + form_size;
    DsdLayout layout;
    bool uncompressed = false;
    uint64_t pos = 16;
    for (unsigned chunk = 0; chunk < 65536 && pos + 12 <= end; ++chunk) {
        read_at(fd, pos, bytes.data(), 12);
        const auto length = rdb64(bytes.data() + 4);
        const uint64_t body = pos + 12;
        if (length > end - body) throw std::runtime_error("DFF 数据块截断");
        if (is_tag(bytes.data(), "PROP")) {
            parse_dff_properties(fd, body, body + length, layout, uncompressed);
        } else if (is_tag(bytes.data(), "DSD ")) {
            if (layout.offset) throw std::runtime_error("DFF 包含多个 DSD 数据块");
            layout.offset = body;
            layout.data_bytes = length;
        } else if (is_tag(bytes.data(), "DST ")) {
            if(layout.dst)throw std::runtime_error("多个 DST 容器");
            layout.dst=std::make_shared<DstFrames>();
            layout.dst->next=body;
            layout.dst->end=body+length;
            for(int i=0;!layout.dst->frames && i<4096;i++)layout.dst->scan_one(fd);
        }
        pos = body + length + (length & 1);
    }
    if(layout.dst){
        if(pos!=end || !layout.dst_marker || !layout.dst->frames || layout.offset ||
            layout.rate!=2822400 || !layout.channels || layout.channels>6)
            throw std::runtime_error("DST DFF 需要有效的 1 至 6 声道 DSD64");
        layout.bits=uint64_t(layout.dst->frames)*37632;
        layout.data_bytes=layout.bits/8*layout.channels;
        return layout;
    }
    if (pos < end || !uncompressed || !layout.offset || !layout.channels || layout.channels > 6)
        throw std::runtime_error("DFF 缺少未压缩数据或有效声道信息");
    if (layout.data_bytes % layout.channels) throw std::runtime_error("DFF 数据未按声道对齐");
    layout.bits = layout.data_bytes / layout.channels * 8;
    if (layout.bits < 16) throw std::runtime_error("DFF 数据块过短");
    return layout;
}

DsdLayout inspect_dsd(int fd, uint64_t size) {
    if (size < 4) return {};
    uint8_t magic[4];
    read_at(fd, 0, magic, sizeof(magic));
    DsdLayout layout;
    if (is_tag(magic, "DSD ")) layout = inspect_dsf(fd, size);
    else if (is_tag(magic, "FRM8") && size >= 16) layout = inspect_dff(fd, size);
    else return layout;
    for (const auto base : {44100u, 48000u}) {
        if (layout.rate % base == 0 && dsd_rate_flag(layout.rate / base)) layout.level = layout.rate / base;
    }
    if (!layout.level) throw std::invalid_argument("DSD 源的位率不是已验证的 DSD64–1024 标准档");
    // Matches the RLPlayer 3.4.0 native desktop decoder (audio_loader.h).
    const uint32_t family_base = layout.rate / layout.level;
    layout.pcm_rate = std::min(layout.rate / 16u, family_base * 16u);
    if (layout.rate % layout.pcm_rate)
        throw std::invalid_argument("该 DSD 位率无法按 RLPlayer 3.4.0 规则整数抽取为 PCM");
    return layout;
}

std::string dsd_result(const DsdLayout& layout, uint64_t frames) {
    return std::string("{\"ok\":true,\"dstCompressed\":") + (layout.dst?"true":"false") + ",\"sourceFormat\":\"" + (layout.dsf ? "DSF" : "DFF") +
           "\",\"sourceDsdRate\":" + std::to_string(layout.rate) +
           ",\"sourceDsdLevel\":" + std::to_string(layout.level) +
           ",\"sourceDsdFrames\":" + std::to_string(layout.bits) +
           ",\"decodedPcmRate\":" + std::to_string(layout.pcm_rate) +
           ",\"channels\":" + std::to_string(layout.channels) +
           ",\"bits\":32,\"outputFrames\":" + std::to_string(frames) + "}";
}

uint64_t dsd_pcm_frames(const DsdLayout& layout) {
    // The PC offline two-stage FIR emits at phase zero, including a partial
    // final decimation group. Follow the offline exporter frame count.
    const auto ratio = layout.rate / layout.pcm_rate;
    return (layout.bits + ratio - 1) / ratio;
}

} // namespace

std::string probe_dsd(int input_fd) {
    const auto layout = inspect_dsd(input_fd, file_info(input_fd).size);
    return layout.rate ? dsd_result(layout, dsd_pcm_frames(layout)) : "";
}

StreamPcmInput streaming_dsd_pcm(int fd, const std::function<bool()>& cancelled) {
    struct Reader {
        const int fd;
        const DsdLayout layout;
        const uint64_t frames;
        const unsigned decimation;
        const std::function<bool()> cancelled;
        std::vector<rta::dsp::DsdDecimator> filters;
        std::vector<uint8_t> packed, interleaved;
        std::vector<std::vector<double>> planes;
        rta::audio::AudioBuffer chunk;
        uint64_t byte_cursor = 0;
        uint64_t next_frame = UINT64_MAX;
        size_t used = 0;

        Reader(int fd, DsdLayout layout, const std::function<bool()>& cancelled)
            : fd(fd), layout(layout), frames(dsd_pcm_frames(layout)), decimation(layout.rate / layout.pcm_rate),
              cancelled(cancelled), packed(layout.block), interleaved(layout.dsf ? 0 : layout.block * layout.channels),
              planes(layout.channels) {
            const auto config = rta::dsp::conversion_integrator(rta::dsp::IntegratorKind::Fir,
                rta::dsp::DsdConversion::Narrow, layout.rate, layout.pcm_rate, 120.0, true);
            filters.reserve(layout.channels);
            for (unsigned ch = 0; ch < layout.channels; ++ch) filters.emplace_back(config);
            chunk.rate = layout.pcm_rate;
            chunk.channels = static_cast<int>(layout.channels);
            chunk.bits = 32;
        }

        void refill() {
            check_cancelled(cancelled);
            const uint64_t length = (layout.bits + 7) / 8;
            if (byte_cursor >= length) throw std::runtime_error("DSD PCM stream ended before the declared frame count");
            const auto count = static_cast<size_t>(std::min<uint64_t>(layout.block, length - byte_cursor));
            const auto nbits = static_cast<size_t>(std::min<uint64_t>(count * 8, layout.bits - byte_cursor * 8));
            const uint64_t base = layout.offset + byte_cursor * layout.channels;
            if (!layout.dsf) layout.read_dff(fd,byte_cursor,count,interleaved.data(),cancelled);
            for (unsigned ch = 0; ch < layout.channels; ++ch) {
                if (layout.dsf) {
                    read_at(fd, base + ch * (layout.padded ? layout.block : count), packed.data(), count);
                    if (layout.lsb_first)
                        for (size_t i = 0; i < count; ++i) packed[i] = rta::audio::dsd_detail::reverse_bits8(packed[i]);
                } else {
                    for (size_t i = 0; i < count; ++i) packed[i] = interleaved[i * layout.channels + ch];
                }
                planes[ch].clear();
                filters[ch].process_bits(packed.data(), nbits, planes[ch]);
                if (planes[ch].size() != planes[0].size()) throw std::runtime_error("DSD channel frame counts disagree");
            }
            chunk.raw.resize(planes[0].size() * layout.channels);
            for (size_t index = 0; index < planes[0].size(); ++index)
                for (unsigned ch = 0; ch < layout.channels; ++ch) chunk.setSample(index, ch, planes[ch][index]);
            byte_cursor += count;
            used = 0;
        }

        void seek(uint64_t first) {
            const uint64_t bit = first * decimation;
            const uint64_t history = filters[0].tailInputBits();
            const uint64_t lattice = std::lcm<uint64_t>(layout.block * 8, decimation);
            const uint64_t from = (bit > history ? bit - history : 0) / lattice * lattice;
            for (auto& filter : filters) filter.reset();
            byte_cursor = from / 8;
            chunk.raw.clear();
            used = 0;
            for (uint64_t discard = first - from / decimation; discard;) {
                if (used == chunk.frames()) refill();
                const size_t skip = static_cast<size_t>(std::min<uint64_t>(discard, chunk.frames() - used));
                used += skip;
                discard -= skip;
            }
        }

        void read(uint64_t first, size_t count, std::vector<int32_t>& output) {
            if (first >= frames || count > frames - first) throw std::invalid_argument("Invalid DSD PCM sample span");
            if (first != next_frame) seek(first);
            output.resize(count * layout.channels);
            for (size_t copied = 0; copied < count;) {
                if (used == chunk.frames()) refill();
                const auto take = std::min(count - copied, chunk.frames() - used);
                std::copy_n(chunk.raw.begin() + used * layout.channels, take * layout.channels,
                            output.begin() + copied * layout.channels);
                used += take;
                copied += take;
            }
            next_frame = first + count;
        }
    };
    const auto layout = inspect_dsd(fd, file_info(fd).size);
    if (!layout.rate) throw std::invalid_argument("无法识别为 DSF 或 DFF");
    const auto source = std::make_shared<Reader>(fd, layout, cancelled);
    return {layout.pcm_rate, layout.channels, 32, source->frames,
            [source](uint64_t first, size_t count, auto& output) { source->read(first, count, output); }, true};
}

std::string stream_dsd_wire(int in, int out, const DsdTranscodeMonitor& ring,
                            const std::function<bool()>& cancelled) {
    check_cancelled(cancelled);
    const auto layout = inspect_dsd(in, check_render_files(in, out).size);
    const auto words = (layout.bits + 31) / 32;
    if (layout.channels != 2 || ring.rate != layout.rate / 32 || ring.bits != 32 ||
        ring.start_frame >= words || !ring.ring_frames || ring.ring_frames > 16ULL * ring.rate ||
        !ring.before_write || !ring.progress)
        throw std::invalid_argument("RLNet 原生 DSD 输出格式或起播位置无效");

    WavFormat format{};
    format.rate = ring.rate;
    format.bits = format.valid_bits = 32;
    format.channels = 2;
    format.frame_bytes = 8;
    WavWriter writer(out, format, ring.rate, ring.progress, &ring, true);
    DsdWirePacker packer;
    std::array<std::vector<uint8_t>, 2> planes;
    std::vector<uint8_t> wire, interleaved(layout.dsf ? 0 : layout.block * 2);
    const uint64_t first = ring.start_frame * 4;
    const uint64_t bytes = (layout.bits + 7) / 8;
    for (uint64_t offset = first / layout.block * layout.block; offset < bytes;) {
        check_cancelled(cancelled);
        const auto count = static_cast<size_t>(std::min<uint64_t>(layout.block, bytes - offset));
        const auto skip = static_cast<size_t>(first > offset ? first - offset : 0);
        const uint64_t base = layout.offset + offset * 2;
        if (!layout.dsf) layout.read_dff(in,offset,count,interleaved.data(),cancelled);
        for (unsigned ch = 0; ch < 2; ++ch) {
            auto& plane = planes[ch];
            plane.resize(count - skip);
            if (layout.dsf) {
                read_at(in, base + ch * (layout.padded ? layout.block : count) + skip, plane.data(), plane.size());
                if (layout.lsb_first)
                    for (auto& value : plane) value = rta::audio::dsd_detail::reverse_bits8(value);
            } else {
                for (size_t i = skip; i < count; ++i) plane[i - skip] = interleaved[i * 2 + ch];
            }
        }
        const auto bits = std::min<uint64_t>(8 * (count - skip), layout.bits - 8 * (offset + skip));
        packer.append(planes, bits, wire);
        if (!wire.empty()) writer.append_bytes(wire.data(), wire.size());
        offset += count;
    }
    packer.finish(wire);
    if (!wire.empty()) writer.append_bytes(wire.data(), wire.size());
    writer.finish();
    if (writer.frames() != words) throw std::runtime_error("RLNet 原生 DSD 位流与源样本数不一致");
    return "{\"ok\":true,\"rawDsdWire\":true,\"generatedDsdRate\":" + std::to_string(layout.rate) +
        ",\"monitorStartFrame\":" + std::to_string(ring.start_frame) +
        ",\"outputFrames\":" + std::to_string(words - ring.start_frame) + "}";
}

std::string transcode_dsd(int input_fd, int output_fd, unsigned multiple, const Effects& effects,
                          const std::function<bool()>& cancelled, const DsdTranscodeMonitor* monitor) try {
    using Clock = std::chrono::steady_clock;
    const auto started = Clock::now();
    check_cancelled(cancelled);
    std::unique_lock lock(render_mutex, std::defer_lock);
    if (!monitor || !monitor->ring_frames) lock.lock();
    const rta::dsp::DesignCancelCallbackScope design_cancel(cancelled ? +[](const void* context) {
        return (*static_cast<const std::function<bool()>*>(context))();
    } : nullptr, &cancelled);
    const auto layout = inspect_dsd(input_fd, check_render_files(input_fd, output_fd).size);
    if (layout.level != 64 || (multiple != 128 && multiple != 256 && multiple != 512 && multiple != 1024) || layout.channels < 1 || layout.channels > 2)
        throw std::invalid_argument("DSD 重调制此版本支持 DSD64 单／双声道到同族 DSD128／256／512／1024");
    if (effects.volume_db != 0 || effects.headroom_db != 0 || effects.crossfeed != "off" || !effects.eq.empty()
            || effects.peq_preamp_db != 0 || effects.headphone_preamp_db != 0 || effects.stages != 0)
        throw std::invalid_argument("DSD 至 DSD 使用专用抽取和插值链，请关闭 PCM 音效与手动分级");
    const uint32_t target_rate = layout.rate / layout.level * multiple;
    const auto plan = rta::dsp::plan_dsd_rate(layout.rate, target_rate);
    if (!plan.ok() || plan.factor != multiple / layout.level || layout.bits > UINT64_MAX / plan.factor)
        throw std::invalid_argument("目标 DSD 位率或样本数无效");
    const uint64_t exact = layout.bits * plan.factor;
    if (!exact) throw std::invalid_argument("源 DSD 没有样本");
    const auto modulation = dsd_modulation(effects, target_rate, multiple);
    rta::dsp::DsdRateConvertConfig config;
    config.modFamily = modulation.config.family;
    config.modOrder = modulation.config.order;
    config.modDitherLsb = modulation.config.ditherLsb;
    config.modCutoffHz = modulation.config.cutoffHz;
    config.modOobGainDb = modulation.config.oobGainDb;
    // Keep the callback state and CL queue alive until the converter joins its worker.
    struct AdaptiveInterpolation {
        std::unique_ptr<adreno_fir::Session> gpu;
        std::atomic<bool> cpu{false};
        std::atomic<uint64_t> cpu_blocks{0}, gpu_blocks{0}, gpu_samples{0};
        std::atomic<double> gpu_ms{0}, gpu_error{0};
        std::mutex fallback_mutex;
        std::string fallback;
    } interpolation;
    rta::dsp::DsdRateConverter converter(plan, config, layout.channels);
    if (converter.stats().effectiveOrder != config.modOrder)
        throw std::invalid_argument("此调制器未通过目标 DSD 位率的稳定性检查");
    uint64_t source_read = 0;
    const auto pass = [&](auto consume) {
        rta::audio::DsdStream block;
        block.rate = layout.rate;
        block.channels = layout.channels;
        block.data.resize(layout.channels);
        std::vector<uint8_t> interleaved(layout.dsf ? 0 : layout.block * layout.channels);
        const uint64_t bytes = (layout.bits + 7) / 8;
        for (uint64_t offset = 0; offset < bytes;) {
            check_cancelled(cancelled);
            const auto count = static_cast<size_t>(std::min<uint64_t>(layout.block, bytes - offset));
            block.bits = std::min<uint64_t>(count * 8, layout.bits - offset * 8);
            const uint64_t base = layout.offset + offset * layout.channels;
            if (!layout.dsf) layout.read_dff(input_fd,offset,count,interleaved.data(),cancelled);
            for (unsigned ch = 0; ch < layout.channels; ++ch) {
                auto& plane = block.data[ch];
                plane.resize(count);
                if (layout.dsf) {
                    read_at(input_fd, base + ch * (layout.padded ? layout.block : count), plane.data(), count);
                    if (layout.lsb_first)
                        for (auto& value : plane) value = rta::audio::dsd_detail::reverse_bits8(value);
                } else for (size_t i = 0; i < count; ++i) plane[i] = interleaved[i * layout.channels + ch];
            }
            source_read = std::min(layout.bits, (offset + count) * 8);
            consume(block);
            offset += count;
        }
    };
    if (monitor) {
        const std::string_view mode = monitor->backend;
        const bool raw_wire = mode == "raw-dsd-cpu" || mode == "raw-dsd-auto" || mode == "raw-dsd-adreno";
        const auto family = layout.rate / layout.level;
        if ((!raw_wire && monitor->rate != family && monitor->rate != family * 2 && monitor->rate != family * 4 &&
             monitor->rate != family * 8 && monitor->rate != family * 16) ||
            (monitor->bits != 16 && monitor->bits != 24 && monitor->bits != 32) ||
            (monitor->backend != "cpu" && monitor->backend != "auto" &&
             monitor->backend != "adreno" && monitor->backend != "adreno-monitor" &&
             monitor->backend != "adreno-source" && monitor->backend != "auto-built-in-speaker" &&
             monitor->backend != "cpu-built-in-speaker" && !raw_wire))
            throw std::invalid_argument("无效的同族 DSD 监听率、位深或后端");
        if (raw_wire && (layout.channels != 2 || monitor->bits != 32 || monitor->rate != target_rate / 32 ||
                         !monitor->ring_frames))
            throw std::invalid_argument("原生 USB DSD 需要双声道 32 位载波和有界环形缓冲");
        WavFormat format;
        format.channels = layout.channels;
        format.rate = monitor->rate;
        format.bits = format.valid_bits = monitor->bits;
        format.frame_bytes = format.channels * (format.bits / 8);
        const unsigned divisor = target_rate / format.rate;
        const uint64_t wanted = exact / divisor + (exact % divisor != 0);
        if (monitor->ring_frames && (!monitor->before_write || !monitor->progress || monitor->start_frame >= wanted ||
                                     monitor->ring_frames > 16ULL * format.rate))
            throw std::invalid_argument("DSD 监听环形缓冲参数无效");
        if (!monitor->ring_frames && wanted > (UINT32_MAX - 37u) / format.frame_bytes)
            throw std::runtime_error("监听 WAV 超过 RIFF 容量");
        if (monitor->sdm_execution != "reference" && monitor->sdm_execution != "transposed" &&
            monitor->sdm_execution != "auto")
            throw std::invalid_argument("未知的 DSD 调制执行方式");

        const double bound = converter.streaming_peak_bound();
        converter.set_pre_atten_db(rta::dsp::sdm_headroom_db_for_fs(std::max(1.05, bound * 1.000001), target_rate));
        std::vector<rta::dsp::DsdDecimator> decimators;
        if (!raw_wire) {
            const auto cfg = rta::dsp::conversion_integrator(rta::dsp::IntegratorKind::Fir,
                rta::dsp::DsdConversion::Narrow, target_rate, format.rate, 120.0, true);
            for (unsigned ch = 0; ch < format.channels; ++ch) decimators.emplace_back(cfg);
        }
        const size_t decode_delay = raw_wire ? 0 :
            static_cast<size_t>(std::llround(decimators[0].latencyInputBits() / divisor));
        size_t delay = decode_delay;
        std::vector<std::vector<double>> planes(format.channels);
        const bool built_in_auto = monitor->backend == "auto-built-in-speaker";
        const bool built_in_cpu = monitor->backend == "cpu-built-in-speaker";
        const bool auto_backend = built_in_auto || mode == "auto" || mode == "raw-dsd-auto";
        const bool gpu_source = monitor->backend == "adreno-source";
        const bool gpu_monitor = monitor->backend == "adreno-monitor";
        const bool raw_high = raw_wire && multiple == 1024 && monitor->ring_frames;
        converter.enable_streaming_performance(monitor->sdm_execution != "reference",
            multiple == 1024 && monitor->ring_frames, raw_high);
        converter.measure_modulation_cycles(raw_high && bool(monitor->cpu_work_hint));
        const auto& playback_cores = converter.playback_cores();
        const bool verified_built_in_monitor = (built_in_auto || built_in_cpu) && playback_cores.enabled()
            && verified_dsd_auto_monitor(layout.rate, multiple, format.channels, format.rate, format.bits,
                                         monitor->ring_frames != 0)
            && monitor->sdm_execution == "auto"
            && (effects.sdm_modulator.empty() || effects.sdm_modulator == "dsd5")
            && (effects.sdm_dither.empty() || effects.sdm_dither == "auto");
        const bool auto_interpolation = built_in_auto && verified_built_in_monitor;
        const bool gpu_interpolation = mode == "adreno" || mode == "raw-dsd-adreno" || auto_interpolation;
        const bool requested_gpu = gpu_interpolation || gpu_source || gpu_monitor;
        auto& gpu = interpolation.gpu;
        if (requested_gpu) gpu = adreno_fir::Session::open(true);
        std::string gpu_fallback = (requested_gpu && !gpu) ? "opencl_unavailable" :
            auto_backend && !auto_interpolation ? "auto_no_verified_dsd_speedup" : "";
        if (auto_interpolation && gpu && (!verified_adreno_740(*gpu) || !verified_adreno_driver(gpu->driver_version()))) {
            gpu.reset();
            gpu_fallback = "auto_device_not_verified";
        }
        uint64_t gpu_source_blocks = 0, gpu_monitor_blocks = 0, gpu_source_terms = 0, gpu_monitor_terms = 0;
        Clock::duration gpu_source_time{}, gpu_monitor_time{};
        dsd_cic::Stream source_cic, monitor_cic;
        rta::dsp::ParallelFor channel_workers;
        std::vector<int16_t> terms, verify;
        const bool combine_monitor = !raw_wire && playback_cores.enabled() && !gpu_monitor;
        if (gpu && gpu_interpolation)
            converter.set_streaming_interpolation(&interpolation, [](void* context,
                const adreno_fir::DsdInterpolationBlock& block, double* const* out) {
                auto& worker = *static_cast<AdaptiveInterpolation*>(context);
                if (worker.cpu.load()) {
                    worker.cpu_blocks.fetch_add(1);
                    return false;
                }
                if (worker.gpu->interpolate_dsd(block, out)) {
                    worker.gpu_samples.fetch_add(block.frames * block.history.size());
                    worker.gpu_ms.store(worker.gpu->dsd_interpolation_ms());
                    worker.gpu_error.store(worker.gpu->dsd_interpolation_error());
                    worker.gpu_blocks.fetch_add(1);
                    return true;
                }
                std::lock_guard lock(worker.fallback_mutex);
                worker.fallback = worker.gpu->dsd_interpolation_fallback();
                return false;
            });
        if (built_in_cpu && verified_built_in_monitor ||
            (raw_high && playback_cores.enabled() && (!gpu || !gpu_interpolation) && monitor->sdm_execution == "auto"))
            converter.enable_cpu_interpolation_overlap();
        const auto fill_terms = [&](dsd_cic::Stream& cic, const auto& data, size_t bits, bool zero, bool source) {
            const auto& prepared = cic.prepare(data, format.channels, bits, zero);
            const auto count = prepared.count();
            auto& blocks = source ? gpu_source_blocks : gpu_monitor_blocks;
            auto& dispatched_terms = source ? gpu_source_terms : gpu_monitor_terms;
            auto& gpu_time = source ? gpu_source_time : gpu_monitor_time;
            const bool use_gpu = count && !zero && gpu && gpu_fallback.empty() && (source ? gpu_source : gpu_monitor);
            const auto dispatch_start = use_gpu ? Clock::now() : Clock::time_point{};
            bool gpu_done = use_gpu && gpu->extract_dsd_cic(prepared, terms);
            if (gpu_done) gpu_time += Clock::now() - dispatch_start;
            if (use_gpu && !gpu_done) gpu_fallback = gpu->fallback_reason();
            if (gpu_done && !blocks) {
                verify.resize(count);
                for (unsigned ch = 0; ch < format.channels; ++ch) {
                    dsd_cic::process_cpu(prepared, ch, verify.data());
                    if (!std::equal(verify.begin(), verify.end(), terms.begin() + ch * count)) {
                        gpu_fallback = "dsd_cic_integer_calibration_failed";
                        gpu_done = false;
                        break;
                    }
                }
            }
            if (gpu_done) {
                ++blocks;
                dispatched_terms += count * format.channels;
            } else if (count) {
                terms.resize(count * format.channels);
                channel_workers.run(format.channels, [&](size_t ch) {
                    dsd_cpu_probe::ScopedCore placement(playback_cores.channel(ch));
                    dsd_cic::process_cpu(prepared, static_cast<unsigned>(ch), terms.data() + count * ch);
                });
            }
            cic.advance();
            return count;
        };
        const auto extract = [&](const auto& data, size_t bits, bool zero) {
            if (combine_monitor) {
                const auto& prepared = monitor_cic.prepare(data, format.channels, bits, zero);
                const auto count = prepared.count();
                terms.resize(count * format.channels);
                // Both passes are channel-local. Run them under one worker
                // wakeup and restore that worker's affinity before returning.
                channel_workers.run(format.channels, [&](size_t ch) {
                    dsd_cpu_probe::ScopedCore placement(playback_cores.channel(ch));
                    planes[ch].clear();
                    if (!count) return;
                    auto* channel_terms = terms.data() + count * ch;
                    dsd_cic::process_cpu(prepared, static_cast<unsigned>(ch), channel_terms);
                    decimators[ch].process_cic_terms(channel_terms, count, planes[ch]);
                });
                monitor_cic.advance();
                return;
            }
            const size_t count = fill_terms(monitor_cic, data, bits, zero, false);
            channel_workers.run(format.channels, [&](size_t ch) {
                dsd_cpu_probe::ScopedCore placement(playback_cores.channel(ch));
                planes[ch].clear();
                if (count) decimators[ch].process_cic_terms(terms.data() + count * ch, count, planes[ch]);
            });
        };
        const std::string filter = "PC DSD Narrow FIR / Kaiser";
        uint64_t generated = 0, first_source_read = 0;
        Clock::duration transcode_time{}, source_cic_time{}, extract_time{}, first_output_time{};
        Clock::time_point last_snapshot{};
        const auto elapsed_ms = [](Clock::duration duration) {
            return std::to_string(std::chrono::duration<double, std::milli>(duration).count());
        };
        const auto facts = [&](const char* scope, uint64_t frames) {
            const auto interpolation_blocks = interpolation.gpu_blocks.load();
            const auto gpu_blocks = gpu_source_blocks + gpu_monitor_blocks + interpolation_blocks;
            std::string interpolation_fallback;
            {
                std::lock_guard lock(interpolation.fallback_mutex);
                interpolation_fallback = interpolation.fallback;
            }
            return std::string("{\"ok\":true,\"inputRate\":") + std::to_string(layout.rate) +
                ",\"inputBits\":1,\"engineBits\":1,\"engineValidBits\":1,\"sourceDsdLevel\":64" +
                ",\"sourceFormat\":\"" + (layout.dsf ? "DSF" : "DFF") + "\"" +
                ",\"inputFrames\":" + std::to_string(layout.bits) +
                ",\"sourceDsdRate\":" + std::to_string(layout.rate) +
                ",\"sourceDsdFrames\":" + std::to_string(layout.bits) +
                ",\"inputSampleFormat\":\"dsd1\",\"dspSampleFormat\":\"float64\"" +
                ",\"channels\":" + std::to_string(format.channels) +
                ",\"targetRate\":" + std::to_string(target_rate) +
                ",\"outputRate\":" + std::to_string(format.rate) + ",\"monitorRate\":" + std::to_string(format.rate) +
                ",\"bits\":" + std::to_string(format.bits) + ",\"monitorBits\":" + std::to_string(format.bits) +
                ",\"monitorAntiAliased\":" + (raw_wire ? "false" : "true") +
                ",\"rawDsdWire\":" + (raw_wire ? "true" : "false") +
                ",\"streamingDsdTranscode\":true,\"monitorStartFrame\":" +
                    std::to_string(monitor->start_frame) +
                ",\"firstOutputSourceDsdFrames\":" + std::to_string(first_source_read) +
                ",\"sourceDsdFramesRead\":" + std::to_string(source_read) +
                ",\"generatedDsdRate\":" + std::to_string(target_rate) + ",\"dsdRate\":" + std::to_string(target_rate) +
                ",\"generatedDsdFrames\":" + std::to_string(generated) +
                ",\"dsdLevel\":" + std::to_string(multiple) + ",\"filter\":\"" + filter + "\"" +
                ",\"intermediatePcmRate\":" + std::to_string(plan.midRate) + ",\"intermediatePcmBits\":64" +
                ",\"decodedPcmRate\":" + std::to_string(plan.midRate) +
                ",\"interpolation\":" + std::to_string(plan.interpolation) +
                ",\"interpolationTapsPerPhase\":" + std::to_string(converter.actualTapsPerPhase()) +
                ",\"stages\":[{\"inputRate\":" + std::to_string(plan.midRate) +
                ",\"outputRate\":" + std::to_string(target_rate) +
                ",\"tapsPerPhase\":" + std::to_string(converter.actualTapsPerPhase()) + ",\"usesFixed\":false}]" +
                ",\"gainPolicy\":\"bounded_filter_headroom\",\"headroomDb\":" + std::to_string(converter.gain_db()) +
                ",\"dsdMonitorGainDb\":" + std::to_string(converter.gain_db()) +
                ",\"streamingPeakBound\":" + std::to_string(bound) +
                ",\"requestedBackend\":" + quote_json(auto_backend ? "auto" : mode == "raw-dsd-adreno" ? "adreno" :
                    built_in_cpu || mode == "raw-dsd-cpu" ? "cpu" : mode) +
                ",\"usedGpu\":" + (gpu_blocks ? "true" : "false") +
                ",\"gpuDispatchBlocks\":" + std::to_string(gpu_blocks) +
                ",\"gpuCicTerms\":" + std::to_string(gpu_source_terms + gpu_monitor_terms) +
                ",\"gpuSourceBlocks\":" + std::to_string(gpu_source_blocks) +
                ",\"gpuSourceCicTerms\":" + std::to_string(gpu_source_terms) +
                ",\"gpuSourceMs\":" + elapsed_ms(gpu_source_time) +
                ",\"gpuMonitorBlocks\":" + std::to_string(gpu_monitor_blocks) +
                ",\"gpuMonitorCicTerms\":" + std::to_string(gpu_monitor_terms) +
                ",\"gpuMonitorMs\":" + elapsed_ms(gpu_monitor_time) +
                ",\"gpuInterpolationBlocks\":" + std::to_string(interpolation_blocks) +
                ",\"gpuInterpolationSamples\":" + std::to_string(interpolation.gpu_samples.load()) +
                ",\"gpuInterpolationMs\":" + std::to_string(interpolation.gpu_ms.load()) +
                ",\"gpuInterpolationMaxError\":" + std::to_string(interpolation.gpu_error.load() * 1e15) + "e-15" +
                ",\"cpuNeonInterpolationSamples\":" + std::to_string(converter.streaming_perf().neonSamples) +
                ",\"cpuInterpolationOverlap\":" + (converter.uses_cpu_interpolation_overlap() ? "true" : "false") +
                ",\"dsdLiveCpuSwitches\":" + std::to_string(interpolation.cpu.load() ? 1 : 0) +
                ",\"dsdCpuInterpolationBlocks\":" + std::to_string(interpolation.cpu_blocks.load()) +
                ",\"overlappedInterpolationBlocks\":" + std::to_string(converter.streaming_perf().overlappedBlocks) +
                ",\"requestedSdmExecution\":\"" + monitor->sdm_execution + "\"" +
                ",\"sdmExecution\":\"" + (converter.streaming_perf().transposedSamples ? "transposed" : "reference") +
                "\",\"sdmExecutionFallback\":\"" + (!converter.streaming_perf().transposedSamples &&
                    monitor->sdm_execution != "reference" ? "transposed_modulator_unavailable" : "") +
                "\",\"sdmTransposedSamples\":" + std::to_string(converter.streaming_perf().transposedSamples) +
                ",\"sdmRingHistorySamples\":" + std::to_string(converter.streaming_perf().ringHistorySamples) +
                ",\"gpuDispatchWallMs\":" + std::to_string(gpu ? gpu->dispatch_wall_ms() + interpolation.gpu_ms.load() : 0) +
                ",\"gpuDevice\":\"" + (gpu_blocks ? gpu->device_name() : "") +
                "\",\"gpuStage\":\"" + (interpolation_blocks ? "dsd_interpolation_compensated_float_pair" :
                    gpu_source_blocks ? "packed_dsd_source_cic" :
                    gpu_monitor_blocks ? "packed_dsd_monitor_cic" : "") +
                "\",\"gpuFallbackReason\":\"" + (gpu_fallback.empty()
                    ? (gpu_interpolation && !interpolation_blocks && interpolation_fallback.empty()
                        ? "dsd_interpolation_no_eligible_blocks" : interpolation_fallback)
                    : gpu_fallback) + "\"," +
                dsd_modulation_fields(modulation, converter.stats().effectiveOrder) +
                ",\"scope\":\"" + scope + "\",\"outputFrames\":" + std::to_string(frames) +
                ",\"transcodeMs\":" + elapsed_ms(transcode_time) + ",\"extractMs\":" + elapsed_ms(raw_wire ? Clock::duration{} : extract_time) +
                ",\"wirePackingMs\":" + elapsed_ms(raw_wire ? extract_time : Clock::duration{}) +
                ",\"sourceExtractionMs\":" + elapsed_ms(source_cic_time + converter.streaming_perf().extraction) +
                ",\"interpolationMs\":" + elapsed_ms(converter.streaming_perf().interpolation) +
                ",\"modulationMs\":" + elapsed_ms(converter.streaming_perf().modulation) +
                converter.streaming_cpu_probe_json() +
                ",\"dsdMonitorFused\":" + (combine_monitor ? "true" : "false") +
                ",\"dsdWorkerCoreTargets\":[" + std::to_string(playback_cores.ids()[0]) + "," +
                    std::to_string(playback_cores.ids()[1]) + "," + std::to_string(playback_cores.ids()[2]) +
                    "," + std::to_string(playback_cores.ids()[3]) + "]" +
                ",\"firstOutputElapsedMs\":" + elapsed_ms(first_output_time) +
                ",\"overloadCount\":" + std::to_string(converter.stats().overload) +
                ",\"elapsedMs\":" + elapsed_ms(Clock::now() - started) + "}";
        };
        WavWriter writer(output_fd, format, format.rate, [&](uint64_t frames) {
            if (!first_source_read) {
                first_source_read = source_read;
                last_snapshot = Clock::now();
                first_output_time = last_snapshot - started;
                if (monitor->initial) monitor->initial(facts("first", frames));
            } else if (monitor->ring_frames && monitor->initial && Clock::now() - last_snapshot >= std::chrono::seconds(1)) {
                last_snapshot = Clock::now();
                monitor->initial(facts("running", frames));
            }
            if (monitor->progress) monitor->progress(frames);
        }, monitor->ring_frames ? monitor : nullptr, raw_wire);
        uint64_t skip_to_start = monitor->start_frame;
        DsdWirePacker wire_packer;
        std::vector<uint8_t> wire_bytes;
        const auto publish_wire = [&] {
            const auto frames = wire_bytes.size() / 8;
            const auto skip = static_cast<size_t>(std::min<uint64_t>(skip_to_start, frames));
            skip_to_start -= skip;
            if (frames > skip) writer.append_bytes(wire_bytes.data() + 8 * skip, 8 * (frames - skip));
        };
        const auto publish = [&] {
            size_t skip = std::min(delay, planes[0].size());
            delay -= skip;
            const auto preposition = std::min<uint64_t>(skip_to_start, planes[0].size() - skip);
            skip_to_start -= preposition;
            skip += static_cast<size_t>(preposition);
            const auto count = static_cast<size_t>(std::min<uint64_t>(wanted - writer.frames(), planes[0].size() - skip));
            if (!count) return;
            rta::audio::AudioBuffer block{format.rate, static_cast<int>(format.channels), static_cast<int>(format.bits), false, {}};
            block.raw.resize(count * format.channels);
            const double* data[]{planes[0].data() + skip, format.channels == 2 ? planes[1].data() + skip : nullptr};
            rta::dsp::pack_pcm_planes(data, block.channels, count, block.bits, block.raw.data());
            writer.append(block, count);
        };
        const auto consume = [&](const auto& packed, size_t bits) {
            bits = static_cast<size_t>(std::min<uint64_t>(bits, exact - generated));
            if (!bits) return;
            const auto time = Clock::now();
            if (raw_wire) wire_packer.append(packed.data, bits, wire_bytes);
            else extract(packed.data, bits, false);
            extract_time += Clock::now() - time;
            generated += bits;
            if (raw_wire) publish_wire(); else publish();
        };
        rta::audio::DsdStream packed;
        pass([&](const auto& chunk) {
            if (raw_high && gpu && gpu_interpolation && monitor->prefer_cpu_interpolation &&
                !interpolation.cpu.load() && interpolation.gpu_blocks.load() &&
                monitor->prefer_cpu_interpolation()) {
                converter.prefer_cpu_interpolation();
                interpolation.cpu.store(true);
                gpu_fallback = "raw_dsd_live_cpu_interpolation";
            }
            const auto time = Clock::now();
            const size_t count = fill_terms(source_cic, chunk.data, static_cast<size_t>(chunk.bits), false, true);
            source_cic_time += Clock::now() - time;
            const size_t bits = converter.process_cic_input(terms.data(), count, packed);
            transcode_time += Clock::now() - time;
            converter.report_modulation_cycle(monitor->cpu_work_hint);
            consume(packed, bits);
            converter.clear_consumed_output(packed);
        });
        check_cancelled(cancelled);
        const auto tail_start = Clock::now();
        const size_t source_tail = fill_terms(source_cic, packed.data, converter.source_tail_bits(), true, true);
        source_cic_time += Clock::now() - tail_start;
        const size_t ending = converter.process_cic_input(terms.data(), source_tail, packed);
        transcode_time += Clock::now() - tail_start;
        converter.report_modulation_cycle(monitor->cpu_work_hint);
        consume(packed, ending);
        converter.clear_consumed_output(packed);
        const auto finish_start = Clock::now();
        converter.finish(packed);
        transcode_time += Clock::now() - finish_start;
        converter.report_modulation_cycle(monitor->cpu_work_hint);
        consume(packed, packed.bits);
        if (generated != exact) throw std::runtime_error("生成的 DSD 位流长度不完整");
        if (raw_wire) {
            wire_packer.finish(wire_bytes);
            publish_wire();
        } else {
            extract(packed.data, (decode_delay + 1) * divisor, true);
            publish();
        }
        check_cancelled(cancelled);
        const auto& stats = converter.stats();
        if (stats.overload || stats.nonFinite || stats.clamped)
            throw std::runtime_error("监测到 DSD 调制异常");
        if (writer.frames() != wanted) throw std::runtime_error("监听 PCM 尾部长度不完整");
        writer.finish();
        return facts("final", writer.frames());
    }
    double peak = 0;
    std::vector<std::vector<double>> scan(layout.channels);
    pass([&](const auto& chunk) {
        for (auto& channel : scan) channel.clear();
        converter.to_pcm(chunk, scan);
        for (const auto& channel : scan)
            for (double sample : channel) {
                if (!std::isfinite(sample)) throw std::runtime_error("DSD 抽取出现非有限值");
                peak = std::max(peak, std::abs(sample));
            }
    });
    converter.set_pre_atten_db(rta::dsp::sdm_headroom_db_for_fs(peak, target_rate));
    converter.reset();
    DsfWriter writer(output_fd, target_rate, layout.channels);
    rta::audio::DsdStream packed;
    uint64_t written = 0, calculated = 0;
    const auto flush = [&](uint64_t count) {
        calculated += count;
        count = std::min(count, exact - written);
        writer.append_msb(packed.data, count);
        written += count;
    };
    pass([&](const auto& chunk) {
        flush(converter.process_bits(chunk, packed));
        converter.clear_consumed_output(packed);
    });
    check_cancelled(cancelled);
    converter.finish(packed);
    flush(packed.bits);
    check_cancelled(cancelled);
    const auto& stats = converter.stats();
    if (stats.overload || stats.nonFinite || stats.clamped)
        throw std::runtime_error("DSD 重调制未通过峰值稳定性保护");
    writer.finish(exact);
    return std::string("{\"ok\":true,\"format\":\"DSF\",\"sourceFormat\":\"") + (layout.dsf ? "DSF" : "DFF") +
        "\",\"sourceDsdLevel\":64,\"sourceDsdRate\":" + std::to_string(layout.rate) +
        ",\"sourceDsdFrames\":" + std::to_string(layout.bits) + ",\"inputFrames\":" + std::to_string(layout.bits) +
        ",\"inputRate\":" + std::to_string(layout.rate) + ",\"inputBits\":1,\"dsdLevel\":" + std::to_string(multiple) + ",\"outputBits\":1" +
        ",\"outputRate\":" + std::to_string(target_rate) + ",\"dsdRate\":" + std::to_string(target_rate) +
        ",\"outputFrames\":" + std::to_string(exact) + ",\"channels\":" + std::to_string(layout.channels) +
        ",\"discardedTailBits\":" + std::to_string(calculated - exact) + ",\"fileBytes\":" + std::to_string(writer.bytes()) +
        ",\"intermediatePcmRate\":" + std::to_string(plan.midRate) + ",\"intermediatePcmBits\":64" +
        ",\"decodedPcmRate\":" + std::to_string(plan.midRate) + ",\"decimation\":" + std::to_string(plan.decimation) +
        ",\"interpolation\":" + std::to_string(plan.interpolation) + ",\"interpolationTapsPerPhase\":" +
        std::to_string(converter.actualTapsPerPhase()) +
        ",\"filter\":\"PC DSD Narrow FIR / Kaiser\",\"headroomDb\":" + std::to_string(converter.gain_db()) +
        ",\"overloadCount\":0," + dsd_modulation_fields(modulation, stats.effectiveOrder) + "}";
} catch (const rta::dsp::DesignCancelled&) {
    throw RenderInterrupted();
}

std::string decode_dsd_pcm(int input_fd, int output_fd, const std::function<bool()>& cancelled, bool family_base_rate) {
    check_cancelled(cancelled);
    std::lock_guard lock(render_mutex);
    check_cancelled(cancelled);
    auto layout = inspect_dsd(input_fd, check_render_files(input_fd, output_fd).size);
    if (!layout.rate) throw std::invalid_argument("无法识别为 DSF 或 DFF");
    if (family_base_rate) layout.pcm_rate = layout.rate % 48000 == 0 ? 48000 : 44100;
    const uint64_t frames = dsd_pcm_frames(layout);
    const auto pcm_rate = layout.pcm_rate;
    const auto config = rta::dsp::conversion_integrator(rta::dsp::IntegratorKind::Fir,
        rta::dsp::DsdConversion::Narrow, layout.rate, pcm_rate, 120.0, true);
    WavFormat output;
    output.rate = pcm_rate; output.channels = layout.channels; output.bits = output.valid_bits = 32;
    output.frame_bytes = layout.channels * 4;
    if (frames * output.frame_bytes > UINT32_MAX - 37u)
        throw std::runtime_error("DSD 解码结果超过 WAV 的 4 GiB 容量");
    WavWriter writer(output_fd, output, pcm_rate);
    std::vector<rta::dsp::DsdDecimator> decimators;
    decimators.reserve(layout.channels);
    for (unsigned ch = 0; ch < layout.channels; ++ch) decimators.emplace_back(config);
    std::vector<uint8_t> packed(layout.block);
    std::vector<uint8_t> interleaved(layout.dsf ? 0 : layout.block * layout.channels);
    std::vector<std::vector<double>> planes(layout.channels);
    rta::audio::AudioBuffer block;
    block.rate = pcm_rate; block.channels = static_cast<int>(layout.channels); block.bits = 32;
    const uint64_t per_channel = (layout.bits + 7) / 8;
    for (uint64_t offset = 0; offset < per_channel;) {
        check_cancelled(cancelled);
        const auto count = static_cast<size_t>(std::min<uint64_t>(layout.block, per_channel - offset));
        const auto bit_count = static_cast<size_t>(std::min<uint64_t>(count * 8, layout.bits - offset * 8));
        const uint64_t base = layout.offset + offset * layout.channels;
        if (!layout.dsf) layout.read_dff(input_fd,offset,count,interleaved.data(),cancelled);
        for (unsigned ch = 0; ch < layout.channels; ++ch) {
            if (layout.dsf) {
                read_at(input_fd, base + ch * (layout.padded ? layout.block : count), packed.data(), count);
                if (layout.lsb_first)
                    for (size_t i = 0; i < count; ++i) packed[i] = rta::audio::dsd_detail::reverse_bits8(packed[i]);
            } else {
                for (size_t i = 0; i < count; ++i) packed[i] = interleaved[i * layout.channels + ch];
            }
            planes[ch].clear();
            decimators[ch].process_bits(packed.data(), bit_count, planes[ch]);
            if (planes[ch].size() != planes[0].size()) throw std::runtime_error("DSD 声道帧数不一致");
        }
        const size_t completed = planes[0].size();
        block.raw.resize(completed * layout.channels);
        for (size_t frame = 0; frame < completed; ++frame)
            for (unsigned ch = 0; ch < layout.channels; ++ch) block.setSample(frame, ch, planes[ch][frame]);
        writer.append(block, completed);
        offset += count;
    }
    if (writer.frames() != frames) throw std::runtime_error("DSD 抽取帧数与声明不符");
    check_cancelled(cancelled);
    writer.finish();
    return dsd_result(layout, frames);
}

#include "clock_pcm.inc"
#include "multilevel_export.inc"

void downmix_stereo_pcm(int input_fd, int output_fd, bool flac_layout, const std::function<bool()>& cancelled) {
    const auto wav = inspect_wav(input_fd, check_render_files(input_fd, output_fd).size);
    const auto mask = flac_layout ? flac_surround_mask(wav.channels) : wav.channel_mask;
    if (!known_stereo_mix(wav.channels, mask))
        throw std::invalid_argument("需要已确认的 5.1 或 7.1 声道布局才能折叠为双声道 DSD。");
    WavFormat stereo = wav;
    stereo.channels = 2;
    stereo.bits = stereo.valid_bits = 32;
    stereo.frame_bytes = 8;
    stereo.floating = false;
    WavWriter writer(output_fd, stereo, wav.rate);
    constexpr size_t chunk = 4096;
    std::vector<uint8_t> bytes(chunk * wav.frame_bytes);
    rta::audio::AudioBuffer source, result;
    source.rate = result.rate = wav.rate;
    source.channels = wav.channels;
    source.bits = wav.bits;
    result.channels = 2;
    result.bits = 32;
    for (uint64_t start = 0; start < wav.frames;) {
        check_cancelled(cancelled);
        const auto count = static_cast<size_t>(std::min<uint64_t>(chunk, wav.frames - start));
        read_pcm(input_fd, wav, start, count, bytes, source);
        mix_stereo(source, result, count);
        writer.append(result, count);
        start += count;
    }
    writer.finish();
}

} // namespace rlplayer::android
