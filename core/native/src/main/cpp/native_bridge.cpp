#include <jni.h>

#include <algorithm>
#include <cstdio>
#include <vector>

#include "audio_engine.h"
#include "lrc_parser.h"

namespace {

/**
 * 复用缓冲。
 *
 * 两个「旧实现的问题」在这里修掉：
 * 1. 原来是**全局**单一缓冲（g_pcm / bins），音频线程与 UI 线程并发调用会互相踩；
 *    改成 thread_local 后每个线程各有一份。
 * 2. 原来是 resize 后仍可能分配；这里用 thread_local + 只在需要时增长，
 *    稳态下音频回调里不再进 malloc。
 */
thread_local std::vector<int16_t> t_pcm;
thread_local std::vector<float> t_bins;

void read_region(JNIEnv *env, jshortArray array, jint length) {
    if (t_pcm.size() < static_cast<size_t>(length)) {
        t_pcm.resize(static_cast<size_t>(length));
    }
    env->GetShortArrayRegion(array, 0, length, t_pcm.data());
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeSpectrum(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length,
        jint channels, jint fftSize, jfloatArray outBins) {
    if (pcm == nullptr || outBins == nullptr || length <= 0) {
        return 0;
    }
    read_region(env, pcm, length);

    const jsize binCount = env->GetArrayLength(outBins);
    if (binCount <= 0) {
        return 0;
    }
    if (t_bins.size() < static_cast<size_t>(binCount)) {
        t_bins.resize(static_cast<size_t>(binCount));
    }
    std::fill(t_bins.begin(), t_bins.begin() + binCount, 0.0f);

    const int written = yieyu_spectrum_pcm16(t_pcm.data(), length, channels, fftSize,
                                             t_bins.data(), static_cast<int>(binCount));
    if (written > 0) {
        env->SetFloatArrayRegion(outBins, 0, written, t_bins.data());
    }
    return written;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeApplyGain(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length, jfloat gain) {
    if (pcm == nullptr || length <= 0) {
        return;
    }
    read_region(env, pcm, length);
    yieyu_apply_gain(t_pcm.data(), length, gain);
    env->SetShortArrayRegion(pcm, 0, length, t_pcm.data());
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeApplyGainSoft(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length, jfloat gain) {
    if (pcm == nullptr || length <= 0) {
        return;
    }
    read_region(env, pcm, length);
    yieyu_apply_gain_soft(t_pcm.data(), length, gain);
    env->SetShortArrayRegion(pcm, 0, length, t_pcm.data());
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativePeakLevel(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length, jint channels) {
    if (pcm == nullptr || length <= 0) {
        return 0.0f;
    }
    read_region(env, pcm, length);
    return yieyu_peak_level(t_pcm.data(), length, channels);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeVersion(
        JNIEnv *env, jobject /*thiz*/) {
    return env->NewStringUTF(yieyu_engine_version());
}

// ---------------- 歌词解析（C 实现，JNI 出口） ----------------

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_yieyu_core_nativebridge_LyricBridge_nativeParseLrc(
        JNIEnv *env, jobject /*thiz*/, jstring raw) {
    jclass stringClass = env->FindClass("java/lang/String");
    if (raw == nullptr || stringClass == nullptr) {
        return env->NewObjectArray(0, stringClass, nullptr);
    }

    // ~50KB：不能放栈上；thread_local 保证并发解析不串数据（旧实现是 static）
    thread_local yieyu_lrc_result result;
    const char *chars = env->GetStringUTFChars(raw, nullptr);
    if (chars == nullptr) {
        return env->NewObjectArray(0, stringClass, nullptr);
    }
    const int count = yieyu_parse_lrc(chars, &result);
    env->ReleaseStringUTFChars(raw, chars);

    jobjectArray array = env->NewObjectArray(count, stringClass, nullptr);
    for (int i = 0; i < count; ++i) {
        char buffer[YIEYU_LRC_MAX_TEXT + 24];
        // 用 0x01 分隔「时间毫秒」与「文本」
        snprintf(buffer, sizeof(buffer), "%ld%c%s", result.lines[i].time_ms, 1, result.lines[i].text);
        env->SetObjectArrayElement(array, i, env->NewStringUTF(buffer));
    }
    return array;
}

/**
 * 逐字歌词（yrc）解析。
 *
 * 返回 String[]，每条是「一个字的片段」，字段用 0x01 分隔：
 *   行开始ms ␁ 整行文本 ␁ 字开始ms ␁ 字时长ms ␁ 字文本
 *
 * 为什么把字段拼成字符串而不是用结构体数组：现有 LRC 桥就是这么做的，
 * 保持一致；而且 JNI 里构造对象数组比传一段扁平字符串更容易出错。
 */
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_yieyu_core_nativebridge_LyricBridge_nativeParseYrc(
        JNIEnv *env, jobject /*thiz*/, jstring raw) {
    jclass stringClass = env->FindClass("java/lang/String");
    if (raw == nullptr || stringClass == nullptr) {
        return env->NewObjectArray(0, stringClass, nullptr);
    }

    // 512 条 * ~280B ≈ 143KB，不能放栈上；thread_local 保证并发解析互不干扰
    thread_local yieyu_yrc_result result;
    const char *chars = env->GetStringUTFChars(raw, nullptr);
    if (chars == nullptr) {
        return env->NewObjectArray(0, stringClass, nullptr);
    }
    const int count = yieyu_parse_yrc(chars, &result);
    env->ReleaseStringUTFChars(raw, chars);

    jobjectArray array = env->NewObjectArray(count, stringClass, nullptr);
    for (int i = 0; i < count; ++i) {
        char buffer[YIEYU_YRC_MAX_LINE_TEXT + YIEYU_YRC_MAX_WORD_TEXT + 96];
        snprintf(
                buffer,
                sizeof(buffer),
                "%ld%c%s%c%ld%c%ld%c%s",
                result.words[i].line_start_ms,
                1,
                result.words[i].line_text,
                1,
                result.words[i].word_start_ms,
                1,
                result.words[i].word_dur_ms,
                1,
                result.words[i].word_text);
        env->SetObjectArrayElement(array, i, env->NewStringUTF(buffer));
    }
    return array;
}
