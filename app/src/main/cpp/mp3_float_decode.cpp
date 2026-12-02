#include <jni.h>

#include <algorithm>
#include <array>
#include <bit>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <limits>
#include <sys/stat.h>
#include <unistd.h>

#define DR_MP3_IMPLEMENTATION
#define DR_MP3_NO_STDIO
#define DR_MP3_FLOAT_OUTPUT
#include "vendor/dr_libs/dr_mp3.h"

namespace {
constexpr uint64_t kMaxPcmBytes = 512ull * 1024 * 1024;
struct Input {
    int fd;
    int64_t start, length, position = 0;
    JNIEnv* env;
    jobject cancellation;
    jmethodID cancelled;
    bool failed = false;

    bool interrupted() const {
        return env->CallBooleanMethod(cancellation, cancelled) || env->ExceptionCheck();
    }
};

size_t read(void* data, void* buffer, size_t count) {
    auto& in = *static_cast<Input*>(data);
    if (in.interrupted()) { in.failed = true; return 0; }
    count = std::min<uint64_t>(count, in.length - in.position);
    size_t done = 0;
    while (done < count) {
        ssize_t n = pread(in.fd, static_cast<uint8_t*>(buffer) + done, count - done, in.start + in.position);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) { in.failed = true; break; }
        in.position += n;
        done += n;
    }
    return done;
}

drmp3_bool32 seek(void* data, int offset, drmp3_seek_origin origin) {
    auto& in = *static_cast<Input*>(data);
    const int64_t base = origin == DRMP3_SEEK_END ? in.length : origin == DRMP3_SEEK_CUR ? in.position : 0;
    if (offset < -base || offset > in.length - base) return DRMP3_FALSE;
    in.position = base + offset;
    return DRMP3_TRUE;
}

drmp3_bool32 tell(void* data, drmp3_int64* cursor) {
    *cursor = static_cast<Input*>(data)->position;
    return DRMP3_TRUE;
}

bool write(int fd, const void* data, size_t count, int64_t offset) {
    auto* bytes = static_cast<const uint8_t*>(data);
    while (count) {
        ssize_t n = pwrite(fd, bytes, count, offset);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        count -= n;
        bytes += n;
        offset += n;
    }
    return true;
}

void little(uint8_t* target, uint32_t value, size_t size) {
    for (size_t i = 0; i < size; i++) target[i] = (value >> (8 * i)) & 255;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_rlplayer_android_NativeDsp_decodeMp3Float(JNIEnv* env, jclass, jint fd, jlong start,
        jlong length, jint output, jint max_frames, jint rate, jint channels, jobject cancelled) {
    jclass supplier = env->GetObjectClass(cancelled);
    jmethodID check = env->GetMethodID(supplier, "getAsBoolean", "()Z");
    if (!check) return 0;
    struct stat input_info{}, output_info{};
    if (start < 0 || length < 4 || length > INT32_MAX || max_frames < 0 ||
            fstat(fd, &input_info) != 0 || fstat(output, &output_info) != 0 ||
            !S_ISREG(input_info.st_mode) || !S_ISREG(output_info.st_mode) ||
            start > input_info.st_size || length > input_info.st_size - start ||
            (input_info.st_dev == output_info.st_dev && input_info.st_ino == output_info.st_ino)) return 0;
    Input in{fd, start, length, 0, env, cancelled, check};
    uint8_t first[4];
    if (read(&in, first, sizeof(first)) != sizeof(first)) return 0;
    if (std::memcmp(first, "ID3", 3) != 0 && !(first[0] == 0xff && (first[1] & 0xe6) == 0xe2)) return 0;
    in.position = 0;
    drmp3 mp3{};
    if (!drmp3_init(&mp3, read, seek, tell, nullptr, &in, nullptr)) return 0;
    struct Cleanup {
        drmp3& mp3;
        ~Cleanup() { drmp3_uninit(&mp3); }
    } cleanup{mp3};
    if (mp3.channels < 1 || mp3.channels > 2 || mp3.channels != channels || mp3.sampleRate != rate
            || mp3.sampleRate < 8000 || mp3.sampleRate > 48000) return 0;

    static_assert(sizeof(float) == 4 && std::numeric_limits<float>::is_iec559 &&
                  std::endian::native == std::endian::little);
    std::array<float, 8192> pcm;
    uint64_t frames = 0;
    const uint32_t stride = mp3.channels * sizeof(float);
    while (!in.interrupted() && (max_frames == 0 || frames < static_cast<uint64_t>(max_frames))) {
        uint64_t count = pcm.size() / mp3.channels;
        if (max_frames > 0) count = std::min(count, max_frames - frames);
        count = drmp3_read_pcm_frames_f32(&mp3, count, pcm.data());
        if (!count) break;
        if (mp3.mp3FrameChannels != channels || mp3.mp3FrameSampleRate != rate ||
                (frames + count) * stride > kMaxPcmBytes ||
                !write(output, pcm.data(), count * stride, 44 + frames * stride)) return 0;
        frames += count;
    }
    if (in.failed || in.interrupted() || !frames) return 0;
    if (max_frames == 0 && mp3.totalPCMFrameCount != UINT64_MAX &&
            frames + mp3.delayInPCMFrames + mp3.paddingInPCMFrames != mp3.totalPCMFrameCount) return 0;
    uint8_t header[44]{};
    const uint32_t bytes = static_cast<uint32_t>(frames * stride);
    std::memcpy(header, "RIFF", 4);
    std::memcpy(header + 8, "WAVEfmt ", 8);
    std::memcpy(header + 36, "data", 4);
    little(header + 4, 36 + bytes, 4);
    little(header + 16, 16, 4);
    little(header + 20, 3, 2);
    little(header + 22, mp3.channels, 2);
    little(header + 24, mp3.sampleRate, 4);
    little(header + 28, mp3.sampleRate * stride, 4);
    little(header + 32, stride, 2);
    little(header + 34, 32, 2);
    little(header + 40, bytes, 4);
    if (!write(output, header, sizeof(header), 0) || ftruncate(output, 44 + bytes) != 0) return 0;
    return static_cast<jlong>(frames);
}
