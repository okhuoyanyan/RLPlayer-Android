// Stream-copy only. Keep the candidate private until both compressed audio
// and decoded samples (including encoder delay/padding) have been verified.
extern "C" {
#include <libavutil/sha.h>
}
#include <array>
namespace {
using Hash=std::array<uint8_t,32>;
struct Checksum {
    AVSHA* h=av_sha_alloc();
    Checksum(){if(!h)throw std::bad_alloc();av_sha_init(h,256);}
    ~Checksum(){av_free(h);}
    void add(const uint8_t* p,size_t n){av_sha_update(h,p,n);}
    Hash finish(){Hash value;av_sha_final(h,value.data());return value;}
};
struct AudioProof{
    uint64_t frames=0;
    int rate=0,channels=0,fmt=-1;
    Hash encoded{};
    std::array<Hash,8> pcm{};
    bool operator==(const AudioProof&)const=default;
};
AudioProof proof(Source& s){
    AudioProof v;
    v.rate=s.stream->codecpar->sample_rate;
    v.channels=s.stream->codecpar->ch_layout.nb_channels;
    Checksum bytes,pcm[8];
    s.decoder();
    for(;;){
        if(s.file.cancel.interrupted())throw RenderInterrupted();
        av_packet_unref(s.packet);
        int r=av_read_frame(s.fmt,s.packet);
        bool done=r==AVERROR_EOF;
        if(!done){
            check(r,"读取音轨失败");
            if(s.packet->stream_index!=s.stream->index)continue;
            require(!(s.packet->flags&AV_PKT_FLAG_CORRUPT),"拒绝写入损坏的音轨");
            bytes.add(s.packet->data,s.packet->size);
        }
        check(avcodec_send_packet(s.dec,done?nullptr:s.packet),"无法核对音轨");
        while((r=avcodec_receive_frame(s.dec,s.frame))>=0){
            auto f=s.frame;
            auto fmt=AVSampleFormat(f->format);
            if(v.fmt<0)v.fmt=fmt;
            int width=av_get_bytes_per_sample(fmt);
            require(v.fmt==fmt&&width>0&&f->sample_rate==v.rate&&f->ch_layout.nb_channels==v.channels
                    &&!f->decode_error_flags&&!(f->flags&AV_FRAME_FLAG_CORRUPT),"标签写入检查遇到格式变化");
            int planes=av_sample_fmt_is_planar(fmt)?v.channels:1;
            for(int i=0;i<planes;i++)pcm[i].add(f->extended_data[i],size_t(f->nb_samples)*width*v.channels/planes);
            v.frames+=f->nb_samples;av_frame_unref(f);
        }
        require(r==AVERROR(EAGAIN)||r==AVERROR_EOF,"音轨校验失败");
        if(done)break;
    }
    require(v.frames>0,"找不到有效样本");
    v.encoded=bytes.finish();
    for(int i=0;i<v.channels;i++)v.pcm[i]=pcm[i].finish();
    return v;
}
const char* fields[]={"title","artist","album","album_artist"};
struct Changes{
    unsigned mask=0;
    std::array<std::string,4> values;
    void set(AVDictionary** tags)const{
        for(int i=0;i<4;i++)if(mask&(1u<<i)){
            if(i==3)av_dict_set(tags,"albumartist",nullptr,0);
            check(av_dict_set(tags,fields[i],values[i].empty()?nullptr:values[i].c_str(),0),"标签分配失败");
        }
    }
    void retained(AVDictionary* tags,Source& output)const{
        const AVDictionaryEntry* item=nullptr;
        while((item=av_dict_iterate(tags,item))){
            std::string name=item->key;
            for(auto& c:name)if(c>='A'&&c<='Z')c+=32;
            if(name=="encoder"||name=="vendor"||name=="major_brand"||name=="minor_version"||name=="compatible_brands"
               ||name=="handler_name"||name=="vendor_id")continue;
            bool changed=false;
            for(int i=0;i<4;i++)if(mask&(1u<<i))changed|=(name==fields[i]||(i==3&&name=="albumartist"));
            if(!changed&&output.tag(item->key)!=item->value)
                throw std::runtime_error("另有标签未保留，已取消写入");
        }
    }
};
// No image decoder is linked into the audio library. Obtain dimensions
// from PNG IHDR / JPEG SOF; the original packet is copied unchanged.
void pictureDimensions(AVCodecParameters* codec,const AVPacket& packet){
    const auto* p=packet.data;
    int n=packet.size;
    require(p&&n>4&&n<32*1024*1024,"无法保留过大的封面");
    auto word=[&](int i){return p[i]*256+p[i+1];};
    if(codec->codec_id==AV_CODEC_ID_PNG&&n>=24&&word(16)==0&&word(20)==0){
        codec->width=word(18);codec->height=word(22);
    }
    if(codec->codec_id==AV_CODEC_ID_MJPEG&&word(0)==0xffd8){
        for(int i=2;i+4<=n;){
            if(p[i]!=255)break;
            if(p[i+1]==255){i++;continue;}
            int length=word(i+2);
            if(length<2||i+2+length>n)break;
            if(p[i+1]>=0xc0&&p[i+1]<=0xc3&&length>=8){
                codec->width=word(i+7);codec->height=word(i+5);break;
            }
            i+=length+2;
        }
    }
    require(codec->width>0&&codec->height>0&&codec->width<=16384&&codec->height<=16384,"不能识别封面尺寸");
}
void remuxTags(int in,int out,const char* mux,const Changes& change,const ThreadCancellation& cancel){
    Source s{{in,cancel}};s.open();
    std::string kind=s.fmt->iformat->name;
    std::string expected=mux;
    if(expected=="opus")expected="ogg";
    if(expected=="ipod")expected="mov";
    require(kind==expected||kind.starts_with(expected+","),"音频格式与文件名不符，取消写入");
    require(!s.fmt->nb_chapters&&s.fmt->nb_streams<=2,"有章节或多轨的文件暂不可改写");
    File dest{out,cancel};dest.init(true);
    AVFormatContext* fmt=nullptr;
    check(avformat_alloc_output_context2(&fmt,nullptr,mux,nullptr),"未启用此封装");
    std::unique_ptr<AVFormatContext,decltype(&avformat_free_context)> cleanup(fmt,avformat_free_context);
    fmt->flags|=AVFMT_FLAG_CUSTOM_IO;
    fmt->pb=dest.io;
    check(av_dict_copy(&fmt->metadata,s.fmt->metadata,0),"无法复制标签");
    change.set(&fmt->metadata);
    for(unsigned i=0;i<s.fmt->nb_streams;i++){
        auto src=s.fmt->streams[i];
        require(src==s.stream||(src->disposition&AV_DISPOSITION_ATTACHED_PIC),"有额外音轨或视频，取消写回");
        auto dst=avformat_new_stream(fmt,nullptr);
        if(!dst)throw std::bad_alloc();
        check(avcodec_parameters_copy(dst->codecpar,src->codecpar),"无法复制音轨格式");
        dst->codecpar->codec_tag=0;
        if(src!=s.stream)pictureDimensions(dst->codecpar,src->attached_pic);
        dst->disposition=src->disposition;
        dst->time_base=src->time_base;
        check(av_dict_copy(&dst->metadata,src->metadata,0),"无法复制音轨标签");
        if(src==s.stream)change.set(&dst->metadata);
    }
    check(avformat_write_header(fmt,nullptr),"无法写入文件头");
    for(;;){
        if(cancel.interrupted())throw RenderInterrupted();
        int r=av_read_frame(s.fmt,s.packet);
        if(r==AVERROR_EOF)break;
        check(r,"读取音轨失败");
        int i=s.packet->stream_index;
        require(i>=0&&unsigned(i)<fmt->nb_streams,"流格式改变");
        av_packet_rescale_ts(s.packet,s.fmt->streams[i]->time_base,fmt->streams[i]->time_base);
        s.packet->pos=-1;
        check(av_interleaved_write_frame(fmt,s.packet),"写入音轨失败");
    }
    check(av_write_trailer(fmt),"写入尾部失败");
    avio_flush(fmt->pb);
    check(fmt->pb->error,"存储空间不足");
}
}
extern "C" JNIEXPORT jlong JNICALL
Java_org_rlplayer_android_NativeDsp_copyTags(JNIEnv* env,jclass,jint in,jint out,jint type,jobjectArray values){
    using namespace rlplayer::android;
    try{
        ThreadCancellation cancel(env);
        const char* muxers[]={"flac","mp3","ogg","opus","ipod","asf","wav","wv"};
        require(type>=0&&type<8&&values&&env->GetArrayLength(values)==4,"无效写入格式");
        Changes change;
        for(int i=0;i<4;i++){
            auto bytes=(jbyteArray)env->GetObjectArrayElement(values,i);
            if(!bytes)continue;
            int n=env->GetArrayLength(bytes);
            require(n<4096,"标签过长");
            change.mask|=1u<<i;
            auto& v=change.values[i];v.resize(n);
            env->GetByteArrayRegion(bytes,0,n,reinterpret_cast<jbyte*>(v.data()));
            env->DeleteLocalRef(bytes);
            if(env->ExceptionCheck())return 0;
            require(v.find('\0')==v.npos,"标签格式无效");
        }
        require(change.mask!=0,"没有需要改写的标签");
        av_log_set_level(AV_LOG_QUIET);
        remuxTags(in,out,muxers[type],change,cancel);
        Source s{{in,cancel}},t{{out,cancel}};s.open();t.open();
        require(s.fmt->nb_streams==t.fmt->nb_streams,"不能保留封面或其他流");
        for(unsigned i=0;i<s.fmt->nb_streams;i++){
            auto p=s.fmt->streams[i],q=t.fmt->streams[i];
            require(p->codecpar->codec_id==q->codecpar->codec_id,"音轨格式变更");
            if(p!=s.stream)require(p->attached_pic.size>0&&p->attached_pic.size==q->attached_pic.size
                    &&!memcmp(p->attached_pic.data,q->attached_pic.data,p->attached_pic.size),"封面不一致");
        }
        for(unsigned i=0;i<4;i++)if(change.mask&(1u<<i))
            require(t.tag(fields[i])==change.values[i],"当前格式不能保存选择的标签");
        change.retained(s.fmt->metadata,t);change.retained(s.stream->metadata,t);
        AudioProof before=proof(s),after=proof(t);
        require(before==after,"写入前后的音频不一致，保留原文件");
        return before.frames;
    }catch(const RenderInterrupted& e){throw_java_io(env,e.what(),true);}
    catch(const std::exception& e){throw_java_io(env,e.what());}
    return 0;
}
