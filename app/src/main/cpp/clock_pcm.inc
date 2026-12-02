// Offline rational conversion before the streaming engine. Remove FIR startup
// delay and flush exactly the rounded source duration, including short tracks.
void prepare_clock_pcm(int in, int out, unsigned rate, bool canonical,
                       const std::function<bool()>& cancelled) {
    const auto w=inspect_wav(in,check_render_files(in,out).size);
    if(!rate)rate=w.rate;
    if(rate<8000||rate>768000||w.rate<8000||w.rate>768000)
        throw std::invalid_argument("采样率超出转换范围");
    unsigned mask=canonical?flac_surround_mask(w.channels):w.channel_mask;
    if(w.channels>2&&!known_stereo_mix(w.channels,mask)&&
        !(w.channels==4&&(canonical||mask==0x33||mask==0x603)))
        throw std::invalid_argument("无法确认声道顺序，请提供带有声道标记的音源");
    auto dest=w;
    dest.rate=rate;dest.channels=std::min(2u,unsigned(w.channels));
    dest.bits=dest.valid_bits=32;dest.floating=false;dest.frame_bytes=dest.channels*4;
    WavWriter writer(out,dest,rate);
    using namespace rta::dsp;
    std::unique_ptr<PolyphaseResampler> filter;
    if(rate!=w.rate){
        ResamplerConfig cfg;
        cfg.inRate=w.rate;cfg.outRate=rate;cfg.channels=dest.channels;
        cfg.totalTaps=1;cfg.attenDb=120;cfg.transition=.12;cfg.autoTaps=true;
        cfg.allowAutomaticCascade=true;
        if(plan_resampler(cfg).designPeakBytes>kMaxDesignBytes)
            throw std::runtime_error("时钟转换的内存需求过大");
        filter=std::make_unique<PolyphaseResampler>(cfg);
        writer.drop_head(std::llround(filter->latencyInputSamples()*rate/w.rate));
    }
    const uint64_t expected=(w.frames*rate+w.rate/2)/w.rate;
    rta::audio::AudioBuffer source,block;
    source.channels=w.channels;source.rate=w.rate;source.bits=w.bits;
    block.channels=dest.channels;block.rate=rate;block.bits=32;
    std::vector<uint8_t> bytes;
    std::vector<double> xs[2],ys[2];
    uint64_t pos=0;
    while(writer.frames()<expected){
        check_cancelled(cancelled);
        size_t n=pos<w.frames?std::min<uint64_t>(2048,w.frames-pos):2048;
        if(pos<w.frames)read_pcm(in,w,pos,n,bytes,source);
        for(unsigned ch=0;ch<dest.channels;ch++){
            xs[ch].assign(n,0);
            if(pos<w.frames)for(size_t i=0;i<n;i++){
                double x=source.sample(i,ch);
                if(w.channels>2){
                    constexpr double side=.7071067811865475;
                    if(w.channels==4)x=(x+side*source.sample(i,2+ch))/(1+side);
                    else{
                        double surrounds=source.sample(i,2)+source.sample(i,4+ch);
                        if(w.channels==8)surrounds+=source.sample(i,6+ch);
                        x=(x+side*surrounds)/(1+side*(w.channels==6?2:3));
                    }
                }
                xs[ch][i]=x;
            }
            if(filter)ys[ch].resize(filter->maxOutFrames(n));
        }
        const double* input[]={xs[0].data(),xs[1].data()};
        double* output[]={ys[0].data(),ys[1].data()};
        size_t got=filter?filter->process(input,n,output):n;
        got=std::min<uint64_t>(got,expected-writer.frames()+writer.pending_head());
        block.raw.resize(got*dest.channels);
        for(size_t i=0;i<got;i++)for(unsigned ch=0;ch<dest.channels;ch++)
            block.setSample(i,ch,filter?output[ch][i]:input[ch][i]);
        writer.append(block,got);
        pos+=n;
    }
    writer.finish();
}
