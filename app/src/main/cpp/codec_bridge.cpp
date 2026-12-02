// SPDX-License-Identifier: GPL-3.0-or-later
// FFmpeg has no protocol handlers in this build. The only input is a caller-owned descriptor.
#include "thread_cancel.h"
#include "wav_render.h"
#include <bit>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <memory>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
extern "C" {
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/samplefmt.h>
}

#include "All.h"
#include "IAPEIO.h"
#include "MACLib.h"

namespace {
using namespace rlplayer::android;

void require(bool ok,const char* why) {if(!ok)throw std::runtime_error(why);}
void check(int code,const char* why) {require(code>=0,why);}
struct File {
    int fd;
    const ThreadCancellation& cancel;
    int64_t pos=0, size=0;
    AVIOContext* io=nullptr;
    void init(bool writable=false) {
        struct stat st{};
        require(fstat(fd,&st)==0&&S_ISREG(st.st_mode),"音源必须支持随机读取");
        size=st.st_size;
        if(writable)require(size==0,"输出须是新的空文件");
        auto buffer=(unsigned char*)av_malloc(65536);
        if(!buffer)throw std::bad_alloc();
        io=avio_alloc_context(buffer,65536,writable,this,read,writable?write:nullptr,seek);
        if(!io){av_free(buffer);throw std::bad_alloc();}
    }
    ~File(){if(io){av_freep(&io->buffer);avio_context_free(&io);}}
    static int read(void* ptr,uint8_t* dst,int count){
        auto& s=*static_cast<File*>(ptr);
        if(s.cancel.interrupted())return AVERROR_EXIT;
        int n=pread(s.fd,dst,count,s.pos);
        if(n<0)return AVERROR(errno);
        if(!n)return s.pos>=s.size?AVERROR_EOF:AVERROR(EIO);
        s.pos+=n;return n;
    }
    static int write(void* ptr,const uint8_t* src,int count){
        auto& s=*static_cast<File*>(ptr);
        if(s.cancel.interrupted())return AVERROR_EXIT;
        if(count<0||s.pos>int64_t(0xffffffff)-count)return AVERROR(EFBIG);
        int n=pwrite(s.fd,src,count,s.pos);
        if(n!=count)return AVERROR(EIO);
        s.pos+=n;s.size=std::max(s.size,s.pos);return n;
    }
    static int64_t seek(void* ptr,int64_t n,int whence) {
        auto& s=*static_cast<File*>(ptr);
        whence&=~AVSEEK_FORCE;
        if(whence==AVSEEK_SIZE)return s.size;
        int64_t base=whence==SEEK_SET?0:whence==SEEK_CUR?s.pos:whence==SEEK_END?s.size:-1;
        if(base<0||n< -base||n>s.size-base)return AVERROR(EINVAL);
        return s.pos=base+n;
    }
};

struct Source {
    File file;
    AVFormatContext* fmt=nullptr;
    AVStream* stream=nullptr;
    AVCodecContext* dec=nullptr;
    AVFrame* frame=nullptr;
    AVPacket* packet=nullptr;
    ~Source(){
        av_packet_free(&packet);av_frame_free(&frame);
        avcodec_free_context(&dec);avformat_close_input(&fmt);
    }
    void open(bool dvd=false){
        file.init();
        fmt=avformat_alloc_context();packet=av_packet_alloc();
        if(!fmt||!packet)throw std::bad_alloc();
        fmt->pb=file.io;
        fmt->flags|=AVFMT_FLAG_CUSTOM_IO;
        fmt->max_streams=32;
        fmt->interrupt_callback={[](void* arg)->int{return static_cast<File*>(arg)->cancel.interrupted();},&file};
        check(avformat_open_input(&fmt,nullptr,dvd?av_find_input_format("mpeg"):nullptr,nullptr),"音源损坏或封装格式不支持");
        check(avformat_find_stream_info(fmt,nullptr),"无法识别音轨");
        int which=av_find_best_stream(fmt,AVMEDIA_TYPE_AUDIO,-1,-1,nullptr,0);
        check(which,"没有可读取的音轨");
        stream=fmt->streams[which];
        auto p=stream->codecpar;
        require(p->sample_rate>=8000&&p->sample_rate<=768000&&p->ch_layout.nb_channels>0
                &&p->ch_layout.nb_channels<=8,"音源声道数或采样率超出范围");
    }
    void decoder(){
        const auto codec=avcodec_find_decoder(stream->codecpar->codec_id);
        require(codec,"没有对应的音频解码器");
        dec=avcodec_alloc_context3(codec);frame=av_frame_alloc();
        if(!dec||!frame)throw std::bad_alloc();
        check(avcodec_parameters_to_context(dec,stream->codecpar),"解码配置错误");
        dec->err_recognition=AV_EF_CRCCHECK|AV_EF_EXPLODE;
        dec->thread_count=1;
        check(avcodec_open2(dec,codec,nullptr),"无法启动音频解码器");
    }
    int64_t frames() const {
        int rate=stream->codecpar->sample_rate;
        if(stream->duration>0)return av_rescale_q(stream->duration,stream->time_base,{1,rate});
        return fmt->duration>0?av_rescale(fmt->duration,rate,AV_TIME_BASE):0;
    }
    std::string tag(const char* key) const {
        auto item=av_dict_get(fmt->metadata,key,nullptr,0);
        if(!item)item=av_dict_get(stream->metadata,key,nullptr,0);
        return item&&std::strlen(item->value)<=4096?item->value:"";
    }
};

void little(std::vector<uint8_t>& data,uint32_t n,int width){
    for(int i=0;i<width;i++)data.push_back(uint8_t(n>>(i*8)));
}

struct Pcm {
    int rate,channels,bits;
    bool floating;
    unsigned mask;
    uint64_t frames=0;
    size_t header()const{return channels>2?68:44;}
    void publish(int fd){
        std::vector<uint8_t> b;
        unsigned stride=channels*(bits/8), length=frames*stride;
        auto word=[&](int x){little(b,x,2);};
        auto num=[&](unsigned x){little(b,x,4);};
        num(0x46464952);num(header()-8+length+(length&1));num(0x45564157);
        num(0x20746d66);num(channels>2?40:16);
        word(channels>2?65534:floating?3:1);word(channels);
        num(rate);num(rate*stride);word(stride);word(bits);
        if(channels>2){
            word(22);word(bits);num(mask);num(floating?3:1);num(0x00100000);num(0xaa000080);num(0x719b3800);
        }
        num(0x61746164);num(length);
        require(pwrite(fd,b.data(),b.size(),0)==ssize_t(b.size()) &&
                ftruncate(fd,header()+length+(length&1))==0,"无法写入音频缓存");
    }
    void append(int fd,AVFrame* f,int count,int offset){
        auto fmt=AVSampleFormat(f->format);
        auto type=av_get_packed_sample_fmt(fmt);
        bool planar=av_sample_fmt_is_planar(fmt);
        const int width=av_get_bytes_per_sample(fmt);
        require(width>0 && rate==f->sample_rate&&channels==f->ch_layout.nb_channels
                &&count>0&&count<=1048576&&!f->decode_error_flags&&!(f->flags&AV_FRAME_FLAG_CORRUPT),
                "解码遇到损坏帧或格式改变");
        if(!frames){
            floating=type==AV_SAMPLE_FMT_FLT||type==AV_SAMPLE_FMT_DBL;
            if(floating)bits=32;
            else if(bits==0)bits=width<=2?16:32;
        }
        unsigned stride=channels*(bits/8);
        require((frames+count)*stride<=uint64_t(2048)*1024*1024,"本机解码缓存上限 2 GiB");
        std::vector<uint8_t> bytes;bytes.reserve(size_t(count)*stride);
        for(int i=offset;i<offset+count;i++)for(int c=0;c<channels;c++){
            auto ptr=f->extended_data[planar?c:0]+(planar?i:i*channels+c)*width;
            uint32_t sample=0;
            if(type==AV_SAMPLE_FMT_U8)sample=uint32_t(int(*ptr)-128)<<24;
            else if(type==AV_SAMPLE_FMT_S16){uint16_t v;std::memcpy(&v,ptr,2);sample=uint32_t(v)<<16;}
            else if(type==AV_SAMPLE_FMT_S32)std::memcpy(&sample,ptr,4);
            else if(type==AV_SAMPLE_FMT_FLT||type==AV_SAMPLE_FMT_DBL){
                float v;
                if(width==4)std::memcpy(&v,ptr,4);
                else{double d;std::memcpy(&d,ptr,8);v=float(d);}
                require(floating&&std::isfinite(v),"非法浮点样本");
                sample=std::bit_cast<uint32_t>(v);
            }else throw std::runtime_error("解码器返回不支持的样本格式");
            little(bytes,sample>>(32-bits),bits/8);
        }
        require(pwrite(fd,bytes.data(),bytes.size(),header()+frames*stride)==ssize_t(bytes.size()),"音频缓存写入失败");
        frames+=count;
    }
};

class MonkeyFile final : public APE::IAPEIO {
    File& src;
    int64_t pos=0;
public:
    explicit MonkeyFile(File& s):src(s){}
    int Read(void* data,int64_t count,int64_t* got) override {
        if(got)*got=0;
        if(count<0||count>128*1024*1024||src.cancel.interrupted())return -1;
        auto n=pread(src.fd,data,count,pos);
        if(n<0)return -1;
        pos+=n;if(got)*got=n;return 0;
    }
    int Seek(int64_t value,APE::SeekMethod method) override {
        auto base=method==APE::SeekFileBegin?0:method==APE::SeekFileEnd?src.size:pos;
        if(value < -base || value > src.size-base)return -1;
        pos=base+value;return 0;
    }
    int64_t GetSize() override{return src.size;}
    int64_t GetPosition() override{return pos;}
    int Close() override{return 0;}
    int Write(const void*,int64_t,int64_t*) override{return -1;}
    int Create(const APE::str_utfn*) override{return -1;}
    int Open(const APE::str_utfn*,bool) override{return -1;}
    int Delete() override{return -1;}
    int SetEOF() override{return -1;}
    unsigned char* GetBuffer(int* n) override{if(n)*n=0;return nullptr;}
};

void decode_monkey(Source& s,int out,int64_t limit,Pcm& wav) {
    // Old and new 24-bit APE predictors can disagree. Use the reference
    // library's CRC-checked decode instead of accepting a plausible signal.
    MonkeyFile io(s.file);
    int error=0;
    std::unique_ptr<APE::IAPEDecompress> dec(CreateIAPEDecompressEx(&io,&error));
    require(dec&&error==0,"APE 音轨头无效");
    using Info=APE::IAPEInfo;
    auto bits=dec->GetInfo(Info::APE_INFO_BITS_PER_SAMPLE);
    require((bits==16||bits==24||bits==32)&&dec->GetInfo(Info::APE_INFO_SAMPLE_RATE)==wav.rate
            &&dec->GetInfo(Info::APE_INFO_CHANNELS)==wav.channels,"不支持的 APE 规格");
    wav.bits=int(bits);
    wav.floating=(dec->GetInfo(Info::APE_INFO_FORMAT_FLAGS)&APE_FORMAT_FLAG_FLOATING_POINT)!=0;
    unsigned stride=wav.channels*wav.bits/8;
    int64_t frames=dec->GetInfo(Info::APE_INFO_TOTAL_BLOCKS);
    if(limit)frames=std::min(frames,limit);
    require(frames>0 && frames<=int64_t(2048)*1024*1024/stride,"APE 解码超过缓存上限");
    std::vector<unsigned char> data(8192*stride);
    while(wav.frames<uint64_t(frames)){
        if(s.file.cancel.interrupted())throw RenderInterrupted();
        int64_t need=std::min<int64_t>(8192,frames-wav.frames),got=0;
        require(dec->GetData(data.data(),need,&got)==0&&got==need,"APE 解码或完整性校验失败");
        require(pwrite(out,data.data(),got*stride,wav.header()+wav.frames*stride)==got*stride,"APE 缓存写入失败");
        wav.frames+=got;
    }
}

std::string jsonString(const std::string& s){
    std::string out="\"";
    for(unsigned char c:s){if(c=='\\'||c=='"')out+='\\';if(c>=32)out+=char(c);}
    return out+'"';
}

std::string inspect(int in,int out,int64_t limit,const ThreadCancellation& cancel, int64_t skip=0, int dvdRate=0, int dvdChannels=0){
    Source s{{in,cancel}};s.open(dvdRate!=0);
    auto p=s.stream->codecpar;
    int bits=p->bits_per_raw_sample?p->bits_per_raw_sample:p->bits_per_coded_sample;
    if(bits>0&&bits<=32)bits=bits<=16?16:bits<=24?24:32;
    else bits=0;
    unsigned mask=p->ch_layout.order==AV_CHANNEL_ORDER_NATIVE?unsigned(p->ch_layout.u.mask):0;
    Pcm wav{p->sample_rate,p->ch_layout.nb_channels,bits,false,mask};
    if(dvdRate) require(p->codec_id==AV_CODEC_ID_MLP && dvdRate==wav.rate && dvdChannels==wav.channels,
                        "DVD-Audio 轨道参数不匹配");
    int64_t declared=s.frames();
    if(out>=0){
        struct stat st{};
        require(out!=in&&fstat(out,&st)==0&&S_ISREG(st.st_mode)&&!st.st_size,"输出需要空白缓存文件");
        bool eof=p->codec_id==AV_CODEC_ID_APE;
        if(eof)decode_monkey(s,out,limit,wav);
        else s.decoder();
        while(!eof && (!limit||wav.frames<uint64_t(limit))){
            if(cancel.interrupted())throw RenderInterrupted();
            av_packet_unref(s.packet);
            int r=av_read_frame(s.fmt,s.packet);
            eof=r==AVERROR_EOF;
            if(!eof){
                check(r,"文件中途读取失败");
                if(s.packet->stream_index!=s.stream->index)continue;
                require(!(s.packet->flags&AV_PKT_FLAG_CORRUPT),"音频数据包已损坏");
            }
            check(avcodec_send_packet(s.dec,eof?nullptr:s.packet),"音频数据截断或校验失败");
            for(;;){
                if(cancel.interrupted())throw RenderInterrupted();
                int got=avcodec_receive_frame(s.dec,s.frame);
                if(got==AVERROR(EAGAIN)||got==AVERROR_EOF)break;
                check(got,"解码失败，文件可能已损坏");
                int offset=int(std::min<int64_t>(s.frame->nb_samples,skip));
                skip-=offset;
                int n=s.frame->nb_samples-offset;
                if(limit)n=std::min<int64_t>(n,limit-wav.frames);
                if(n>0)wav.append(out,s.frame,n,offset);
                av_frame_unref(s.frame);
                if(limit && wav.frames>=uint64_t(limit))break;
            }
        }
        bool exact=p->codec_id==AV_CODEC_ID_APE||p->codec_id==AV_CODEC_ID_WAVPACK||p->codec_id==AV_CODEC_ID_TTA;
        if(!wav.frames || (!limit&&exact&&declared>0&&uint64_t(declared)!=wav.frames))
            throw std::runtime_error(std::string(avcodec_get_name(p->codec_id))+" 音轨不完整 · 解码 "
                +std::to_string(wav.frames)+" / "+std::to_string(declared)+" 帧");
        if(dvdRate)require(wav.frames==uint64_t(limit),"MLP 音轨不完整");
        wav.publish(out);
    }
    return "{\"rate\":"+std::to_string(wav.rate)+",\"channels\":"+std::to_string(wav.channels)
            +",\"bits\":"+std::to_string(wav.bits)+",\"float\":"+(wav.floating?"true":"false")
            +",\"frames\":"+std::to_string(out>=0?wav.frames:std::max<int64_t>(declared,0))
            +",\"codec\":"+jsonString(avcodec_get_name(p->codec_id))
            +",\"title\":"+jsonString(s.tag("title"))+",\"artist\":"+jsonString(s.tag("artist"))
            +",\"album\":"+jsonString(s.tag("album"))+",\"albumArtist\":"+jsonString(s.tag("album_artist"))
            +",\"track\":"+jsonString(s.tag("track"))+",\"disc\":"+jsonString(s.tag("disc"))+"}";
}
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_rlplayer_android_NativeDsp_containerAudio(JNIEnv* env,jclass,jint input,jint output,jlong limit){
    using namespace rlplayer::android;
    try{
        ThreadCancellation cancel(env);
        require(limit>=0,"无效解码长度");
        av_log_set_level(AV_LOG_QUIET);
        auto info=inspect(input,output,limit,cancel);
        auto result=env->NewByteArray(info.size());
        if(result)env->SetByteArrayRegion(result,0,info.size(),reinterpret_cast<const jbyte*>(info.data()));
        return result;
    }catch(const RenderInterrupted& e){throw_java_io(env,e.what(),true);}
    catch(const std::exception& e){throw_java_io(env,e.what());}
    return nullptr;
}

#include "tag_copy.inc"
#include "disc_audio.inc"
