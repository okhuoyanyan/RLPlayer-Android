// SPDX-License-Identifier: GPL-3.0-or-later
#include "wav_render.h"
#include <charconv>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <iostream>
#include <stdexcept>
#include <sys/stat.h>

#ifdef _WIN32
#include <io.h>
#else
#include <unistd.h>
#define _O_BINARY 0
#define _S_IREAD S_IRUSR
#define _S_IWRITE S_IWUSR
#endif

namespace {
class ProbeFile {
public:
    ProbeFile(const char* name, int flags) {
#ifdef _WIN32
        fd_ = _open(name, flags, _S_IREAD | _S_IWRITE);
#else
        fd_ = open(name, flags, S_IRUSR | S_IWUSR);
#endif
        if (fd_ < 0) throw std::runtime_error(std::string("无法打开 ") + name);
    }
    ~ProbeFile() {
#ifdef _WIN32
        _close(fd_);
#else
        close(fd_);
#endif
    }
    ProbeFile(const ProbeFile&) = delete;
    ProbeFile& operator=(const ProbeFile&) = delete;
    int get() const { return fd_; }

private:
    int fd_;
};

uint32_t parse_rate(std::string_view text) {
    uint32_t rate = 0;
    const auto end = text.data() + text.size();
    const auto parsed = std::from_chars(text.data(), end, rate);
    if (parsed.ec != std::errc{} || parsed.ptr != end)
        throw std::invalid_argument("invalid output rate");
    return rate;
}

double parse_number(const char* text) {
    const std::string value(text);
    size_t end = 0;
    const double decoded = std::stod(value, &end);
    if (end != value.size() || !std::isfinite(decoded)) throw std::invalid_argument("invalid DSP value");
    return decoded;
}
}

int main(int argc, char* argv[]) {
    try {
        if ((argc == 8 || argc == 10) && std::string_view(argv[1]) == "--stream-dsd") {
            const ProbeFile input(argv[5], O_RDONLY | _O_BINARY);
            const ProbeFile output(argv[6], O_RDWR | O_CREAT | _O_BINARY);
            rlplayer::android::DsdTranscodeMonitor monitor{parse_rate(argv[3]), parse_rate(argv[4]), argv[7],
                {}, [](const std::string& facts) { std::cerr << "initial " << facts << '\n'; }};
            if (argc == 10) {
                monitor.start_frame = parse_rate(argv[8]);
                monitor.ring_frames = parse_rate(argv[9]);
                monitor.before_write = [](uint64_t) {};
                monitor.progress = [](uint64_t) {};
            }
            std::cout << rlplayer::android::transcode_dsd(input.get(), output.get(), parse_rate(argv[2]), {}, {}, &monitor) << '\n';
            return 0;
        }
        if (argc == 4 && std::string_view(argv[1]) == "--transcode-dsd1024") {
            const ProbeFile input(argv[2], O_RDONLY | _O_BINARY);
            const ProbeFile output(argv[3], O_RDWR | O_CREAT | _O_BINARY);
            std::cout << rlplayer::android::transcode_dsd(input.get(), output.get(), 1024) << '\n';
            return 0;
        }
        if (argc == 5 && std::string_view(argv[1]) == "--transcode-dsd") {
            const ProbeFile input(argv[3], O_RDONLY | _O_BINARY);
            const ProbeFile output(argv[4], O_RDWR | O_CREAT | _O_BINARY);
            std::cout << rlplayer::android::transcode_dsd(input.get(), output.get(), std::stoul(argv[2])) << '\n';
            return 0;
        }
        if (argc == 6 && std::string_view(argv[1]) == "--sdm-list") {
            for (const auto* name : rlplayer::android::supported_sdm_preset_names_for_source(
                    parse_rate(argv[2]), parse_rate(argv[3]), parse_rate(argv[4]), parse_rate(argv[5])))
                std::cout << name << '\n';
            return 0;
        }
        if (argc == 8 && std::string_view(argv[1]) == "--filter-info") {
            std::cout << rlplayer::android::pcm_filter_info(parse_rate(argv[2]), parse_rate(argv[3]),
                parse_rate(argv[4]), parse_rate(argv[5]), argv[6], parse_rate(argv[7])) << '\n';
            return 0;
        }
        if (argc == 3 && std::string_view(argv[1]) == "--probe-dsd") {
            const ProbeFile input(argv[2], O_RDONLY | _O_BINARY);
            std::cout << rlplayer::android::probe_dsd(input.get()) << '\n';
            return 0;
        }
        if (argc == 4 && std::string_view(argv[1]) == "--dsd-export-mask") {
            std::cout << rlplayer::android::supported_dsd_export_mask(parse_rate(argv[2]), parse_rate(argv[3])) << '\n';
            return 0;
        }
        if ((argc == 5 || argc == 6) && std::string_view(argv[1]) == "--dsd") {
            const auto multiple = parse_rate(argv[2]);
            const ProbeFile input(argv[3], O_RDONLY | _O_BINARY);
            const ProbeFile output(argv[4], O_RDWR | O_CREAT | _O_BINARY);
            std::cout << rlplayer::android::render_dsd(input.get(), output.get(), multiple, {},
                argc == 6 ? argv[5] : "") << '\n';
            return 0;
        }
        if (argc == 4 && (std::string_view(argv[1]) == "--dsd64" || std::string_view(argv[1]) == "--dsd-to-pcm")) {
            const ProbeFile input(argv[2], O_RDONLY | _O_BINARY);
            const ProbeFile output(argv[3], O_RDWR | O_CREAT | _O_BINARY);
            const bool dsd = std::string_view(argv[1]) == "--dsd64";
            std::cout << (dsd ? rlplayer::android::render_dsd64(input.get(), output.get()) :
                             rlplayer::android::decode_dsd_pcm(input.get(), output.get())) << '\n';
            return 0;
        }
        if (argc >= 2 && argc <= 4) {
            const std::string_view option(argv[1]);
            std::vector<const char*> names;
            if (option == "--list" && argc == 2) names = rlplayer::android::preset_names();
            else if (option == "--supported") names = argc == 2 ? rlplayer::android::supported_preset_names() :
                (argc == 3 ? rlplayer::android::supported_preset_names_for_rate(parse_rate(argv[2])) :
                    rlplayer::android::supported_preset_names_for_rates(parse_rate(argv[2]), parse_rate(argv[3])));
            else if (option == "--exact") names = argc == 2 ? rlplayer::android::exact_preset_names() :
                (argc == 3 ? rlplayer::android::exact_preset_names_for_rate(parse_rate(argv[2])) :
                    rlplayer::android::exact_preset_names_for_rates(parse_rate(argv[2]), parse_rate(argv[3])));
            else throw std::invalid_argument("unknown catalog option");
            for (const char* name : names) std::cout << name << '\n';
            return 0;
        }
        if (argc < 5) throw std::invalid_argument("usage: rlplayer_dsp_probe input.wav output.wav rate preset [effects]");
        const auto rate = parse_rate(argv[3]);
        uint32_t monitor_rate = 0, dsd_monitor = 0, monitor_bits = 0, start_ms = 0;
        bool audit = false;
        rlplayer::android::Effects effects;
        std::function<bool()> cancel;
        for (int i = 5; i < argc; ++i) {
            const std::string_view key(argv[i]);
            const auto next = [&]() {
                if (++i >= argc) throw std::invalid_argument("missing DSP value");
                return argv[i];
            };
            if (key == "--audit-unverified") audit = true;
            else if (key == "--volume") effects.volume_db = parse_number(next());
            else if (key == "--headroom") effects.headroom_db = parse_number(next());
            else if (key == "--crossfeed") effects.crossfeed = next();
            else if (key == "--phase") effects.phase_mix = parse_number(next());
            else if (key == "--bits") effects.output_bits = parse_rate(next());
            else if (key == "--dac-bits") effects.valid_bits = parse_rate(next());
            else if (key == "--shaper") effects.shaper = next();
            else if (key == "--taps") effects.taps = parse_rate(next());
            else if (key == "--pcm-backend") effects.pcm_backend = next();
            else if (key == "--monitor-rate") monitor_rate = parse_rate(next());
            else if (key == "--monitor-bits") monitor_bits = parse_rate(next());
            else if (key == "--start-ms") start_ms = parse_rate(next());
            else if (key == "--dsd-monitor") dsd_monitor = parse_rate(next());
            else if (key == "--sdm-preset") effects.sdm_preset = next();
            else if (key == "--sdm-modulator") effects.sdm_modulator = next();
            else if (key == "--sdm-dither") effects.sdm_dither = next();
            else if (key == "--stages") effects.stages = parse_rate(next());
            else if (key == "--headphone-preamp") effects.headphone_preamp_db = parse_number(next());
            else if (key == "--peq-boost") effects.peq_preamp_db = parse_number(next());
            else if (key == "--eq") effects.eq.push_back({parse_number(next()), parse_number(next()), parse_number(next())});
            else if (key == "--eq-type") effects.eq.push_back({parse_number(next()), parse_number(next()),
                parse_number(next()), parse_rate(next())});
            else if (key == "--cancel-after-check") {
                cancel = [remaining = parse_rate(next())]() mutable {
                    if (!remaining) return true;
                    --remaining;
                    return false;
                };
            } else throw std::invalid_argument("unknown DSP option");
        }
        const ProbeFile input(argv[1], O_RDONLY | _O_BINARY);
        const ProbeFile output(argv[2], O_RDWR | O_CREAT | _O_BINARY);
        if (dsd_monitor && !monitor_rate) {
            std::cout << rlplayer::android::render_dsd(input.get(), output.get(), dsd_monitor, cancel,
                effects.sdm_preset, effects) << '\n';
            return 0;
        }
        const auto publish = [&](uint64_t frames) { if (monitor_rate) std::cerr << "written " << frames << '\n'; };
        rlplayer::android::InitialFacts initial;
        if (monitor_rate) initial = [](const std::string& facts) { std::cerr << "initial " << facts << '\n'; };
        std::cout << (dsd_monitor
            ? rlplayer::android::render_dsd_monitor(input.get(), output.get(), dsd_monitor, monitor_rate,
                                                   effects, cancel, publish, [&](uint64_t frames) {
                                                       std::cerr << "scanned " << frames << '\n';
                                                   }, initial)
            : rlplayer::android::render_wav(input.get(), output.get(), rate, argv[4], audit, effects, cancel,
                                            monitor_rate, monitor_rate ? std::function<void(uint64_t)>(publish)
                                                                         : std::function<void(uint64_t)>(),
                                            monitor_bits, initial, start_ms)) << '\n';
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
