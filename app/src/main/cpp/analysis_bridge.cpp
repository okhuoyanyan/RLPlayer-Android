// SPDX-License-Identifier: GPL-3.0-or-later
#include "analysis_input.h"
#include "wav_render.h"
#include "thread_cancel.h"
#include "vendor/rlplayer-3.6.12/analysis/version_compare.h"
#include <bit>
#include <unistd.h>

namespace rlplayer::android {
StreamPcmInput streaming_flac(int, const std::function<bool()>&, bool);

namespace {
using namespace rta::analysis;
using Cancel = std::function<bool()>;

AnalysisInput load(int fd, const Cancel& cancelled) {
    char magic[4];
    if (pread(fd, magic, 4, 0) != 4) throw std::runtime_error("无法定位或读取音源");
    if (std::memcmp(magic, "fLaC", 4)) return analysis_wav(fd);
    auto s = streaming_flac(fd, cancelled, true);
    return {s.rate, s.channels, s.bits, s.frames, false,
        [s](size_t offset, size_t n, rta::audio::AudioBuffer& out) { s.read(offset,n,out.raw); }};
}

struct Track {
    AnalysisInput input;
    Cancel cancelled;
    uint32_t used = 0;
    unsigned rate() const { return input.rate; }
    int channels() const { return input.channels; }
    int bits() const { return input.floating ? 0 : input.bits; }
    bool streamed() const { return true; }
    bool isFloat() const { return input.floating; }
    size_t totalFrames() const { return input.frames; }
    size_t read(size_t i, size_t n, rta::audio::AudioBuffer& out) {
        if (cancelled()) throw RenderInterrupted();
        if (i >= totalFrames()) return 0;
        n = std::min(n, totalFrames()-i);
        out.rate=input.rate; out.channels=input.channels; out.bits=input.bits; out.isFloat=input.floating;
        input.read(i,n,out);
        if (out.frames()!=n) throw std::runtime_error("音源读取不完整");
        if (!isFloat()) for (auto x : out.raw) used |= uint32_t(x);
        return n;
    }
};

std::string quote(const std::string& s) {
    std::string out="\"";
    for (unsigned char c : s) {
        if (c=='"' || c=='\\') out+='\\';
        if (c=='\n') out+="\\n";
        else if (c>=32) out+=char(c);
    }
    return out+'"';
}

std::string num(double x) { return std::isfinite(x) ? std::to_string(x) : "null"; }

std::string metrics(const Track& src, const DynamicsResult& d, const QualityResult& q) {
    if (!d.valid || !q.valid) throw std::runtime_error("音源太短或没有可测量的信号");
    int activeBits=src.used ? src.bits()-std::countr_zero(src.used) : 0;
    return "{\"rate\":"+num(src.rate())+",\"bits\":"+num(src.bits())+",\"used\":"+num(activeBits)
        +",\"channels\":"+num(src.channels())+",\"dr\":"+num(d.drDb)+",\"peak\":"+num(d.peakDbfs)
        +",\"truePeak\":"+num(d.truePeakDbtp)+",\"lufs\":"+num(d.lufsIntegrated)+",\"lra\":"+num(d.lra)
        +",\"crest\":"+num(q.crestDb)+",\"rms\":"+num(q.rmsDbfs)+",\"clipped\":"+num(q.clippedPct)
        +",\"snr\":"+num(q.snrDb)+",\"floor\":"+num(q.noiseFloorDbfs)+",\"rolloff\":"+num(q.rolloff95Hz)
        +",\"centroid\":"+num(q.centroidHz)+",\"hf\":"+num(q.hfRatio10kDb)
        +",\"channelCorr\":"+(q.stereo?num(q.channelCorr):"null")
        +",\"monoLoss\":"+(q.stereo?num(q.monoLossDb):"null")
        +",\"thdn\":"+(q.thdnAvailable?num(q.thdnDb):"null")+",\"imd\":"+(q.imdAvailable?num(q.imdDb):"null");
}

std::string analyze(const std::vector<int>& fds, const Cancel& cancelled) {
    std::vector<Track> tracks;
    std::vector<Track*> refs;
    tracks.reserve(fds.size());
    for (int fd : fds) {
        auto in = load(fd,cancelled);
        if (!in.rate || !in.frames || in.frames > uint64_t(in.rate)*(fds.size()==1?10800:1800))
            throw std::runtime_error("音源为空或过长。单曲上限 3 小时，比较时每首上限 30 分钟");
        tracks.push_back({std::move(in),cancelled});
        refs.push_back(&tracks.back());
    }
    if (refs.size()==1) {
        Track& t=tracks[0];
        QualityResult q;
        DynamicsResult d;
        LosslessCheck l;
        std::string error;
        if (!analyze_window(t,0,t.totalFrames(),8192,q,d,&error,&l)) throw std::runtime_error(error);
        return "{\"versions\":["+metrics(t,d,q)+",\"seconds\":"+num(double(t.totalFrames())/t.rate())
            +",\"cutoff\":"+num(l.cutoffHz)+",\"verdict\":"+num(l.fakeVerdict)+",\"confidence\":"+num(l.confidence)
            +",\"reason\":"+quote(l.reason)+"}]}";
    }
    CompareOptions options;
    options.blockFrames=8192;
    auto cmp=compare_versions(refs,options);
    if (!cmp.ok || !cmp.sameTrack) throw std::runtime_error(cmp.error);
    score_versions(cmp);
    std::string out="{\"window\":"+num(cmp.windowSec)+",\"note\":"+quote(cmp.explanation)+",\"versions\":[";
    for (size_t i=0; i<refs.size(); ++i) {
        if (i) out+=",";
        const auto& v=cmp.versions.at(i);
        out+=metrics(*refs[i],v.dynamicsTimes,v.quality)+",\"lag\":"+num(v.lagSec)+",\"corr\":"+num(v.envCorr)
            +",\"cutoff\":"+num(v.spectralCutoffHz)+",\"verdict\":"+num(v.fakeVerdict)
            +",\"confidence\":"+num(v.cutoffConfidence)+",\"reason\":"+quote(v.cutoffReason)
            +",\"score\":"+num(cmp.scores.at(i))+"}";
    }
    return out+"]}";
}
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_rlplayer_android_NativeDsp_analyzeFiles(JNIEnv* env,jclass,jintArray inputs) {
    using namespace rlplayer::android;
    try {
        int n=inputs ? env->GetArrayLength(inputs) : 0;
        if(n<1 || n>4) throw std::invalid_argument("请选择 1 到 4 首录音");
        std::vector<jint> fds(n);
        env->GetIntArrayRegion(inputs,0,n,fds.data());
        if(env->ExceptionCheck()) return nullptr;
        const ThreadCancellation cancel(env);
        auto text=analyze(fds,[&]{return cancel.interrupted();});
        // The desktop explanations may contain non-BMP characters.
        jbyteArray bytes=env->NewByteArray(text.size());
        if(!bytes)return nullptr;
        env->SetByteArrayRegion(bytes,0,text.size(),reinterpret_cast<const jbyte*>(text.data()));
        jclass type=env->FindClass("java/lang/String");
        jmethodID ctor=env->GetMethodID(type,"<init>","([BLjava/lang/String;)V");
        return static_cast<jstring>(env->NewObject(type,ctor,bytes,env->NewStringUTF("UTF-8")));
    } catch (const RenderInterrupted& e) { throw_java_io(env,e.what(),true); }
    catch (const std::exception& e) { throw_java_io(env,e.what()); }
    return nullptr;
}
