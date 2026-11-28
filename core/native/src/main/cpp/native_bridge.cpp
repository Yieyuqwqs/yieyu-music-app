#include <jni.h>

#include <algorithm>
#include <vector>

#include <cstdio>

#include "audio_engine.h"
#include "lrc_parser.h"

namespace {

// 复用缓冲：音频线程每秒调用几十次，避免每帧 new
std::vector<int16_t> g_pcm;

void read_region(JNIEnv *env, jshortArray array, jint length) {
    g_pcm.resize(static_cast<size_t>(length));
    env->GetShortArrayRegion(array, 0, length, g_pcm.data());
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
    std::vector<float> bins(static_cast<size_t>(binCount), 0.0f);
    const int written = yieyu_spectrum_pcm16(g_pcm.data(), length, channels, fftSize,
                                             bins.data(), static_cast<int>(binCount));
    if (written > 0) {
        env->SetFloatArrayRegion(outBins, 0, written, bins.data());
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
    yieyu_apply_gain(g_pcm.data(), length, gain);
    env->SetShortArrayRegion(pcm, 0, length, g_pcm.data());
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativePeakLevel(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length, jint channels) {
    if (pcm == nullptr || length <= 0) {
        return 0.0f;
    }
    read_region(env, pcm, length);
    return yieyu_peak_level(g_pcm.data(), length, channels);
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
    if (raw == nullptr) {
        return env->NewObjectArray(0, stringClass, nullptr);
    }

    static yieyu_lrc_result result;  // ~50KB，不放栈上
    const char *chars = env->GetStringUTFChars(raw, nullptr);
    if (chars == nullptr) {
        return env->NewObjectArray(0, stringClass, nullptr);
    }
    const int count = yieyu_parse_lrc(chars, &result);
    env->ReleaseStringUTFChars(raw, chars);

    jobjectArray array = env->NewObjectArray(count, stringClass, nullptr);
    for (int i = 0; i < count; ++i) {
        char buffer[YIEYU_LRC_MAX_TEXT + 24];
        // 用 0x01 分隔 "时间毫秒" 与 "文本"
        snprintf(buffer, sizeof(buffer), "%ld%c%s", result.lines[i].time_ms, 1, result.lines[i].text);
        env->SetObjectArrayElement(array, i, env->NewStringUTF(buffer));
    }
    return array;
}
