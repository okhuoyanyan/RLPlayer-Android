// SPDX-License-Identifier: GPL-3.0-or-later
#include "wav_render.h"
#include "thread_cancel.h"
#include "android_adreno_fir.h"
#include "android_fixed_fir.h"

#include <jni.h>
#include <algorithm>
#include <exception>
#include <optional>
#include <stdexcept>

namespace rlplayer::android { StreamPcmInput streaming_flac(int fd, const std::function<bool()>& cancelled, bool bounded = false); }

namespace {

class JniString {
public:
    JniString(JNIEnv* env, jstring value)
        : env_(env), value_(value), utf_(value ? env->GetStringUTFChars(value, nullptr) : nullptr) {}
    ~JniString() {
        if (utf_) env_->ReleaseStringUTFChars(value_, utf_);
    }

    JniString(const JniString&) = delete;
    JniString& operator=(const JniString&) = delete;

    const char* get() const { return utf_ ? utf_ : ""; }

private:
    JNIEnv* env_;
    jstring value_;
    const char* utf_;
};

template <typename ReadNames>
jobjectArray java_names(JNIEnv* env, ReadNames get_names) {
    try {
        const auto names = get_names();
        const jclass string_type = env->FindClass("java/lang/String");
        if (!string_type) return nullptr;
        const auto result = env->NewObjectArray(static_cast<jsize>(names.size()), string_type, nullptr);
        if (!result) return nullptr;
        for (jsize i = 0; i < static_cast<jsize>(names.size()); ++i) {
            const jstring name = env->NewStringUTF(names[static_cast<size_t>(i)]);
            if (!name) return nullptr;
            env->SetObjectArrayElement(result, i, name);
            env->DeleteLocalRef(name);
            if (env->ExceptionCheck()) return nullptr;
        }
        return result;
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
        return nullptr;
    }
}

jstring render_java(JNIEnv* env, jint input, jint output, jint rate, jstring preset,
                    const rlplayer::android::Effects& effects) {
    if (rate < 0) throw std::invalid_argument("WAV 输出采样率不能为负数");
    const JniString name(env, preset);
    if (env->ExceptionCheck()) return nullptr;
    const rlplayer::android::ThreadCancellation cancellation(env);
    const auto result = rlplayer::android::render_wav(input, output, static_cast<uint32_t>(rate),
        name.get(), false, effects, [&] { return cancellation.interrupted(); });
    return env->NewStringUTF(result.c_str());
}

} // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_presetNames(JNIEnv* env, jclass) {
    return java_names(env, rlplayer::android::preset_names);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedPresetNames(JNIEnv* env, jclass) {
    return java_names(env, rlplayer::android::supported_preset_names);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_exactPresetNames(JNIEnv* env, jclass) {
    return java_names(env, rlplayer::android::exact_preset_names);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedPresetNamesForRate(JNIEnv* env, jclass, jint rate) {
    return java_names(env, [rate] { return rlplayer::android::supported_preset_names_for_rate(rate); });
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_exactPresetNamesForRate(JNIEnv* env, jclass, jint rate) {
    return java_names(env, [rate] { return rlplayer::android::exact_preset_names_for_rate(rate); });
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedPresetNamesForRates(JNIEnv* env, jclass, jint in, jint out) {
    return java_names(env, [=] { return rlplayer::android::supported_preset_names_for_rates(in, out); });
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_exactPresetNamesForRates(JNIEnv* env, jclass, jint in, jint out) {
    return java_names(env, [=] { return rlplayer::android::exact_preset_names_for_rates(in, out); });
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedPhaseMixValues(JNIEnv* env, jclass, jint in, jint out, jstring preset) {
    try {
        const JniString name(env, preset);
        if (env->ExceptionCheck()) return nullptr;
        const auto values = rlplayer::android::supported_phase_values(in, out, name.get());
        const auto count = static_cast<jsize>(values.size());
        const auto result = env->NewDoubleArray(count);
        if (result && count) env->SetDoubleArrayRegion(result, 0, count, values.data());
        return result;
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedPcmShapers(JNIEnv* env, jclass, jint valid_bits) {
    return java_names(env, [valid_bits] { return rlplayer::android::supported_pcm_shapers(valid_bits); });
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderWav(JNIEnv* env, jclass, jint input_fd,
                                               jint output_fd, jint rate, jstring preset) {
    try {
        return render_java(env, input_fd, output_fd, rate, preset, {});
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
    return nullptr;
}

static jstring render_advanced(JNIEnv* env, jint input_fd,
       jint output_fd, jint rate, jstring preset, jdouble volume, jdouble headroom,
       jstring crossfeed, jdoubleArray bands, jdouble phase_mix,
       jint output_bits, jint valid_bits, jstring shaper, jint taps, jstring backend,
       jint monitor_rate = 0, jint dsd_multiple = 0, jobject frames_written = nullptr,
       jobject peak_scan = nullptr, jint monitor_bits = 0, jobject initial_facts = nullptr,
       bool typed_eq = false, jint stages = 0, jdouble headphone_preamp = 0, jdouble peq_preamp = 0,
       jstring sdm_modulator = nullptr, jstring sdm_dither = nullptr, jlong start_ms = 0,
       bool input_flac = false, jint raw_ring = 0, jlong raw_start = 0,
       jobject before_write = nullptr, jlong source_first = 0, jlong source_end = 0,
       jstring sdm_execution = nullptr, bool input_dsd = false, jdoubleArray tuning = nullptr, jint ir_fd = -1) {
    try {
        const JniString mode(env, crossfeed);
        const JniString noise_mode(env, shaper);
        if (env->ExceptionCheck()) return nullptr;
        auto effects = rlplayer::android::Effects{volume, headroom, mode.get(), {}, phase_mix};
        effects.output_bits = static_cast<unsigned>(output_bits);
        effects.valid_bits = static_cast<unsigned>(valid_bits);
        effects.shaper = noise_mode.get();
        effects.taps = static_cast<unsigned>(taps);
        effects.stages = static_cast<unsigned>(stages);
        effects.headphone_preamp_db = headphone_preamp;
        effects.peq_preamp_db = peq_preamp;
        if (tuning) {
            const int n=env->GetArrayLength(tuning);
            if (n!=9&&n!=11) throw std::invalid_argument("音乐台参数不完整");
            double p[11]{};
            env->GetDoubleArrayRegion(tuning, 0, n, p);
            effects.atten_db=p[9]; effects.transition=p[10];
            if (env->ExceptionCheck()) return nullptr;
            if ((p[3] != 0 && p[3] != 1) || (p[4] != 0 && p[4] != 1)
                || (p[5] != 0 && p[5] != 1 && p[5] != 2)) throw std::invalid_argument("未知音效模式");
            effects.cross_hz = p[0]; effects.cross_db = p[1]; effects.listen_db = p[2];
            effects.loudness = p[3] != 0; effects.isp = p[4] != 0; effects.cleanup = int(p[5]);
            effects.noise_floor = p[6]; effects.strength = p[7]; effects.max_reduction = p[8];
        }
        effects.ir_fd = ir_fd;
        if (dsd_multiple && (effects.loudness || effects.isp || effects.cleanup || ir_fd >= 0))
            throw std::invalid_argument("请切回 PCM 使用所选音效");
        if (backend) {
            const JniString backend_name(env, backend);
            if (env->ExceptionCheck()) return nullptr;
            effects.pcm_backend = backend_name.get();
        }
        const auto count = bands ? env->GetArrayLength(bands) : 0;
        const jsize stride = typed_eq ? 4 : 3;
        constexpr jsize max_values = 4 * rlplayer::android::kMaxCombinedEqBands;
        effects.combined_eq = typed_eq;
        const auto limit = typed_eq ? rlplayer::android::kMaxCombinedEqBands : rlplayer::android::kMaxEqBands;
        if (count > stride * limit || count % stride != 0)
            throw std::invalid_argument("参数均衡段数或数据长度无效");
        if (count) {
            jdouble values[max_values]{};
            env->GetDoubleArrayRegion(bands, 0, count, values);
            if (env->ExceptionCheck()) return nullptr;
            for (jsize i = 0; i < count; i += stride) {
                const auto type = typed_eq ? values[i + 3] : 0;
                if (type != 0 && type != 1 && type != 2)
                    throw std::invalid_argument("未知的均衡滤波类型");
                effects.eq.push_back({values[i], values[i + 1], values[i + 2], static_cast<unsigned>(type)});
            }
        }
        if (!monitor_rate && !dsd_multiple) return render_java(env, input_fd, output_fd, rate, preset, effects);
        if (rate < 0 || monitor_rate < 0 || monitor_bits < 0 || dsd_multiple < 0 || (dsd_multiple && rate))
            throw std::invalid_argument("试听采样率参数无效");
        const JniString preset_name(env, preset);
        const JniString modulation(env, sdm_modulator);
        const JniString modulation_dither(env, sdm_dither);
        if (env->ExceptionCheck()) return nullptr;
        if (dsd_multiple) {
            effects.sdm_preset = preset_name.get();
            effects.sdm_modulator = modulation.get();
            effects.sdm_dither = modulation_dither.get();
        }
        const rlplayer::android::ThreadCancellation cancellation(env);
        const auto cancelled = [&] { return cancellation.interrupted(); };
        if (!monitor_rate) {
            const auto result = rlplayer::android::render_dsd(input_fd, output_fd, dsd_multiple,
                cancelled, effects.sdm_preset, effects);
            return env->NewStringUTF(result.c_str());
        }
        const auto callback = [env](jobject consumer) -> std::function<void(uint64_t)> {
            if (!consumer) return {};
            const auto type = env->GetObjectClass(consumer);
            if (!type) throw rlplayer::android::RenderInterrupted();
            const auto method = env->GetMethodID(type, "accept", "(J)V");
            if (!method) throw rlplayer::android::RenderInterrupted();
            env->DeleteLocalRef(type);
            return [env, consumer, method](uint64_t frames) {
                env->CallVoidMethod(consumer, method, static_cast<jlong>(frames));
                if (env->ExceptionCheck()) throw rlplayer::android::RenderInterrupted();
            };
        };
        const auto publish = callback(frames_written);
        rlplayer::android::InitialFacts facts;
        if (initial_facts) {
            const auto type = env->GetObjectClass(initial_facts);
            if (!type) return nullptr;
            const auto method = env->GetMethodID(type, "accept", "(Ljava/lang/Object;)V");
            env->DeleteLocalRef(type);
            if (!method) return nullptr;
            facts = [env, initial_facts, method](const std::string& json) {
                const auto message = env->NewStringUTF(json.c_str());
                if (!message) throw rlplayer::android::RenderInterrupted();
                env->CallVoidMethod(initial_facts, method, message);
                env->DeleteLocalRef(message);
                if (env->ExceptionCheck()) throw rlplayer::android::RenderInterrupted();
            };
        }
        // DSD is intrinsically 1-bit, so its bit-width option controls only
        // decoded monitoring PCM. PCM itself keeps the preset's quantizer.
        if (dsd_multiple && monitor_bits) effects.output_bits = static_cast<unsigned>(monitor_bits);
        std::optional<rlplayer::android::StreamPcmInput> streamed;
        if (input_flac) streamed.emplace(rlplayer::android::streaming_flac(input_fd, cancelled));
        if (input_dsd) streamed.emplace(rlplayer::android::streaming_dsd_pcm(input_fd, cancelled));
        if (raw_ring) {
            if (raw_ring < 0 || raw_start < 0 || source_first < 0 || source_end < 0)
                throw std::invalid_argument("Invalid network audio or native DSD ring request");
            rlplayer::android::DsdTranscodeMonitor ring{};
            ring.rate = monitor_rate;
            ring.bits = monitor_bits;
            ring.progress = publish;
            ring.initial = facts;
            ring.start_frame = static_cast<uint64_t>(raw_start);
            ring.ring_frames = static_cast<size_t>(raw_ring);
            ring.before_write = callback(before_write);
            const JniString execution(env, sdm_execution);
            if (env->ExceptionCheck()) return nullptr;
            ring.sdm_execution = execution.get();
            const auto result = dsd_multiple
                ? rlplayer::android::render_pcm_dsd_wire(input_fd, output_fd, dsd_multiple, effects,
                    ring, cancelled, streamed ? &*streamed : nullptr, source_first, source_end)
                : rlplayer::android::render_wav(input_fd, output_fd, rate, preset_name.get(), false, effects, cancelled,
                    monitor_rate, publish, static_cast<unsigned>(monitor_bits), facts,
                    static_cast<uint64_t>(std::max<jlong>(0, start_ms)), streamed ? &*streamed : nullptr,
                    &ring, source_first, source_end);
            return env->NewStringUTF(result.c_str());
        }
        const auto result = dsd_multiple
            ? rlplayer::android::render_dsd_monitor(input_fd, output_fd, dsd_multiple,
                monitor_rate, effects, cancelled, publish, callback(peak_scan), facts)
            : rlplayer::android::render_wav(input_fd, output_fd, rate, preset_name.get(),
                false, effects, cancelled, monitor_rate, publish, static_cast<unsigned>(monitor_bits), facts,
                static_cast<uint64_t>(std::max<jlong>(0, start_ms)), streamed ? &*streamed : nullptr);
        return env->NewStringUTF(result.c_str());
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderWavAdvanced(JNIEnv* env, jclass, jint in, jint out,
       jint rate, jstring preset, jdouble volume, jdouble headroom, jstring crossfeed,
       jdoubleArray bands, jdouble mix, jint output_bits, jint valid_bits, jstring shaper) {
    return render_advanced(env, in, out, rate, preset, volume, headroom, crossfeed, bands, mix,
                           output_bits, valid_bits, shaper, 0, nullptr);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderWavAdvancedWithTaps(JNIEnv* env, jclass, jint in, jint out,
       jint rate, jstring preset, jdouble volume, jdouble headroom, jstring crossfeed,
       jdoubleArray bands, jdouble mix, jint output_bits, jint valid_bits, jstring shaper, jint taps) {
    return render_advanced(env, in, out, rate, preset, volume, headroom, crossfeed, bands, mix,
                           output_bits, valid_bits, shaper, taps, nullptr);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderWavAdvancedWithBackend(JNIEnv* env, jclass, jint in, jint out,
       jint rate, jstring preset, jdouble volume, jdouble headroom, jstring crossfeed,
       jdoubleArray bands, jdouble mix, jint output_bits, jint valid_bits, jstring shaper, jint taps,
       jstring backend) {
    return render_advanced(env, in, out, rate, preset, volume, headroom, crossfeed, bands, mix,
                           output_bits, valid_bits, shaper, taps, backend);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderMonitor(JNIEnv* env, jclass, jint in, jint out,
       jint rate, jint monitor_rate, jint dsd_multiple, jstring preset, jdouble volume,
       jdouble headroom, jstring crossfeed, jdoubleArray bands, jdouble mix, jint output_bits,
       jint valid_bits, jstring shaper, jint taps, jstring backend, jobject frames_written) {
    if (monitor_rate <= 0) {
        rlplayer::android::throw_java_io(env, "试听需要明确的正数 PCM 采样率");
        return nullptr;
    }
    return render_advanced(env, in, out, rate, preset, volume, headroom, crossfeed, bands, mix,
                           output_bits, valid_bits, shaper, taps, backend,
                           monitor_rate, dsd_multiple, frames_written);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderMonitorWithScan(JNIEnv* env, jclass, jint in, jint out,
       jint rate, jint monitor_rate, jint dsd_multiple, jstring preset, jdouble volume,
       jdouble headroom, jstring crossfeed, jdoubleArray bands, jdouble mix, jint output_bits,
       jint valid_bits, jstring shaper, jint taps, jstring backend, jobject frames_written,
       jobject peak_scan) {
    if (monitor_rate <= 0) {
        rlplayer::android::throw_java_io(env, "试听需要明确的正数 PCM 采样率");
        return nullptr;
    }
    return render_advanced(env, in, out, rate, preset, volume, headroom, crossfeed, bands, mix,
                           output_bits, valid_bits, shaper, taps, backend,
                           monitor_rate, dsd_multiple, frames_written, peak_scan);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderMonitorWithSink(JNIEnv* env, jclass, jint in, jint out,
       jint rate, jint monitor_rate, jint dsd_multiple, jstring preset, jdouble volume,
       jdouble headroom, jstring crossfeed, jdoubleArray bands, jdouble mix, jint output_bits,
       jint valid_bits, jstring shaper, jint taps, jstring backend, jint monitor_bits,
       jobject frames_written, jobject peak_scan) {
    if (monitor_rate <= 0) {
        rlplayer::android::throw_java_io(env, "试听需要明确的正数 PCM 采样率");
        return nullptr;
    }
    return render_advanced(env, in, out, rate, preset, volume, headroom, crossfeed, bands, mix,
                           output_bits, valid_bits, shaper, taps, backend,
                           monitor_rate, dsd_multiple, frames_written, peak_scan, monitor_bits);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderMonitorWithFacts(JNIEnv* env, jclass, jint in, jint out,
       jint rate, jint monitor_rate, jint dsd_multiple, jstring preset, jdouble volume,
       jdouble headroom, jstring crossfeed, jdoubleArray bands, jdouble mix, jint output_bits,
       jint valid_bits, jstring shaper, jint taps, jstring backend, jint monitor_bits,
       jobject frames_written, jobject peak_scan, jobject initial_facts) {
    if (monitor_rate <= 0) {
        rlplayer::android::throw_java_io(env, "试听需要明确的正数 PCM 采样率");
        return nullptr;
    }
    return render_advanced(env, in, out, rate, preset, volume, headroom, crossfeed, bands, mix,
                           output_bits, valid_bits, shaper, taps, backend, monitor_rate,
                           dsd_multiple, frames_written, peak_scan, monitor_bits, initial_facts);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderWithTypedEq(JNIEnv* env, jclass, jint in, jint out,
       jint rate, jint monitor_rate, jint dsd_multiple, jstring preset, jdouble volume,
       jdouble headroom, jstring crossfeed, jdoubleArray bands, jdouble mix, jint output_bits,
       jint valid_bits, jstring shaper, jint taps, jstring backend, jint monitor_bits,
       jobject frames_written, jobject peak_scan, jobject initial_facts, jint stages, jdouble headphone_preamp,
       jdouble peq_preamp, jstring sdm_modulator, jstring sdm_dither, jlong start_ms, jboolean input_flac,
       jint raw_ring, jlong raw_start, jobject before_write, jlong source_first, jlong source_end,
       jstring sdm_execution, jboolean input_dsd, jdoubleArray tuning, jint ir_fd) {
    return render_advanced(env, in, out, rate, preset, volume, headroom, crossfeed, bands, mix,
                           output_bits, valid_bits, shaper, taps, backend, monitor_rate,
                           dsd_multiple, frames_written, peak_scan, monitor_bits, initial_facts, true, stages,
                           headphone_preamp, peq_preamp, sdm_modulator, sdm_dither, start_ms, input_flac == JNI_TRUE,
                           raw_ring, raw_start, before_write, source_first, source_end, sdm_execution, input_dsd == JNI_TRUE, tuning, ir_fd);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_pcmFilterInfoWithStages(JNIEnv* env, jclass, jint in, jint out,
       jint channels, jint bits, jstring preset, jint taps, jint stages) {
    try {
        const JniString name(env, preset);
        if (env->ExceptionCheck()) return nullptr;
        const auto info = rlplayer::android::pcm_filter_info(in, out, channels, bits, name.get(), taps, stages);
        return env->NewStringUTF(info.c_str());
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_pcmFilterInfo(JNIEnv* env, jclass owner, jint in, jint out,
       jint channels, jint bits, jstring preset, jint taps) {
    return Java_org_rlplayer_android_NativeDsp_pcmFilterInfoWithStages(env, owner, in, out, channels, bits, preset, taps, 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_rlplayer_android_NativeDsp_supportedDsdExportMask(JNIEnv*, jclass, jint rate, jint channels) {
    return static_cast<jint>(rlplayer::android::supported_dsd_export_mask(rate, channels));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedSdmPresetNames(JNIEnv* env, jclass) {
    return java_names(env, rlplayer::android::supported_sdm_preset_names);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedSdmPresetNamesForLevel(JNIEnv* env, jclass, jint level) {
    return java_names(env, [level] { return rlplayer::android::supported_sdm_preset_names_for_level(level); });
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedSdmPresetNamesForSource(JNIEnv* env, jclass, jint rate, jint level,
        jint channels, jint stages) {
    return java_names(env, [=] { return rlplayer::android::supported_sdm_preset_names_for_source(rate, level, channels, stages); });
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_rlplayer_android_NativeDsp_supportedSdmModulatorNames(JNIEnv* env, jclass, jint level) {
    return java_names(env, [level] { return rlplayer::android::supported_sdm_modulator_names(level); });
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_sdmFilterInfoWithStages(JNIEnv* env, jclass, jint rate, jint multiple,
                                               jint channels, jint bits, jstring preset, jint stages) {
    try {
        const JniString name(env, preset);
        if (env->ExceptionCheck()) return nullptr;
        const auto result = rlplayer::android::sdm_filter_info(rate, multiple, channels, bits, name.get(), stages);
        return env->NewStringUTF(result.c_str());
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_sdmFilterInfo(JNIEnv* env, jclass owner, jint rate, jint multiple,
                                               jint channels, jint bits, jstring preset) {
    return Java_org_rlplayer_android_NativeDsp_sdmFilterInfoWithStages(env, owner, rate, multiple, channels, bits, preset, 0);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_transcodeDsd(JNIEnv* env, jclass, jint input, jint output, jint multiple,
        jstring modulator, jstring dither) {
    try {
        const JniString mod(env, modulator), noise(env, dither);
        if (env->ExceptionCheck()) return nullptr;
        rlplayer::android::Effects effects;
        effects.sdm_modulator = mod.get();
        effects.sdm_dither = noise.get();
        const rlplayer::android::ThreadCancellation cancellation(env);
        const auto result = rlplayer::android::transcode_dsd(input, output, multiple, effects,
                [&] { return cancellation.interrupted(); });
        return env->NewStringUTF(result.c_str());
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderDsdWithPreset(JNIEnv* env, jclass, jint input, jint output, jint multiple,
                                                       jstring preset) {
    try {
        const rlplayer::android::ThreadCancellation cancellation(env);
        const JniString name(env, preset);
        if (env->ExceptionCheck()) return nullptr;
        const auto result = rlplayer::android::render_dsd(input, output, multiple,
            [&] { return cancellation.interrupted(); }, name.get());
        return env->NewStringUTF(result.c_str());
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderDsd(JNIEnv* env, jclass owner, jint input, jint output, jint multiple) {
    return Java_org_rlplayer_android_NativeDsp_renderDsdWithPreset(env, owner, input, output, multiple, nullptr);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderDsd64(JNIEnv* env, jclass owner, jint input, jint output) {
    return Java_org_rlplayer_android_NativeDsp_renderDsd(env, owner, input, output, 64);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_probeDsd(JNIEnv* env, jclass, jint input) {
    try {
        const auto result = rlplayer::android::probe_dsd(input);
        return result.empty() ? nullptr : env->NewStringUTF(result.c_str());
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_decodeDsdPcm(JNIEnv* env, jclass, jint input, jint output, jboolean familyBaseRate) {
    try {
        const rlplayer::android::ThreadCancellation cancellation(env);
        const auto result = rlplayer::android::decode_dsd_pcm(input, output, [&] { return cancellation.interrupted(); },
                                                            familyBaseRate == JNI_TRUE);
        return env->NewStringUTF(result.c_str());
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_org_rlplayer_android_NativeDsp_downmixStereoPcm(JNIEnv* env, jclass, jint input, jint output, jboolean flacLayout) {
    try {
        const rlplayer::android::ThreadCancellation cancellation(env);
        rlplayer::android::downmix_stereo_pcm(input, output, flacLayout == JNI_TRUE,
                                             [&] { return cancellation.interrupted(); });
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_rlplayer_android_NativeDsp_prepareClockPcm(JNIEnv* env, jclass, jint input, jint output, jint rate, jboolean flacLayout) {
    try {
        const rlplayer::android::ThreadCancellation cancellation(env);
        rlplayer::android::prepare_clock_pcm(input, output, rate, flacLayout == JNI_TRUE,
                                             [&] { return cancellation.interrupted(); });
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_rlplayer_android_NativeDsp_multilevel(JNIEnv* env, jclass, jint input, jint output, jint bits, jint multiple, jint order) {
    try {
        const rlplayer::android::ThreadCancellation cancellation(env);
        rlplayer::android::multilevel_export(input, output, bits, multiple, order,
                                             [&] { return cancellation.interrupted(); });
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_openClProbe(JNIEnv* env, jclass) {
    using namespace rlplayer::android;
    try {
        auto session = adreno_fir::Session::open();
        if (!session) return env->NewStringUTF("{\"available\":false,\"reason\":\"opencl_unavailable\"}");
        const std::vector<std::vector<int64_t>> phases{{1ll << 62, -(1ll << 62)}};
        const std::vector<std::vector<int64_t>> history{{1ll << 24, -(1ll << 24)}};
        const std::vector<int> bases{0, 1}, active{0, 0};
        const fixed_fir::Block block{phases, history, bases, active, 1, 1, 2};
        std::vector<fixed_fir::Accumulator> actual;
        if (!adreno_fir::Session::dispatch(session.get(), block, actual) || actual.size() != 2)
            return env->NewStringUTF("{\"available\":false,\"reason\":\"opencl_test_dispatch_failed\"}");
        if (actual[0].lo != 0 || actual[0].hi != (uint64_t{1} << 22) || actual[1].lo != 0
            || actual[1].hi != (uint64_t{0} - (uint64_t{1} << 23)))
            return env->NewStringUTF("{\"available\":false,\"reason\":\"opencl_test_accumulator_mismatch\"}");
        const auto quote = [](const std::string& value) {
            std::string result = "\"";
            for (unsigned char c : value) {
                if (c < 0x20) continue;
                if (c == '"' || c == '\\') result += '\\';
                result += static_cast<char>(c);
            }
            return result + '"';
        };
        const auto result = "{\"available\":true,\"exactAccumulator\":true,\"backend\":\"adreno\",\"device\":"
            + quote(session->device_name()) + ",\"driver\":" + quote(session->driver_version()) + "}";
        return env->NewStringUTF(result.c_str());
    } catch (const std::exception&) {
        return env->NewStringUTF("{\"available\":false,\"reason\":\"opencl_test_failed\"}");
    }
}

static jstring render_dsd_stream(JNIEnv* env, jint input, jint output, jint multiple,
        jint rate, jint bits, jstring modulator, jstring dither, jstring backend,
        jstring sdm_execution, jlong start_frame, jint ring_frames, jobject before_write, jobject progress,
        jobject initial, jobject prefer_cpu = nullptr, jobject work_hints = nullptr) {
    try {
        const JniString mod(env, modulator), noise(env, dither), device(env, backend), execution(env, sdm_execution);
        if (env->ExceptionCheck()) return nullptr;
        rlplayer::android::Effects effects;
        effects.sdm_modulator = mod.get();
        effects.sdm_dither = noise.get();
        rlplayer::android::DsdTranscodeMonitor monitor{static_cast<uint32_t>(rate), static_cast<unsigned>(bits),
            device.get(), {}, {}};
        if (sdm_execution) monitor.sdm_execution = execution.get();
        if (start_frame < 0 || ring_frames < 0) throw std::invalid_argument("invalid DSD ring position");
        monitor.start_frame = static_cast<uint64_t>(start_frame);
        monitor.ring_frames = static_cast<size_t>(ring_frames);
        const auto long_callback = [env](jobject callback) -> std::function<void(uint64_t)> {
            if (!callback) return {};
            const auto type = env->GetObjectClass(callback);
            if (!type) throw rlplayer::android::RenderInterrupted();
            const auto method = env->GetMethodID(type, "accept", "(J)V");
            env->DeleteLocalRef(type);
            if (!method) throw rlplayer::android::RenderInterrupted();
            return [env, callback, method](uint64_t frames) {
                env->CallVoidMethod(callback, method, static_cast<jlong>(frames));
                if (env->ExceptionCheck()) throw rlplayer::android::RenderInterrupted();
            };
        };
        monitor.progress = long_callback(progress);
        monitor.before_write = long_callback(before_write);
        if (work_hints) {
            const auto type = env->GetObjectClass(work_hints);
            if (!type) return nullptr;
            const auto method = env->GetMethodID(type, "onCpuWork", "(IIJJ)I");
            env->DeleteLocalRef(type);
            if (!method) return nullptr;
            monitor.cpu_work_hint = [env, work_hints, method](int first, int second, int64_t period, int64_t actual) {
                const auto active = env->CallIntMethod(work_hints, method, static_cast<jint>(first),
                        static_cast<jint>(second), static_cast<jlong>(period), static_cast<jlong>(actual));
                if (env->ExceptionCheck()) throw rlplayer::android::RenderInterrupted();
                return active;
            };
        }
        if (prefer_cpu) {
            const auto type = env->GetObjectClass(prefer_cpu);
            if (!type) return nullptr;
            const auto method = env->GetMethodID(type, "getAsBoolean", "()Z");
            env->DeleteLocalRef(type);
            if (!method) return nullptr;
            monitor.prefer_cpu_interpolation = [env, prefer_cpu, method] {
                const auto selected = env->CallBooleanMethod(prefer_cpu, method);
                if (env->ExceptionCheck()) throw rlplayer::android::RenderInterrupted();
                return selected == JNI_TRUE;
            };
        }
        if (initial) {
            const auto type = env->GetObjectClass(initial);
            if (!type) return nullptr;
            const auto method = env->GetMethodID(type, "accept", "(Ljava/lang/Object;)V");
            env->DeleteLocalRef(type);
            if (!method) return nullptr;
            monitor.initial = [env, initial, method](const std::string& facts) {
                const auto text = env->NewStringUTF(facts.c_str());
                if (!text) throw rlplayer::android::RenderInterrupted();
                env->CallVoidMethod(initial, method, text);
                env->DeleteLocalRef(text);
                if (env->ExceptionCheck()) throw rlplayer::android::RenderInterrupted();
            };
        }
        const rlplayer::android::ThreadCancellation cancellation(env);
        const auto cancelled = [&] { return cancellation.interrupted(); };
        const auto result = multiple == 0 && monitor.backend == "raw-dsd-source"
            ? rlplayer::android::stream_dsd_wire(input, output, monitor, cancelled)
            : rlplayer::android::transcode_dsd(input, output, multiple, effects, cancelled, &monitor);
        return env->NewStringUTF(result.c_str());
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsdStream_render(JNIEnv* env, jclass, jint input, jint output, jint multiple,
        jint rate, jint bits, jstring modulator, jstring dither, jstring backend, jobject progress, jobject initial) {
    return render_dsd_stream(env, input, output, multiple, rate, bits, modulator, dither, backend,
            nullptr, 0, 0, nullptr, progress, initial);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsdStream_renderWithSdm(JNIEnv* env, jclass, jint input, jint output, jint multiple,
        jint rate, jint bits, jstring modulator, jstring dither, jstring backend, jstring execution,
        jobject progress, jobject initial) {
    return render_dsd_stream(env, input, output, multiple, rate, bits, modulator, dither, backend,
            execution, 0, 0, nullptr, progress, initial);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsdStream_renderRing(JNIEnv* env, jclass, jint input, jint output, jint multiple,
        jint rate, jint bits, jstring modulator, jstring dither, jstring backend, jstring execution, jlong start_frame,
        jint ring_frames, jobject before_write, jobject progress, jobject initial) {
    return render_dsd_stream(env, input, output, multiple, rate, bits, modulator, dither, backend,
            execution, start_frame, ring_frames, before_write, progress, initial);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsdStream_renderManagedRing(JNIEnv* env, jclass, jint input, jint output, jint multiple,
        jint rate, jint bits, jstring modulator, jstring dither, jstring backend, jstring execution, jlong start_frame,
        jint ring_frames, jobject before_write, jobject progress, jobject initial, jobject prefer_cpu) {
    return render_dsd_stream(env, input, output, multiple, rate, bits, modulator, dither, backend,
            execution, start_frame, ring_frames, before_write, progress, initial, prefer_cpu);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsdStream_renderHintedRing(JNIEnv* env, jclass, jint input, jint output, jint multiple,
        jint rate, jint bits, jstring modulator, jstring dither, jstring backend, jstring execution, jlong start_frame,
        jint ring_frames, jobject before_write, jobject progress, jobject initial, jobject prefer_cpu, jobject work_hints) {
    return render_dsd_stream(env, input, output, multiple, rate, bits, modulator, dither, backend,
            execution, start_frame, ring_frames, before_write, progress, initial, prefer_cpu, work_hints);
}

static jstring render_cue(JNIEnv* env, jint input_fd, jint output_fd, jlong first, jlong end,
                         jint expected_rate, jboolean flac, jobject consumer, bool bounded, bool downmix = false) {
    try {
        if (first < 0 || end <= first || expected_rate <= 0 || !consumer)
            throw std::invalid_argument("无效的 CUE 样本范围");
        const auto type = env->GetObjectClass(consumer);
        if (!type) return nullptr;
        const auto method = env->GetMethodID(type, "accept", "(J)V");
        env->DeleteLocalRef(type);
        if (!method) return nullptr;
        const rlplayer::android::ThreadCancellation cancellation(env);
        const auto cancelled = [&] { return cancellation.interrupted(); };
        std::optional<rlplayer::android::StreamPcmInput> decoded;
        if (flac == JNI_TRUE) decoded.emplace(rlplayer::android::streaming_flac(input_fd, cancelled, bounded));
        const auto result = rlplayer::android::render_cue_pcm(input_fd, output_fd, first, end, expected_rate,
                cancelled, [env, consumer, method](uint64_t frames) {
                    env->CallVoidMethod(consumer, method, static_cast<jlong>(frames));
                    if (env->ExceptionCheck()) throw rlplayer::android::RenderInterrupted();
                }, decoded ? &*decoded : nullptr, downmix);
        return env->NewStringUTF(result.c_str());
    } catch (const rlplayer::android::RenderInterrupted& error) {
        rlplayer::android::throw_java_io(env, error.what(), true);
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env, error.what());
    }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderCuePcm(JNIEnv* env, jclass, jint input_fd, jint output_fd,
        jlong first, jlong end, jint rate, jboolean flac, jobject consumer) {
    return render_cue(env, input_fd, output_fd, first, end, rate, flac, consumer, false);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderCuePcmBounded(JNIEnv* env, jclass, jint input_fd, jint output_fd,
        jlong first, jlong end, jint rate, jboolean flac, jobject consumer) {
    return render_cue(env, input_fd, output_fd, first, end, rate, flac, consumer, true);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_renderDsdCuePcm(JNIEnv* env, jclass, jint input_fd, jint output_fd,
        jlong first, jlong end, jint rate, jboolean flac, jobject consumer) {
    return render_cue(env, input_fd, output_fd, first, end, rate, flac, consumer, false, true);
}

#include "dsd_stream_cpu_probe.h"

extern "C" JNIEXPORT void JNICALL
Java_org_rlplayer_android_NativeDsdStream_configureCpuProbe(JNIEnv* env, jclass, jboolean enabled,
        jint left, jint right) {
    using namespace rlplayer::android::dsd_cpu_probe;
    if (!enabled) {
        configure(false, -1, -1);
        return;
    }
    if (left == -2 && right == -2) {
        try {
            const auto cores = performance_cores();
            configure(true, cores[0], cores[1]);
        } catch (const std::exception&) {
            configure(true, -1, -1);
        }
        return;
    }
    if ((left == -1 && right == -1) || (left >= 0 && right >= 0 && left < 127 && right < 127 && left != right)) {
        configure(true, left, right);
        return;
    }
    const auto exception = env->FindClass("java/lang/IllegalArgumentException");
    if (exception) env->ThrowNew(exception, "invalid CPU probe cores");
}

extern "C" JNIEXPORT void JNICALL
Java_org_rlplayer_android_NativeDsdStream_configureRingHistoryProbe(JNIEnv*, jclass, jboolean enabled) {
    rlplayer::android::dsd_cpu_probe::ring_history.store(enabled != 0, std::memory_order_relaxed);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_inspectHeadphoneIr(JNIEnv* env, jclass, jint fd) {
    try { return env->NewStringUTF(rlplayer::android::inspect_headphone_ir(fd).c_str()); }
    catch (const std::exception& e) { rlplayer::android::throw_java_io(env, e.what()); return nullptr; }
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_measureFir(JNIEnv* env, jclass, jint in, jint out, jstring preset,
        jint taps, jint stages, jdouble mix, jdouble atten, jdouble transition) {
    try {
        const JniString name(env,preset);
        if(env->ExceptionCheck())return nullptr;
        auto s=rlplayer::android::measure_fir(in,out,name.get(),taps,stages,mix,atten,transition);
        return env->NewStringUTF(s.c_str());
    } catch (const std::exception& error) {
        rlplayer::android::throw_java_io(env,error.what());
        return nullptr;
    }
}
