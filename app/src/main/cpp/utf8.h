// Builds a java.lang.String from UTF-8 bytes. NewStringUTF expects *modified* UTF-8 and aborts
// under CheckJNI (debug builds) on 4-byte sequences such as emoji, so decode through String(byte[], "UTF-8").
#pragma once
#include <jni.h>
#include <string>

static inline jstring pm_utf8(JNIEnv *env, const std::string &s) {
    jbyteArray bytes = env->NewByteArray((jsize) s.size());
    env->SetByteArrayRegion(bytes, 0, (jsize) s.size(), reinterpret_cast<const jbyte *>(s.data()));
    jclass cls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(cls, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    auto out = (jstring) env->NewObject(cls, ctor, bytes, charset);
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(cls);
    return out;
}

// Reads a java.lang.String as standard UTF-8 (GetStringUTFChars returns modified UTF-8).
static inline std::string pm_jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    jclass cls = env->FindClass("java/lang/String");
    jmethodID getBytes = env->GetMethodID(cls, "getBytes", "(Ljava/lang/String;)[B");
    jstring charset = env->NewStringUTF("UTF-8");
    auto bytes = (jbyteArray) env->CallObjectMethod(s, getBytes, charset);
    std::string out;
    if (bytes) {
        const jsize n = env->GetArrayLength(bytes);
        out.resize((size_t) n);
        env->GetByteArrayRegion(bytes, 0, n, reinterpret_cast<jbyte *>(&out[0]));
        env->DeleteLocalRef(bytes);
    }
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(cls);
    return out;
}
