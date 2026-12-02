// Disc parsers operate on the system picker's open descriptor. No filesystem
// path from the UI or a disc header is ever opened here.
namespace {
FILE* duplicate_disc_fd(const std::string& path){
    size_t end=0;
    int fd=std::stoi(path,&end);
    require(fd>=0&&path.substr(end)==".iso","无效的镜像");
    int copy=dup(fd);
    if(copy<0)return nullptr;
    FILE* file=fdopen(copy,"rb");
    if(!file)close(copy);
    return file;
}
}
#undef AVERROR_INVALIDDATA
#include "vendor/rlplayer-3.6.12/audio/dvd_audio.h"

namespace {
using namespace rta::disc;
constexpr uint64_t discLimit=2048ULL*1024*1024;

void blank(int fd){
    struct stat st{};
    require(!fstat(fd,&st)&&S_ISREG(st.st_mode)&&st.st_size==0,"镜像输出文件不为空");
}
void writeSacd(const SacdTrack& t,int out,const ThreadCancellation& cancel){
    uint64_t bytes=t.bits()/8*t.channels;
    require(bytes&&bytes<=discLimit&&t.channels>=1&&t.channels<=6,"SACD 音轨大小或声道数超限");
    std::vector<uint8_t> b;
    auto id=[&](const char* s){b.insert(b.end(),s,s+4);};
    auto be=[&](uint64_t value,int n){while(n)b.push_back(uint8_t(value>>(8*--n)));};
    auto chunk=[&](const char* s,uint64_t n){id(s);be(n,8);};
    uint64_t prop=4+16+14+t.channels*4+18;
    chunk("FRM8",4+16+12+prop+12+bytes);id("DSD ");
    chunk("FVER",4);be(0x01050000,4);
    chunk("PROP",prop);id("SND ");chunk("FS  ",4);be(t.rate,4);
    chunk("CHNL",2+4*t.channels);be(t.channels,2);
    const char* names[]={"MLFT","MRGT","C   ","LFE ","LS  ","RS  "};
    for(int i=0;i<t.channels;i++)id(t.channels==2?(i?"SRGT":"SLFT"):names[i]);
    chunk("CMPR",5);id("DSD ");be(0,2);
    chunk("DSD ",bytes);
    uint64_t offset=0;
    auto emit=[&](){
        require(pwrite(out,b.data(),b.size(),offset)==ssize_t(b.size()),"写入 SACD 缓存失败");
        offset+=b.size();b.clear();
    };
    emit();
    SacdReader reader;reader.open(t.path);
    std::vector<std::vector<uint8_t>> planes;
    while(bytes){
        if(cancel.interrupted())throw RenderInterrupted();
        size_t n=reader.read(4704*4,planes);
        require(n&&n*t.channels<=bytes,"SACD 音轨不完整");
        bytes-=n*t.channels;
        for(size_t i=0;i<n;i++)for(auto& c:planes)b.push_back(c[i]);
        emit();
    }
}
void writeDvd(const DvdAudioTrack& t,DvdAudioInfo info,int out,int scratch,const ThreadCancellation& cancel){
    uint64_t count=(uint64_t(t.durationPts)*info.rate+45000)/90000;
    require(count&&count*4*info.channels<=discLimit,"DVD-Audio 音轨大小超限");
    if(t.mlp){
        require((uint64_t(t.lastSector)+1-t.firstSector)*2048<=discLimit,"MLP 音轨大小超限");
        blank(scratch);
        int copy=dup(scratch);
        require(copy>=0,"无法打开 MLP 缓存");
        std::unique_ptr<FILE,decltype(&fclose)> stream(fdopen(copy,"wb"),fclose);
        if(!stream){close(copy);throw std::runtime_error("无法打开 MLP 缓存");}
        uint64_t trim=dvd_mlp_trim_samples(t.pts,dvd_first_mlp_pes_pts(t.path,t),info.rate);
        dvd_audio_extract(t.path,t,stream.get());
        require(!fflush(stream.get()),"写入 MLP 缓存失败");
        stream.reset();
        av_log_set_level(AV_LOG_QUIET);
        inspect(scratch,out,count,cancel,trim,info.rate,info.channels);
        return;
    }
    DvdLpcmReader reader;reader.open(t.path);
    Pcm pcm{info.rate,info.channels,info.bits<=16?16:24,false,0};
    rta::audio::AudioBuffer block;
    std::vector<uint8_t> bytes;
    while(pcm.frames<count){
        if(cancel.interrupted())throw RenderInterrupted();
        auto n=reader.read(pcm.frames,4096,block);
        require(n&&n<=count-pcm.frames&&block.channels==info.channels,"DVD-Audio LPCM 音轨不完整");
        bytes.clear();
        for(auto x:block.raw)little(bytes,uint32_t(x)>>(32-pcm.bits),pcm.bits/8);
        auto offset=pcm.header()+pcm.frames*pcm.channels*(pcm.bits/8);
        require(pwrite(out,bytes.data(),bytes.size(),offset)==ssize_t(bytes.size()),"写入 LPCM 缓存失败");
        pcm.frames+=n;
    }
    pcm.publish(out);
}
std::string readDisc(int input,const std::string& key,int out,int scratch,const ThreadCancellation& cancel){
    bool listing=key.empty();
    if(!listing)blank(out);
    std::string path=std::to_string(input)+".iso",result="[";
    auto entry=[&](const std::string& full,int track,int disc,int rate,int bits,int ch,double seconds){
        if(result.size()>1)result+=",";
        result+="{\"key\":"+jsonString(full.substr(path.size()))+",\"track\":"+std::to_string(track)
                +",\"disc\":"+std::to_string(disc)+",\"rate\":"+std::to_string(rate)
                +",\"bits\":"+std::to_string(bits)+",\"ch\":"+std::to_string(ch)
                +",\"duration\":"+std::to_string(llround(seconds*1000));
    };
    auto sa=sacd_tracks(path);
    for(auto& t:sa){
        if(cancel.interrupted())throw RenderInterrupted();
        if(!listing){
            if(t.path!=path+key)continue;
            writeSacd(t,out,cancel);return "[]";
        }
        entry(t.path,t.number,t.area=="mch"?2:1,t.rate,1,t.channels,t.seconds());
        result+=",\"artist\":"+jsonString(t.artist)+",\"album\":"+jsonString(t.album)
                +",\"albumArtist\":"+jsonString(t.albumArtist)+",\"title\":"+jsonString(t.title)+"}";
    }
    if(sa.empty())for(auto& t:dvd_audio_tracks(path)){
        if(cancel.interrupted())throw RenderInterrupted();
        if(!listing&&t.path!=path+key)continue;
        auto info=dvd_audio_info(t.path);
        if(!listing){writeDvd(t,info,out,scratch,cancel);return "[]";}
        entry(t.path,t.track,t.group,info.rate,info.bits,info.channels,t.seconds());
        result+=",\"title\":"+jsonString("DVD-A "+std::to_string(t.group)+"-"+std::to_string(t.title)+"-"+std::to_string(t.track))+"}";
    }
    require(result.size()>1,"找不到支持的 SACD 或 DVD-Audio 曲目");
    return result+"]";
}
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_rlplayer_android_NativeDsp_discAudio(JNIEnv* env,jclass,jint input,jstring track,jint output,jint scratch){
    using namespace rlplayer::android;
    try{
        ThreadCancellation cancel(env);
        std::string key;
        if(track){
            auto p=env->GetStringUTFChars(track,nullptr);
            if(!p)return nullptr;
            key=p;
            env->ReleaseStringUTFChars(track,p);
            require(!key.empty(),"音轨为空");
        }
        auto info=readDisc(input,key,output,scratch,cancel);
        auto result=env->NewByteArray(info.size());
        if(result)env->SetByteArrayRegion(result,0,info.size(),reinterpret_cast<const jbyte*>(info.data()));
        return result;
    }catch(const RenderInterrupted& e){throw_java_io(env,e.what(),true);}
    catch(const std::exception& e){throw_java_io(env,e.what());}
    return nullptr;
}
