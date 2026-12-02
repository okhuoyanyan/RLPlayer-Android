// Exact finite form of the PC six-stage R=4 packed DSD CIC.
#pragma once
#include <algorithm>
#include <array>
#include <bit>
#include <cstring>
#include <cstdint>
#include <vector>

namespace rlplayer::android::dsd_cic {
struct Tables {
    std::array<int16_t, 520> values{};
    std::array<int, 20> sums{};
    std::array<int, 19> weights{};
    constexpr Tables() {
        weights[0] = 1;
        for (size_t stage = 0; stage < 6; ++stage)
            for (int i = 18; i >= 0; --i)
                for (int k = 1; k <= 3 && k <= i; ++k) weights[i] += weights[i-k];
        for (int i = 0; i < 19; ++i) sums[i+1] = sums[i] + weights[i];
        for (unsigned i = 0; i < 520; ++i) {
            const unsigned start = i < 256 ? 0 : i < 512 ? 8 : 16;
            const unsigned value = i < 256 ? i : i < 512 ? i - 256 : i - 512;
            for (unsigned k = 0; k < 8 && start + k < 19; ++k)
                if (value & (1u << k)) values[i] += weights[start+k];
        }
    }
};
inline constexpr Tables tables;
static_assert(tables.sums[19] == 4096);

struct Block {
    std::vector<uint8_t> data;
    uint64_t consumed = 0;
    size_t bits = 0, stride = 0;
    unsigned channels = 0;
    bool zero = false;
    size_t first() const { return (4 - (consumed & 3)) & 3; }
    size_t count() const { return (bits + 3 - first()) / 4; }
};

class Stream {
public:
    const Block& prepare(const std::vector<std::vector<uint8_t>>& planes, unsigned channels, size_t bits, bool zero = false) {
        block_.channels = channels;
        block_.bits = bits;
        block_.stride = 3 + (bits + 7) / 8;
        block_.zero = zero;
        block_.data.resize(block_.stride * channels);
        for (unsigned ch = 0; ch < channels; ++ch) {
            auto* out = block_.data.data() + block_.stride * ch;
            const uint32_t old = history_[ch];
            out[0] = static_cast<uint8_t>(old >> 16);
            out[1] = static_cast<uint8_t>(old >> 8);
            out[2] = static_cast<uint8_t>(old);
            if (zero) {
                std::fill_n(out + 3, block_.stride - 3, 0);
            } else {
                std::copy_n(planes[ch].data(), block_.stride - 3, out + 3);
                uint32_t next = 0;
                for (size_t i = bits + 24 - 24; i < bits + 24; ++i)
                    next = (next << 1) | ((out[i / 8] >> (7 - (i % 8))) & 1);
                history_[ch] = next;
            }
        }
        return block_;
    }
    void advance() { block_.consumed += block_.bits; }
private:
    Block block_{};
    std::array<uint32_t, 2> history_{};
};

namespace detail {
inline uint32_t load_be(const uint8_t* address) {
    uint32_t word;
    std::memcpy(&word, address, sizeof(word));
    if constexpr (std::endian::native == std::endian::little) return __builtin_bswap32(word);
    return word;
}

inline unsigned window_sum(uint32_t code) {
    return tables.values[code & 255] + tables.values[256 + ((code >> 8) & 255)] + tables.values[512 + (code >> 16)];
}

// Two 19-bit windows share 15 bits. A 23-bit key is split into 7/7/5
// contributions plus their common 4-bit shift. Each table packs two
// independent sums; both sums stay <= 4096 so their lanes cannot carry.
struct PairTables {
    alignas(64) std::array<uint32_t, 2048> lo{}, mid{};
    alignas(64) std::array<uint32_t, 512> hi{};
    static constexpr uint32_t make(unsigned start, unsigned bits, unsigned value) {
        unsigned old = 0, next = 0;
        for (unsigned i = 0; i < bits; ++i) {
            if (value & (1u << (i + 4))) old += tables.weights[start + i];
            if (value & (1u << i)) next += tables.weights[start + i];
        }
        return (old << 16) | next;
    }
    constexpr PairTables() {
        for (unsigned i = 0; i < lo.size(); ++i) { lo[i] = make(0, 7, i); mid[i] = make(7, 7, i); }
        for (unsigned i = 0; i < hi.size(); ++i) hi[i] = make(14, 5, i);
    }
};
inline constexpr PairTables pair_tables{};

template<unsigned first>
inline void process_steady(const Block& block, const uint8_t* data, int16_t* output) {
    size_t i = first, n = 0;
    const size_t count = block.count();
    // The old window substitutes zero-valued samples for missing history.
    // Only the very first 19 input bits and the first 19 bits of each
    // explicit zero padding block require the two normalization terms.
    while (n < count && (block.zero ? i < 18 : block.consumed < 18 && i < 18 - block.consumed)) {
        const auto code = (load_be(data + (i >> 3)) >> (7 - (i & 7))) & 0x7ffff;
        const int upper = tables.sums[std::min<uint64_t>(19, block.consumed + i + 1)];
        const int lower = block.zero ? tables.sums[std::min<size_t>(19, i + 1)] : 0;
        output[n++] = static_cast<int16_t>(2 * static_cast<int>(window_sum(code)) - upper + lower);
        i += 4;
    }
    if (block.zero) {
        if (n < count) std::fill(output + n, output + count, 0);
        return;
    }
    if ((i & 4) && n < count) {
        const auto code = (load_be(data + (i >> 3)) >> (3 - first)) & 0x7ffff;
        output[n++] = static_cast<int16_t>(2 * static_cast<int>(window_sum(code)) - 4096);
        i += 4;
    }
    size_t byte = i >> 3;
    for (; n + 1 < count; n += 2, ++byte) {
        const uint32_t windows = load_be(data + byte) >> (3 - first);
        const uint32_t sums = pair_tables.lo[windows & 2047] + pair_tables.mid[(windows >> 7) & 2047]
            + pair_tables.hi[(windows >> 14) & 511];
        output[n] = static_cast<int16_t>(2 * static_cast<int>(sums >> 16) - 4096);
        output[n + 1] = static_cast<int16_t>(2 * static_cast<int>(sums & 65535) - 4096);
    }
    if (n < count) {
        const uint32_t code = (load_be(data + byte) >> (7 - first)) & 0x7ffff;
        output[n] = static_cast<int16_t>(2 * static_cast<int>(window_sum(code)) - 4096);
    }
}
} // namespace detail

inline void process_cpu(const Block& block, unsigned channel, int16_t* output) {
    const uint8_t* data = block.data.data() + block.stride * channel;
    switch (block.first()) {
        case 0: return detail::process_steady<0>(block, data, output);
        case 1: return detail::process_steady<1>(block, data, output);
        case 2: return detail::process_steady<2>(block, data, output);
        default: return detail::process_steady<3>(block, data, output);
    }
}
}
