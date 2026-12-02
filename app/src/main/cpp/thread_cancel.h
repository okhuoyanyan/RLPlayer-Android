// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <jni.h>
#include "wav_render.h"

namespace rlplayer::android {

class ThreadCancellation {
public:
    explicit ThreadCancellation(JNIEnv* env) : env_(env) {
        const auto type = env_->FindClass("java/lang/Thread");
        if (!type) return;
        const auto current = env_->GetStaticMethodID(type, "currentThread", "()Ljava/lang/Thread;");
        if (!current) return;
        check_ = env_->GetMethodID(type, "isInterrupted", "()Z");
        if (!check_) return;
        thread_ = env_->CallStaticObjectMethod(type, current);
    }
    bool interrupted() const {
        return !thread_ || env_->ExceptionCheck() ||
               env_->CallBooleanMethod(thread_, check_) == JNI_TRUE;
    }
    void require_running() const {
        if (interrupted()) throw RenderInterrupted();
    }

private:
    JNIEnv* env_;
    jobject thread_ = nullptr;
    jmethodID check_ = nullptr;
};

inline void throw_java_io(JNIEnv* env, const char* message, bool interrupted = false) {
    if (env->ExceptionCheck()) return;
    if (const auto type = env->FindClass(interrupted ? "java/io/InterruptedIOException" : "java/io/IOException"))
        env->ThrowNew(type, message);
}

}
