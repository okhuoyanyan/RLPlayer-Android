#include "wav_render.h"
#include "audio/dsd_reader.h"

#include <algorithm>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <vector>

#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#else
#include <fcntl.h>
#include <unistd.h>
#endif

namespace {
namespace fs = std::filesystem;
using namespace rlplayer::android;

struct File {
    int descriptor;
    File(const fs::path& path, bool output) {
#ifdef _WIN32
        descriptor = _wopen(path.c_str(), _O_BINARY | (output ? _O_CREAT | _O_TRUNC | _O_RDWR : _O_RDONLY), 0600);
#else
        descriptor = open(path.c_str(), output ? O_CREAT | O_TRUNC | O_RDWR : O_RDONLY, 0600);
#endif
        if (descriptor < 0) throw std::runtime_error("could not open local DSP fixture");
    }
    ~File() {
#ifdef _WIN32
        _close(descriptor);
#else
        close(descriptor);
#endif
    }
};

void require(bool valid, const char* why) {
    if (!valid) throw std::runtime_error(why);
}

std::vector<char> bytes(const fs::path& path, uint64_t offset, size_t count) {
    std::ifstream file(path, std::ios::binary);
    file.seekg(offset);
    std::vector<char> data(count);
    file.read(data.data(), data.size());
    require(file.good(), "short PCM fixture read");
    return data;
}

void check(const fs::path& root, bool dsf) {
    const auto input = root / (dsf ? "source.dsf" : "source.dff");
    const auto eager = root / "eager.wav";
    const auto shared = root / "shared.wav";
    const auto ring = root / "first.ring";
    rta::audio::DsdStream signal;
    signal.channels = 2;
    signal.rate = 2822400;
    signal.bits = signal.rate;
    signal.data.resize(2, std::vector<uint8_t>(signal.bits / 8));
    uint32_t state = 0xcd05c7e3;
    for (auto& plane : signal.data) {
        for (auto& value : plane) {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            value = static_cast<uint8_t>(state);
        }
    }
    if (dsf) rta::audio::write_dsf(input.string(), signal);
    else rta::audio::write_dff(input.string(), signal);
    File source(input, false);
    {
        File output(eager, true);
        decode_dsd_pcm(source.descriptor, output.descriptor);
    }
    auto reader = streaming_dsd_pcm(source.descriptor, {});
    require(reader.rate == 176400 && reader.channels == 2 && reader.frames == 176400,
            "wrong DSD PCM rate/channel/frame geometry");
    const auto verify = [&](uint64_t start, size_t count) {
        std::vector<int32_t> decoded;
        reader.read(start, count, decoded);
        const auto baseline = bytes(eager, 44 + start * 8, count * 8);
        require(decoded.size() == 2 * count && std::equal(baseline.begin(), baseline.end(),
                reinterpret_cast<const char*>(decoded.data())), "streamed decoder differs from complete eager waveform");
    };
    verify(0, 4096);
    verify(4096, 5001);
    verify(145003, 7509);
    verify(30673, 8501);
    verify(reader.frames - 513, 513);

    constexpr unsigned monitorRate = 88200, ringCapacity = 4096;
    constexpr uint64_t requested = 67339;
    {
        File all(eager, false);
        File candidate(shared, true);
        render_wav(all.descriptor, candidate.descriptor, 0, "", false,
                   {}, {}, monitorRate, [](uint64_t) {}, 32);
    }
    uint64_t decodedFrames = 0, earliest = UINT64_MAX, published = 0;
    auto watched = reader;
    watched.read = [&](uint64_t first, size_t length, auto& samples) {
        decodedFrames += length;
        earliest = std::min(earliest, first);
        reader.read(first, length, samples);
    };
    DsdTranscodeMonitor plan{};
    plan.start_frame = requested;
    plan.ring_frames = ringCapacity;
    plan.before_write = [](uint64_t) {};
    struct FirstBlock {};
    {
        File output(ring, true);
        try {
            render_wav(source.descriptor, output.descriptor, 0, "", false, {}, {}, monitorRate,
                       [&](uint64_t frames) { published = frames; throw FirstBlock{}; }, 32, {}, 0, &watched, &plan);
        } catch (const FirstBlock&) { }
    }
    require(published > 0 && published <= ringCapacity - requested % ringCapacity,
            "first ring publication must contain actual PCM bytes");
    require(earliest > 100000 && decodedFrames < 16384,
            "ring startup decoded the beginning or consumed too much audio after seeking");
    const auto delivered = bytes(ring, 44 + requested % ringCapacity * 8, published * 8);
    const auto reference = bytes(shared, 44 + requested * 8, published * 8);
    require(delivered == reference, "random seek monitor output differs from the full rendered waveform");
    const auto seekRead = decodedFrames;
    const auto seekFirst = earliest;
    const auto seekPublished = published;

    plan.start_frame = 0;
    decodedFrames = published = 0;
    {
        File output(ring, true);
        try {
            render_wav(source.descriptor, output.descriptor, 0, "", false, {}, {}, monitorRate,
                       [&](uint64_t frames) { published = frames; throw FirstBlock{}; }, 32, {}, 0, &watched, &plan);
        } catch (const FirstBlock&) { }
    }
    require(published > 0 && decodedFrames < 8192 && bytes(ring, 44, published * 8) == bytes(shared, 44, published * 8),
            "cold ring startup must publish matching PCM well before decoding the full source");

    const auto coldRead = decodedFrames;
    constexpr uint64_t tailStart = monitorRate - 2501;
    plan.start_frame = tailStart;
    published = 0;
    {
        File output(ring, true);
        render_wav(source.descriptor, output.descriptor, 0, "", false, {}, {}, monitorRate,
                   [&](uint64_t frames) { published = frames; }, 32, {}, 0, &watched, &plan);
    }
    require(published == monitorRate - tailStart, "ring seek did not finish at the exact source duration");
    const uint64_t firstTail = std::min(published, ringCapacity - tailStart % ringCapacity);
    auto ringTail = bytes(ring, 44 + tailStart % ringCapacity * 8, firstTail * 8);
    if (firstTail < published) {
        const auto wrapped = bytes(ring, 44, (published - firstTail) * 8);
        ringTail.insert(ringTail.end(), wrapped.begin(), wrapped.end());
    }
    require(ringTail == bytes(shared, 44 + tailStart * 8, published * 8),
            "ring tail after backpressure wrap differs from full decoded playback output");
    std::cout << (dsf ? "DSF" : "DFF") << " eagerParityFrames=25620 "
              << " coldDecodedAtFirstPublication=" << coldRead << " seek=" << requested << " earliestDecodedFrame=" << seekFirst
              << " seekDecodedAtFirstPublication=" << seekRead << " seekPublished=" << seekPublished
              << " wrappedTailFrames=" << published << '\n';
}
} // namespace

int main(int argc, char** argv) {
    try {
        require(argc == 2, "supply a workspace-owned fixture directory");
        check(argv[1], false);
        check(argv[1], true);
        std::cout << "REMOTE_DSD_PCM_STREAM_PASS\n";
    } catch (const std::exception& failure) {
        std::cerr << failure.what() << '\n';
        return 1;
    }
}
