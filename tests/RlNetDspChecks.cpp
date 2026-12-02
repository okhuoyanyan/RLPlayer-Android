#include "wav_render.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <fcntl.h>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

#ifdef _WIN32
#include <io.h>
#define OPEN _open
#define CLOSE _close
#define SEEK _lseeki64
#define READ _read
#define WRITE _write
#define BINARY _O_BINARY
#else
#include <unistd.h>
#define OPEN open
#define CLOSE close
#define SEEK lseek
#define READ read
#define WRITE write
#define BINARY 0
#endif

namespace {
void require(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}

class File {
public:
    explicit File(const std::string& name) : fd(OPEN(name.c_str(), BINARY | O_CREAT | O_TRUNC | O_RDWR, 0666)) {
        require(fd >= 0, "cannot open QA fixture");
    }
    ~File() { CLOSE(fd); }
    File(const File&) = delete;
    File& operator=(const File&) = delete;
    const int fd;
};

void integer(std::vector<uint8_t>& data, uint64_t value, unsigned bytes, bool little = true) {
    for (unsigned i = 0; i < bytes; ++i) {
        const unsigned shift = 8 * (little ? i : bytes - 1 - i);
        data.push_back(static_cast<uint8_t>(value >> shift));
    }
}

void tag(std::vector<uint8_t>& data, const char (&name)[5]) {
    data.insert(data.end(), name, name + 4);
}

void write_bytes(const File& file, const std::vector<uint8_t>& data) {
    require(WRITE(file.fd, data.data(), static_cast<unsigned>(data.size())) == data.size(), "fixture write failed");
}

void read_bytes(const File& file, uint64_t offset, uint8_t* data, size_t count) {
    require(SEEK(file.fd, static_cast<int64_t>(offset), SEEK_SET) == offset, "unexpected cache offset");
    require(READ(file.fd, data, static_cast<unsigned>(count)) == count, "cache bytes were not published");
}

std::vector<uint8_t> pcm_fixture(unsigned rate, unsigned frames) {
    std::vector<uint8_t> data;
    tag(data, "RIFF"); integer(data, 36 + frames * 4, 4); tag(data, "WAVE");
    tag(data, "fmt "); integer(data, 16, 4); integer(data, 1, 2); integer(data, 2, 2);
    integer(data, rate, 4); integer(data, rate * 4, 4); integer(data, 4, 2); integer(data, 16, 2);
    tag(data, "data"); integer(data, frames * 4, 4);
    for (unsigned n = 0; n < frames; ++n) {
        integer(data, static_cast<int16_t>(std::lround(16000 * std::sin(n * 2 * 3.141592653589793 * 1000 / rate))), 2);
        integer(data, static_cast<int16_t>(std::lround(8000 * std::sin(n * 2 * 3.141592653589793 * 1500 / rate))), 2);
    }
    return data;
}

// The test consumes each published block immediately, deliberately forcing
// wraps in a ring much smaller than the WAV renderer's output block.
struct RingCapture {
    RingCapture(const File& file, unsigned rate, unsigned bits, uint64_t start, bool absoluteProgress)
        : consumed(start), frameBytes(2 * bits / 8) {
        ring.rate = rate;
        ring.bits = bits;
        ring.start_frame = start;
        ring.ring_frames = 1137;
        ring.before_write = [&](uint64_t end) {
            require(end > consumed && end - consumed <= ring.ring_frames, "ring overwrote unread frames");
        };
        ring.progress = [&, start, absoluteProgress](uint64_t published) {
            const uint64_t end = absoluteProgress ? published : start + published;
            const auto length = (end - consumed) * frameBytes;
            const size_t at = bytes.size();
            bytes.resize(at + length);
            read_bytes(file, 44 + consumed % ring.ring_frames * frameBytes, bytes.data() + at, length);
            consumed = end;
        };
    }
    rlplayer::android::DsdTranscodeMonitor ring{};
    std::vector<uint8_t> bytes;
    uint64_t consumed;
    unsigned frameBytes;
};

void verify_pcm(const File& input, const File& rendered, const File& cache) {
    using namespace rlplayer::android;
    constexpr unsigned rate = 768000;
    constexpr uint64_t start = 125 * uint64_t{rate} / 1000;
    Effects effects;
    effects.volume_db = -6;
    effects.output_bits = 24;
    effects.valid_bits = 20;
    effects.eq.push_back({1000, -3, .9});
    const auto render = [&](const File& destination, uint64_t startMs, RingCapture* capture) {
        return render_wav(input.fd, destination.fd, rate, "poly-sinc-short-2s", false, effects, {}, rate,
                          capture ? capture->ring.progress : std::function<void(uint64_t)>(),
                          24, {}, startMs, nullptr, capture ? &capture->ring : nullptr);
    };
    render(rendered, 0, nullptr);
    RingCapture capture(cache, rate, 24, start, false);
    render(cache, 125, &capture);
    require(capture.bytes.size() > 4'000'000, "wrong number of upsampled PCM bytes");
    std::vector<uint8_t> expected(capture.bytes.size());
    read_bytes(rendered, 44 + start * 6, expected.data(), expected.size());
    require(expected == capture.bytes, "ring samples differ from native DSP and exact seek");
    double energy = 0, in_phase = 0, quadrature = 0;
    constexpr unsigned measurement = rate / 10;
    for (unsigned i = 0; i < measurement; ++i) {
        const auto* word = capture.bytes.data() + (rate / 24 + i) * 6;
        require(!(word[0] & 15), "20-bit quantizer did not zero low bits");
        int32_t sample = word[0] | word[1] << 8 | word[2] << 16;
        if (sample & 0x800000) sample -= 0x1000000;
        const double normalized = sample / 8388608.0;
        const double phase = i * 2 * 3.141592653589793 * 1000 / rate;
        energy += normalized * normalized;
        in_phase += normalized * std::cos(phase);
        quadrature += normalized * std::sin(phase);
    }
    const double amplitude = 2 * std::hypot(in_phase, quadrature) / measurement;
    const double rms = std::sqrt(energy / measurement);
    require(std::abs(amplitude - (16000.0 / 32768) * std::pow(10.0, -9.0 / 20)) < .005 &&
            std::abs(amplitude / std::sqrt(2.0) - rms) < .005, "PCM frequency, volume or EQ did not reach wire");
    std::cout << "PCM_PASS rate=" << rate << " validBits=20 gainDb=-9 amplitude=" << amplitude
              << " rms=" << rms << " bytes=" << capture.bytes.size() << " seekMs=125\n";
}

std::vector<uint8_t> dff_fixture(const std::vector<uint8_t>& words) {
    std::vector<uint8_t> data;
    tag(data, "FRM8"); integer(data, 78 + words.size(), 8, false); tag(data, "DSD ");
    tag(data, "PROP"); integer(data, 50, 8, false); tag(data, "SND ");
    tag(data, "FS  "); integer(data, 4, 8, false); integer(data, 6144000, 4, false);
    tag(data, "CHNL"); integer(data, 2, 8, false); integer(data, 2, 2, false);
    tag(data, "CMPR"); integer(data, 4, 8, false); tag(data, "DSD ");
    tag(data, "DSD "); integer(data, words.size(), 8, false);
    for (size_t pos = 0; pos < words.size(); pos += 8)
        for (unsigned i = 0; i < 4; ++i) {
            data.push_back(words[pos + i]);
            data.push_back(words[pos + 4 + i]);
        }
    return data;
}

void verify_sdm(const File& input, const File& network, const File& dff, const File& passthrough) {
    using namespace rlplayer::android;
    constexpr unsigned multiple = 128, wordRate = 48000 * multiple / 32;
    constexpr uint64_t start = 125 * uint64_t{wordRate} / 1000;
    Effects effects;
    effects.sdm_modulator = "dsd5";
    RingCapture output(network, wordRate, 32, start, true);
    render_pcm_dsd_wire(input.fd, network.fd, multiple, effects, output.ring, {}, nullptr, 0, 48000);
    require(output.bytes.size() == (48000 * 4 - start) * 8, "wrong number of target SDM bits");
    auto distinct = output.bytes;
    std::sort(distinct.begin(), distinct.end());
    const auto unique = std::unique(distinct.begin(), distinct.end()) - distinct.begin();
    write_bytes(dff, dff_fixture(output.bytes));
    RingCapture copy(passthrough, wordRate, 32, 204, true);
    stream_dsd_wire(dff.fd, passthrough.fd, copy.ring, {});
    require(std::equal(copy.bytes.begin(), copy.bytes.end(), output.bytes.begin() + 204 * 8, output.bytes.end()),
            "DFF passthrough reordered bits or mis-seeked");
    std::cout << "SDM_PASS bitRate=" << wordRate * 32 << " words=" << output.bytes.size() / 8
              << " uniqueBytes=" << unique << " dffExact=true\n";
}
}

int main(int argc, char** argv) try {
    require(argc == 2, "pass an existing private temporary directory");
    const std::string path = std::string(argv[1]) + "/";
    File source(path + "source.wav"), rendered(path + "reference.wav"), pcmRing(path + "pcm.bin");
    File sdmRing(path + "sdm.bin"), dff(path + "source.dff"), dffRing(path + "dff.bin");
    write_bytes(source, pcm_fixture(48000, 72000));
    verify_pcm(source, rendered, pcmRing);
    verify_sdm(source, sdmRing, dff, dffRing);
    return 0;
} catch (const std::exception& error) {
    std::cerr << error.what() << "\n";
    return 1;
}
