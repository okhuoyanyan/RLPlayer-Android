#include <jni.h>
#include "thread_cancel.h"
#include "wav_render.h"

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdio>
#include <memory>
#include <stdexcept>
#include <string>
#include <unistd.h>

#define DR_FLAC_IMPLEMENTATION
#define DR_FLAC_NO_STDIO
#define DR_FLAC_NO_OGG
#include "vendor/dr_libs/dr_flac.h"

namespace {

using File = std::unique_ptr<FILE, decltype(&std::fclose)>;

File borrowFile(int fd, const char* mode) {
    const int ownedFd = dup(fd);
    if (ownedFd < 0) throw std::runtime_error("无法访问 FLAC 解码文件");
    FILE* file = fdopen(ownedFd, mode);
    if (!file) {
        close(ownedFd);
        throw std::runtime_error("无法打开 FLAC 解码文件");
    }
    return File(file, &std::fclose);
}

size_t readFlac(void* file, void* data, size_t size) {
    return std::fread(data, 1, size, static_cast<FILE*>(file));
}

drflac_bool32 seekFlac(void* file, int offset, drflac_seek_origin origin) {
    int whence = SEEK_SET;
    if (origin == DRFLAC_SEEK_CUR) whence = SEEK_CUR;
    else if (origin == DRFLAC_SEEK_END) whence = SEEK_END;
    return fseeko(static_cast<FILE*>(file), offset, whence) == 0;
}

drflac_bool32 tellFlac(void* file, drflac_int64* offset) {
    *offset = ftello(static_cast<FILE*>(file));
    return *offset >= 0;
}

void writeBytes(FILE* file, const void* data, size_t size) {
    if (std::fwrite(data, 1, size, file) != size) throw std::runtime_error("FLAC 解码文件写入失败");
}

void u16(FILE* file, uint16_t value) {
    const uint8_t bytes[] = {static_cast<uint8_t>(value), static_cast<uint8_t>(value >> 8)};
    writeBytes(file, bytes, sizeof(bytes));
}

void u32(FILE* file, uint32_t value) {
    const uint8_t bytes[] = {static_cast<uint8_t>(value), static_cast<uint8_t>(value >> 8),
                             static_cast<uint8_t>(value >> 16), static_cast<uint8_t>(value >> 24)};
    writeBytes(file, bytes, sizeof(bytes));
}

void writeHeader(FILE* file, const drflac& flac, uint32_t size) {
    const auto stride = static_cast<uint16_t>(flac.channels * (flac.bitsPerSample / 8));
    constexpr uint32_t masks[] = {0, 0x4, 0x3, 0x7, 0x33, 0x37, 0x3f, 0x70f, 0x63f};
    const bool extensible = flac.channels > 2;
    writeBytes(file, "RIFF", 4);
    u32(file, (extensible ? 60 : 36) + size + (size & 1));
    writeBytes(file, "WAVEfmt ", 8);
    u32(file, extensible ? 40 : 16);
    u16(file, extensible ? 0xfffe : 1);
    u16(file, static_cast<uint16_t>(flac.channels));
    u32(file, flac.sampleRate);
    u32(file, flac.sampleRate * stride);
    u16(file, stride);
    u16(file, static_cast<uint16_t>(flac.bitsPerSample));
    if (extensible) {
        constexpr uint8_t pcmGuid[] = {1, 0, 0, 0, 0, 0, 16, 0, 128, 0, 0, 170, 0, 56, 155, 113};
        u16(file, 22);
        u16(file, static_cast<uint16_t>(flac.bitsPerSample));
        u32(file, masks[flac.channels]);
        writeBytes(file, pcmGuid, sizeof(pcmGuid));
    }
    writeBytes(file, "data", 4);
    u32(file, size);
}

int decode(int inputFd, int outputFd, const rlplayer::android::ThreadCancellation& cancellation) {
    cancellation.require_running();
    File input = borrowFile(inputFd, "rb");
    File output = borrowFile(outputFd, "wb");
    std::unique_ptr<drflac, decltype(&drflac_close)> flac(
        drflac_open(readFlac, seekFlac, tellFlac, input.get(), nullptr), &drflac_close);
    if (!flac) throw std::runtime_error("无法解析 FLAC 音轨");
    const unsigned bits = flac->bitsPerSample;
    if (bits != 16 && bits != 24) {
        throw std::runtime_error("目前支持 16 和 24 位 FLAC，所选文件为 " + std::to_string(bits) + " 位");
    }
    if (flac->channels == 0 || flac->channels > 8 || flac->sampleRate == 0) {
        throw std::runtime_error("FLAC 声道数或采样率无效");
    }
    const size_t sampleBytes = bits / 8;
    const uint64_t maxBytes = UINT32_MAX - (flac->channels > 2 ? 61u : 37u);
    const uint64_t maxFrames = maxBytes / (sampleBytes * flac->channels);
    if (flac->totalPCMFrameCount > maxFrames) throw std::runtime_error("FLAC 解码后超出 WAV 容量");
    writeHeader(output.get(), *flac, 0);

    constexpr size_t batch = 4096;
    std::vector<drflac_int32> samples(batch * flac->channels);
    std::vector<uint8_t> packed(batch * flac->channels * sampleBytes);
    uint64_t frames = 0;
    for (;;) {
        cancellation.require_running();
        const uint64_t decoded = drflac_read_pcm_frames_s32(flac.get(), batch, samples.data());
        if (decoded == 0) break;
        frames += decoded;
        if (frames > maxFrames) throw std::runtime_error("FLAC 解码后超出 WAV 容量");
        const size_t count = static_cast<size_t>(decoded) * flac->channels;
        for (size_t i = 0; i < count; ++i) {
            // dr_flac returns samples left-aligned in 32 bits. Keep every original bit.
            const uint32_t value = static_cast<uint32_t>(samples[i]) >> (32 - bits);
            for (size_t byte = 0; byte < sampleBytes; ++byte) {
                packed[i * sampleBytes + byte] = static_cast<uint8_t>(value >> (byte * 8));
            }
        }
        writeBytes(output.get(), packed.data(), count * sampleBytes);
    }
    if (std::ferror(input.get()) || frames == 0
        || (flac->totalPCMFrameCount != 0 && flac->totalPCMFrameCount != frames)) {
        throw std::runtime_error("完整解码的帧数与 FLAC 源文件不符");
    }
    const uint32_t size = static_cast<uint32_t>(frames * sampleBytes * flac->channels);
    const uint8_t zero = 0;
    if (size & 1) writeBytes(output.get(), &zero, 1);
    if (fseeko(output.get(), 0, SEEK_SET) != 0) throw std::runtime_error("无法写回 FLAC 解码文件头");
    writeHeader(output.get(), *flac, size);
    if (std::fflush(output.get()) != 0) throw std::runtime_error("FLAC 解码文件写入失败");
    return static_cast<int>(bits);
}

} // namespace

namespace rlplayer::android {
StreamPcmInput streaming_flac(int fd, const std::function<bool()>& cancelled, bool bounded) {
    struct Source {
        File input;
        std::unique_ptr<drflac, decltype(&drflac_close)> decoder{nullptr, &drflac_close};
        size_t budget = 12 * 1024 * 1024;
        std::function<bool()> cancelled;
        uint64_t next = 0;

        static size_t read_bounded(void* data, void* out, size_t bytes) {
            auto& self = *static_cast<Source*>(data);
            if (bytes > self.budget || (self.cancelled && self.cancelled())) return 0;
            size_t got = readFlac(self.input.get(), out, bytes);
            self.budget -= got;
            return got;
        }
        static drflac_bool32 seek_bounded(void* data, int offset, drflac_seek_origin origin) {
            auto& self = *static_cast<Source*>(data);
            if (!self.budget || (self.cancelled && self.cancelled())) return DRFLAC_FALSE;
            return seekFlac(self.input.get(), offset, origin);
        }
        static drflac_bool32 tell_bounded(void* data, drflac_int64* offset) {
            return tellFlac(static_cast<Source*>(data)->input.get(), offset);
        }

        Source(int descriptor, const std::function<bool()>& check, bool bounded)
            : input(borrowFile(descriptor, "rb")), cancelled(check) {
            decoder.reset(bounded ? drflac_open(read_bounded, seek_bounded, tell_bounded, this, nullptr)
                    : drflac_open(readFlac, seekFlac, tellFlac, input.get(), nullptr));
            if (bounded && decoder) decoder->_noBruteForceSeek = DRFLAC_TRUE;
        }
    };
    const auto source = std::make_shared<Source>(fd, cancelled, bounded);
    if (!source->decoder || !source->decoder->totalPCMFrameCount)
        throw std::runtime_error("无法确认可寻址 FLAC 的完整采样信息");
    const auto& decoder = *source->decoder;
    return StreamPcmInput{decoder.sampleRate, decoder.channels, decoder.bitsPerSample,
        decoder.totalPCMFrameCount, [source, cancelled, bounded](uint64_t frame, size_t count, std::vector<int32_t>& pcm) {
            auto* reader = source->decoder.get();
            if (source->next != frame && !drflac_seek_to_pcm_frame(reader, frame)) {
                if (cancelled && cancelled()) throw RenderInterrupted();
                if (bounded) throw std::runtime_error("FLAC 无法在短窗分析预算内定位");
                if (!drflac_seek_to_pcm_frame(reader, 0)) throw std::runtime_error("无法按采样帧定位 FLAC 音频");
                pcm.resize(4096 * reader->channels);
                for (uint64_t remaining = frame; remaining;) {
                    if (cancelled && cancelled()) throw RenderInterrupted();
                    const uint64_t batch = std::min<uint64_t>(remaining, 4096);
                    if (drflac_read_pcm_frames_s32(reader, batch, pcm.data()) != batch)
                        throw std::runtime_error("FLAC 实际数据与 STREAMINFO 长度不符");
                    remaining -= batch;
                }
            }
            pcm.resize(count * reader->channels);
            if (drflac_read_pcm_frames_s32(reader, count, pcm.data()) != count)
                throw std::runtime_error("FLAC 实际数据与 STREAMINFO 长度不符");
            const int32_t scale = 1 << (32 - reader->bitsPerSample);
            for (auto& sample : pcm) sample /= scale;
            source->next = frame + count;
        }};
}
} // namespace rlplayer::android

extern "C" JNIEXPORT jint JNICALL
Java_org_rlplayer_android_FlacPcm_decodeWav(JNIEnv* env, jclass, jint in, jint out) {
    try {
        return decode(in, out, rlplayer::android::ThreadCancellation(env));
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
    return 0;
}
