// RLPlayer Android, AGPL-3.0. Only opaque handles and owned buffers cross the boundary.
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "_cgo_export.h"
#define CALL(name) Java_org_rlplayer_android_OpenListBridge_##name

static char* string_in(JNIEnv* e,jbyteArray a) {
    if (!a) return NULL;
    jsize n=(*e)->GetArrayLength(e,a);
    if (n>65536) return NULL;
    char* s=calloc((size_t)n+1,1);
    if (!s) return NULL;
    (*e)->GetByteArrayRegion(e,a,0,n,(jbyte*)s);
    if ((*e)->ExceptionCheck(e) || memchr(s,0,n)) { free(s); return NULL; }
    return s;
}

static jbyteArray string_out(JNIEnv* e,char* s) {
    if (!s) return NULL;
    jbyteArray a=NULL;
    size_t size=strlen(s);
    if (size<=32*1024*1024) {
        a=(*e)->NewByteArray(e,(jsize)size);
        if(a)(*e)->SetByteArrayRegion(e,a,0,(jsize)size,(jbyte*)s);
    }
    rlcloud_free_string(s);
    return a;
}

JNIEXPORT jint JNICALL CALL(mount)(JNIEnv* e,jclass c,jbyteArray json) {
    char* s=string_in(e,json);
    if(!s)return -1;
    int h=rlcloud_init(s);
    free(s);
    return h;
}
JNIEXPORT void JNICALL CALL(drop)(JNIEnv* e,jclass c,jint h) { rlcloud_close(h); }
JNIEXPORT jbyteArray JNICALL CALL(snapshot)(JNIEnv* e,jclass c,jint h) {
    return string_out(e,rlcloud_config_snapshot(h));
}
JNIEXPORT jbyteArray JNICALL CALL(directory)(JNIEnv* e,jclass c,jint h,jbyteArray path) {
    char* s=string_in(e,path);
    if(!s)return NULL;
    char* result=rlcloud_list(h,s);
    free(s);
    return string_out(e,result);
}
JNIEXPORT jlongArray JNICALL CALL(open)(JNIEnv* e,jclass c,jint h,jbyteArray path) {
    char* s=string_in(e,path);
    if(!s)return NULL;
    int reader=0;
    long long size=0;
    char* err=rlcloud_open_read(h,s,&reader,&size);
    free(s);
    if(err){rlcloud_free_string(err);return NULL;}
    jlong vals[2]={reader,size};
    jlongArray result=(*e)->NewLongArray(e,2);
    if(result)(*e)->SetLongArrayRegion(e,result,0,2,vals);
    if(!result || (*e)->ExceptionCheck(e))rlcloud_close_read(reader);
    return result;
}
JNIEXPORT void JNICALL CALL(release)(JNIEnv* e,jclass c,jint reader){rlcloud_close_read(reader);}
JNIEXPORT jboolean JNICALL CALL(read)(JNIEnv* e,jclass c,jint reader,jlong pos,jbyteArray a,jint count) {
    if(!a || pos<0 || count<=0 || count>2*1024*1024 || count>(*e)->GetArrayLength(e,a))return JNI_FALSE;
    // A network call may block. Do not pin a Java array across that call.
    void* buf=malloc(count);
    if(!buf)return JNI_FALSE;
    char* err=rlcloud_read_mobile_at(reader,pos,buf,count);
    int ok=err==NULL;
    if(ok)(*e)->SetByteArrayRegion(e,a,0,count,buf);
    else rlcloud_free_string(err);
    free(buf);
    return ok?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jbyteArray JNICALL CALL(names)(JNIEnv* e,jclass c){return string_out(e,rlcloud_driver_names());}
