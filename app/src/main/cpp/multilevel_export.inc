// SPDX-License-Identifier: GPL-3.0-or-later
// The RLMULTI v1 byte layout follows RLPlayer 3.6.12, src/audio/multilevel_file.h.
// Generate genuine AHM levels. Trim the filter latency and keep the source duration.
void multilevel_export(int in, int out, unsigned bits, unsigned multiple, unsigned order,
                       const std::function<bool()>& cancelled) {
    using namespace rta::dsp;
    const auto w = inspect_wav(in, check_render_files(in,out).size);
    if (file_info(out).size || !w.frames || w.channels > 2 || w.rate > 384000 ||
        (w.rate % 44100 && w.rate % 48000) || (bits != 6 && bits != 8) ||
        (order != 5 && order != 7) || !dsd_rate_flag(multiple))
        throw std::invalid_argument("多电平导出需要空目标和 44.1/48 kHz 家族的单或双声道 WAV");
    uint32_t rate=(w.rate%44100?48000u:44100u)*multiple;
    const uint64_t count=(w.frames*rate+w.rate/2)/w.rate;
    if(!count || count>((1ull<<31)-4096)/w.channels)
        throw std::runtime_error("多电平实验文件超过 2 GiB，请选择短曲或降低倍率");
    check_cancelled(cancelled);

    ResamplerConfig cfg;
    cfg.inRate=w.rate;cfg.outRate=rate;cfg.channels=w.channels;
    cfg.totalTaps=1;cfg.autoTaps=true;cfg.attenDb=120;cfg.transition=.12;
    cfg.allowAutomaticCascade=true;
    if(plan_resampler(cfg).designPeakBytes>kMaxDesignBytes)
        throw std::runtime_error("此组合的滤波器超过内存上限");
    PolyphaseResampler filter(cfg);
    uint64_t head=std::llround(filter.latencyInputSamples()*rate/w.rate);
    const int levels=1<<bits;
    std::unique_ptr<SdmModulator> mods[2];
    SdmConfig mc;
    mc.fs=rate;mc.family=ModulatorFamily::Ahm;mc.ahmBits=bits;mc.oneBitOutput=false;
    mc.cutoffHz=100000.;mc.order=order;mc.ditherLsb=.0005;
    for(unsigned ch=0;ch<w.channels;++ch){
        mods[ch]=std::make_unique<SdmModulator>(mc);
        if(mods[ch]->levels()!=levels||mods[ch]->levels_clamped())
            throw std::runtime_error("无法保留指定电平数");
    }

    const std::string meta=R"({"kind":"offline-real-AHM-multilevel","not_dac_transport":true,"filter":"Android polyphase","attenDb":120,"transition":0.12,"cutoffHz":100000,"ditherLsb":0.0005,"tail":"trimmed"})";
    std::array<uint8_t,128> header{};
    auto put=[](uint8_t* p,uint64_t v,unsigned bytes){
        for(unsigned k=0;k<bytes;++k){p[k]=uint8_t(v);v>>=8;}
    };
    auto field=[&](int off,uint64_t v,unsigned width){put(header.data()+off,v,width);};
    std::memcpy(header.data(),"RLMULTI",7);
    field(8,1,2);field(10,128,2);field(12,0x01020304,4);
    field(16,rate,8);field(24,w.channels,4);field(28,bits,2);
    field(30,order,2);field(32,mods[0]->effectiveOrder(),2);
    field(34,levels,2);field(36,levels,2);field(38,1,2);
    field(40,w.rate,4);field(44,meta.size(),4);field(48,w.frames,8);
    field(56,count,8);field(72,count,8);field(80,count*w.channels,8);
    uint64_t digest=14695981039346656037ull,offset=0;
    auto append=[&](const uint8_t* p,size_t n){
        for(size_t i=0;i<n;++i)digest=(digest^p[i])*1099511628211ull;
        write_at(out,offset,p,n);offset+=n;
    };
    append(header.data(),header.size());append(reinterpret_cast<const uint8_t*>(meta.data()),meta.size());

    rta::audio::AudioBuffer source;
    source.channels=w.channels;source.rate=w.rate;source.bits=w.bits;
    std::vector<double> xs[2],ys[2];
    std::vector<uint8_t> inputBytes,codes;
    uint64_t pos=0,written=0;
    while(written<count){
        check_cancelled(cancelled);
        size_t n=pos<w.frames?std::min<uint64_t>(128,w.frames-pos):128;
        if(pos<w.frames)read_pcm(in,w,pos,n,inputBytes,source);
        for(unsigned ch=0;ch<w.channels;++ch){
            xs[ch].assign(n,0);
            if(pos<w.frames)for(size_t i=0;i<n;++i)xs[ch][i]=source.sample(i,ch);
            ys[ch].resize(filter.maxOutFrames(n));
        }
        const double* input[]={xs[0].data(),xs[1].data()};
        double* output[]={ys[0].data(),ys[1].data()};
        size_t frames=filter.process(input,n,output);
        size_t drop=std::min<uint64_t>(head,frames);head-=drop;
        size_t take=std::min<uint64_t>(count-written,frames-drop);
        pos+=n;
        if(!take)continue;
        codes.resize(take*w.channels);
        for(unsigned ch=0;ch<w.channels;++ch)
            mods[ch]->process_block(ys[ch].data()+drop,take,[&](size_t i,double y){
                double code=(y+1)*(levels-1)*.5;
                if(!std::isfinite(code)||code<-.00001||code>levels-1+.00001
                        ||std::abs(code-std::round(code))>.00001)
                    throw std::runtime_error("量化结果不在多电平网格上");
                codes[i*w.channels+ch]=uint8_t(std::lround(code));
            });
        append(codes.data(),codes.size());written+=take;
    }
    check_cancelled(cancelled);
    std::array<uint8_t,32> footer{};
    std::memcpy(footer.data(),"RLENDv1",7);
    put(footer.data()+8,count,8);put(footer.data()+16,count*w.channels,8);put(footer.data()+24,digest,8);
    write_at(out,offset,footer.data(),footer.size());
}
