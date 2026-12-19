// Android logging helpers (adapted from llama.cpp examples/llama.android, MIT).
// Uses a compile-time level instead of __android_log_is_loggable, which needs API 30 (minSdk is 26).
#pragma once
#include <android/log.h>

#ifndef LOG_TAG
#define LOG_TAG "pocketmind"
#endif

#if defined(NDEBUG)
#define PM_MIN_PRIO ANDROID_LOG_INFO
#else
#define PM_MIN_PRIO ANDROID_LOG_DEBUG
#endif

#define LOGv(...) ((void)0)
#define LOGd(...) do { if (ANDROID_LOG_DEBUG >= PM_MIN_PRIO) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__); } while (0)
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGw(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static inline int android_log_prio_from_ggml(enum ggml_log_level level) {
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: return ANDROID_LOG_ERROR;
        case GGML_LOG_LEVEL_WARN:  return ANDROID_LOG_WARN;
        case GGML_LOG_LEVEL_INFO:  return ANDROID_LOG_INFO;
        case GGML_LOG_LEVEL_DEBUG: return ANDROID_LOG_DEBUG;
        default:                   return ANDROID_LOG_DEFAULT;
    }
}

static inline void pm_android_log_callback(enum ggml_log_level level, const char *text, void * /*user*/) {
    const int prio = android_log_prio_from_ggml(level);
    if (prio != ANDROID_LOG_DEFAULT && prio < PM_MIN_PRIO) return;
    __android_log_write(prio, LOG_TAG, text);
}
