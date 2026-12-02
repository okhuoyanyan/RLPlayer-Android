// Included in the rendering translation unit to share the exact filter planner.
static rta::dsp::FilterPreset tuned_filter(rta::dsp::FilterPreset f, double atten, double transition){
    if(atten!=0){
        if(!(atten>=60&&atten<=240))throw std::invalid_argument("阻带衰减须在 60–240 dB 之间");
        f.attenDb=atten;
    }
    if(transition!=0){
        if(!(transition>=.005&&transition<=.30))throw std::invalid_argument("过渡带须在 0.5%–30% 之间");
        f.transition=transition;
    }
    return f;
}
std::string measure_fir(unsigned in,unsigned out,std::string_view name,unsigned taps,unsigned stages,
                        double mix,double atten,double transition){
    using namespace rta::dsp;
    if(!in||out<=in||out%in)throw std::invalid_argument("请先选择 PCM 整数升频档");
    pcm_filter_info(in,out,1,24,name,taps,stages);
    auto f=tuned_filter(*find_preset(std::string(name),in>=88200),atten,transition);
    if(mix!=-1){
        auto phases=supported_phase_values(in,out,name);
        if(std::ranges::find(phases,mix)==phases.end())throw std::invalid_argument("混合相位值不可用");
    }
    rta::engine::PipelineConfig cfg;
    cfg.designPhaseMix=mix;
    auto plan=configure_filter(cfg,f,in,out,1,taps,stages).plan;
    ResamplerConfig r;
    r.inRate=in;r.outRate=out;r.channels=1;
    r.autoTaps=true;r.allowAutomaticCascade=true;r.designPhaseMix=mix;
    apply_preset(r,f);
    if(stages)r.twoStage=stages==2;
    if(taps)r.totalTaps=taps;
    PolyphaseResampler prepared(r);
    if(plan.M!=1||prepared.coefficient_count()!=plan.coefficientCount)
        throw std::logic_error("测量与播放系数不符");
    size_t n=32768;
    while(n<1048576 && n<8*prepared.tailInputSamples()*plan.L)n*=2;
    std::vector<double> db(n/2+1),ms(db.size());
    // FFT(n*h)/FFT(h) gives the group delay without phase unwrapping.
    // Lift each stage to the final clock; gains multiply, delays add.
    for(size_t j=0;j<plan.stageCount;j++){
        auto stage=plan.stageCount==1?&prepared:j==0?prepared.first_stage():prepared.second_stage();
        std::vector<double> tapsReal;
        stage->prototype_into(tapsReal);
        unsigned stride=out/plan.stages[j].config.outRate;
        if(!stride||out%plan.stages[j].config.outRate)throw std::logic_error("不支持的分级倍率");
        std::vector<cplx> h(n), weighted(n);
        for(size_t i=0;i<tapsReal.size();i++){
            size_t pos=i*stride;
            h[pos%n]+=tapsReal[i];weighted[pos%n]+=pos*tapsReal[i];
        }
        fft(h);fft(weighted);
        double dc=std::abs(h[0]);
        if(dc<1e-12)throw std::runtime_error("滤波器直流增益无效");
        for(size_t i=0;i<db.size();i++){
            double gain=std::abs(h[i])/dc;
            db[i]+=20*std::log10(std::max(gain,1e-15));
            if(gain>1e-10)ms[i]+=1000.0/out*(weighted[i]/h[i]).real();
        }
    }
    auto s=[](double x){return std::to_string(x);};
    size_t edge=(uint64_t(n)*in+2*out-1)/(2*out);
    auto peak=std::max_element(db.begin()+edge,db.end());
    auto curve=[&](size_t end){
        std::string result="[";
        // Each plotted point is the peak in its range, preserving narrow lobes.
        for(size_t i=0;i<=512;i++){
            size_t start=i*end/512;
            size_t last=i==512?end+1:std::max(start+1,(i+1)*end/512);
            auto idx=std::max_element(db.begin()+start,db.begin()+last)-db.begin();
            if(i)result+=",";
            result+="["+s(double(idx)*out/n)+","+s(db[idx])+","+(db[idx]>-60?s(ms[idx]):"null")+"]";
        }
        return result+"]";
    };
    return "{\"atten\":"+s(f.attenDb)+",\"transition\":"+s(f.transition)
          +",\"coefficients\":"+std::to_string(plan.coefficientCount)+",\"stages\":"+std::to_string(plan.stageCount)
          +",\"step\":"+s(double(out)/n)+",\"stop\":"+s(*peak)+",\"peakHz\":"+s(double(peak-db.begin())*out/n)
          +",\"focus\":"+curve(edge)+",\"full\":"+curve(n/2)+"}";
}
