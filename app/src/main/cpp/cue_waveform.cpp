// SPDX-License-Identifier: GPL-3.0-or-later
#include "thread_cancel.h"

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <limits>
#include <memory>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#define DR_FLAC_NO_STDIO
#define DR_FLAC_NO_OGG
#include "vendor/dr_libs/dr_flac.h"

namespace {

struct SparseInput {
    static constexpr size_t byte_budget = 16 * 1024 * 1024;
    int fd;
    off_t length;
    const rlplayer::android::ThreadCancellation& cancellation;
    off_t position = 0;
    size_t bytes_read = 0;
    bool exhausted = false;
};

size_t read_flac(void* user, void* destination, size_t count) {
    auto& input = *static_cast<SparseInput*>(user);
    if (input.cancellation.interrupted() || input.position >= input.length || input.exhausted) return 0;
    count = std::min<uint64_t>(count, static_cast<uint64_t>(input.length - input.position));
    if (count > SparseInput::byte_budget - input.bytes_read) {
        input.exhausted = true;
        return 0;
    }
    ssize_t got;
    do { got = pread(input.fd, destination, count, input.position); } while (got < 0 && errno == EINTR);
    if (got <= 0) return 0;
    input.position += got;
    input.bytes_read += static_cast<size_t>(got);
    return static_cast<size_t>(got);
}

drflac_bool32 seek_flac(void* user, int offset, drflac_seek_origin origin) {
    auto& input = *static_cast<SparseInput*>(user);
    off_t base;
    switch (origin) {
        case DRFLAC_SEEK_SET: base = 0; break;
        case DRFLAC_SEEK_CUR: base = input.position; break;
        case DRFLAC_SEEK_END: base = input.length; break;
        default: return DRFLAC_FALSE;
    }
    if ((offset >= 0 && offset > input.length - base) || (offset < 0 && base < -static_cast<int64_t>(offset)))
        return DRFLAC_FALSE;
    input.position = base + offset;
    return DRFLAC_TRUE;
}

drflac_bool32 tell_flac(void* user, drflac_int64* position) {
    *position = static_cast<SparseInput*>(user)->position;
    return DRFLAC_TRUE;
}

uint64_t cd_frame(jlong cue, unsigned rate) {
    if (cue < 0 || static_cast<uint64_t>(cue) > std::numeric_limits<uint64_t>::max() / rate)
        throw std::invalid_argument("CUE 波形位置超出范围");
    return static_cast<uint64_t>(cue) * rate / 75;
}

void require_sparse(const SparseInput& input) {
    input.cancellation.require_running();
    if (input.exhausted) throw std::runtime_error("该 FLAC 随机定位读取过多，已跳过波形");
}

std::vector<float> peaks(SparseInput& input, jlong first75, jlong end75, jint expected_rate, size_t columns) {
    std::unique_ptr<drflac, decltype(&drflac_close)> reader(
        drflac_open(read_flac, seek_flac, tell_flac, &input, nullptr), &drflac_close);
    require_sparse(input);
    if (!reader || !reader->sampleRate || !reader->totalPCMFrameCount || reader->channels < 1 || reader->channels > 2
            || (reader->bitsPerSample != 16 && reader->bitsPerSample != 24))
        throw std::runtime_error("CUE 波形需要可定位的单或双声道 16/24 位 FLAC");
    if (expected_rate > 0 && static_cast<unsigned>(expected_rate) != reader->sampleRate)
        throw std::runtime_error("FLAC 波形采样率与曲库不一致，请重扫目录");
    const uint64_t first = cd_frame(first75, reader->sampleRate);
    const uint64_t end = end75 == -1 ? reader->totalPCMFrameCount : cd_frame(end75, reader->sampleRate);
    if (first >= end || end > reader->totalPCMFrameCount)
        throw std::runtime_error("FLAC 波形分轨超出音源");
    const uint64_t length = end - first;
    // FLAC frame counts are 36-bit. The bounded column count makes these products safe.
    if (length > (uint64_t{1} << 36)) throw std::runtime_error("FLAC 波形帧数无效");
    constexpr uint64_t sample_limit = 128;
    std::vector<int32_t> values(sample_limit * reader->channels);
    std::vector<float> result(columns);
    uint64_t next = 0;
    for (size_t column = 0; column < columns; ++column) {
        require_sparse(input);
        const uint64_t left = first + length * column / columns;
        const uint64_t right = first + length * (column + 1) / columns;
        const uint64_t count = std::min(sample_limit, std::max(uint64_t{1}, right - left));
        const uint64_t start = left + (right > left + count ? (right - left - count) / 2 : 0);
        if (next != start && !drflac_seek_to_pcm_frame(reader.get(), start)) {
            require_sparse(input);
            throw std::runtime_error("无法定位 FLAC 波形采样点");
        }
        const auto got = drflac_read_pcm_frames_s32(reader.get(), count, values.data());
        require_sparse(input);
        if (got != count) throw std::runtime_error("FLAC 波形采样超出源文件");
        next = start + count;
        int64_t peak = 0;
        for (uint64_t i = 0; i < count * reader->channels; ++i) {
            const int64_t sample = values[i];
            peak = std::max(peak, sample < 0 ? -sample : sample);
        }
        result[column] = static_cast<float>(peak / 2147483648.0);
    }
    return result;
}
} // namespace

extern "C" JNIEXPORT jfloatArray JNICALL
Java_org_rlplayer_android_CueTrackSource_sparseFlacWaveform(JNIEnv* env, jclass, jint fd, jlong first75,
                                                            jlong end75, jint expected_rate, jint columns) {
    try {
        if (columns < 1 || columns > 2048) throw std::invalid_argument("CUE 波形列数超出范围");
        struct stat info{};
        if (fstat(fd, &info) != 0 || info.st_size <= 0) throw std::runtime_error("无法读取 FLAC 文件长度");
        const rlplayer::android::ThreadCancellation cancellation(env);
        SparseInput input{fd, info.st_size, cancellation};
        char magic[4]{};
        if (pread(fd, magic, 4, 0) != 4 || magic[0] != 'f' || magic[1] != 'L' || magic[2] != 'a' || magic[3] != 'C')
            throw std::runtime_error("CUE 稀疏波形只接受 FLAC");
        auto result = peaks(input, first75, end75, expected_rate, static_cast<size_t>(columns));
        jfloatArray output = env->NewFloatArray(columns);
        if (output) env->SetFloatArrayRegion(output, 0, columns, result.data());
        return output;
    } catch (const rlplayer::android::RenderInterrupted& stopped) {
        rlplayer::android::throw_java_io(env, stopped.what(), true);
    } catch (const std::exception& failure) {
        rlplayer::android::throw_java_io(env, failure.what());
    }
    return nullptr;
}
