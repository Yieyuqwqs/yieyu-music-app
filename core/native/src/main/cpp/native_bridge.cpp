#include <jni.h>

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <vector>

#include "audio_engine.h"
#include "dsp/hires_abi.h"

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

// ---------------------------------------------------------------------------
// 会话式处理（audio_session.cpp）
//
// 音频线程调 nativeProcessBlock：一次 JNI，可选增益 + 环形缓冲 + 统计。
// UI 线程调 nativeAnalyze：一次 JNI，FFT + 分带。
//
// 缓冲区用 DirectByteBuffer + GetDirectBufferAddress，不走 GetShortArrayElements，
// 因此没有数组拷贝。
// ---------------------------------------------------------------------------

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeCreate(
        JNIEnv *env, jobject /*thiz*/, jint sampleRate, jint channels, jint fftSize, jint binCount) {
    yieyu_session *session = yieyu_session_create(
            (int) sampleRate, (int) channels, (int) fftSize, (int) binCount);
    if (session == nullptr) return 0;
    return (jlong) (intptr_t) session;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeDestroy(
        JNIEnv *env, jobject /*thiz*/, jlong handle) {
    yieyu_session_destroy((yieyu_session *) (intptr_t) handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeProcessBlock(
        JNIEnv *env, jobject /*thiz*/, jlong handle,
        jobject input, jint inputOffset, jint lengthBytes,
        jobject output, jint outputOffset,
        jfloat gain, jboolean applyGain, jfloatArray statsOut) {
    yieyu_session *session = (yieyu_session *) (intptr_t) handle;
    if (session == nullptr || input == nullptr) return JNI_FALSE;

    // 必须是 direct buffer：非 direct 直接拒绝，让 Kotlin 侧走旧的拷贝路径
    auto *inBytes = (const uint8_t *) env->GetDirectBufferAddress(input);
    if (inBytes == nullptr) return JNI_FALSE;
    uint8_t *outBytes = output != nullptr
                        ? (uint8_t *) env->GetDirectBufferAddress(output)
                        : nullptr;
    if (output != nullptr && outBytes == nullptr) return JNI_FALSE;
    if (lengthBytes <= 0) return JNI_FALSE;

    yieyu_block_stats stats;
    memset(&stats, 0, sizeof(stats));
    yieyu_process_block(
            session,
            (const int16_t *) (inBytes + inputOffset),
            (int) (lengthBytes / 2),
            outBytes != nullptr ? (int16_t *) (outBytes + outputOffset) : nullptr,
            (float) gain,
            applyGain != JNI_FALSE ? 1 : 0,
            &stats);

    if (statsOut != nullptr && env->GetArrayLength(statsOut) >= 4) {
        jfloat values[4] = {
                stats.peak,
                stats.rms,
                stats.silent != 0 ? 1.0f : 0.0f,
                (jfloat) stats.samples,
        };
        env->SetFloatArrayRegion(statsOut, 0, 4, values);
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeAnalyze(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray binsOut, jint maxBins) {
    yieyu_session *session = (yieyu_session *) (intptr_t) handle;
    if (session == nullptr || binsOut == nullptr) return 0;

    jsize length = env->GetArrayLength(binsOut);
    int capacity = (int) length < (int) maxBins ? (int) length : (int) maxBins;
    if (capacity <= 0) return 0;

    jfloat *buffer = env->GetFloatArrayElements(binsOut, nullptr);
    if (buffer == nullptr) return 0;
    int written = yieyu_analyze_bins(session, buffer, capacity);
    env->ReleaseFloatArrayElements(binsOut, buffer, 0);
    return written;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeLosslessPoll(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jdoubleArray out) {
    yieyu_session *session = (yieyu_session *) (intptr_t) handle;
    if (session == nullptr || out == nullptr) return 0;
    if (env->GetArrayLength(out) < YIEYU_LOSSLESS_SLOTS) return 0;

    static_assert(YIEYU_LOSSLESS_SLOTS == 8, "槽位布局变了就要同步 LosslessReport.fromSlots");
    double report[YIEYU_LOSSLESS_SLOTS];
    const int written = yieyu_session_lossless_poll(session, report, YIEYU_LOSSLESS_SLOTS);
    /* Kotlin 只有在返回值正好等于 SLOTS 时才认；少一个就是"永远显示 -" */
    if (written != YIEYU_LOSSLESS_SLOTS) return 0;
    env->SetDoubleArrayRegion(out, 0, written, report);
    return written;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeLosslessReset(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_session_lossless_reset((yieyu_session *) (intptr_t) handle);
}

// ---- Steam Audio 自检 ----
extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativePhononAvailable(
        JNIEnv *env, jobject /*thiz*/) {
    return yieyu_phonon_available() != 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativePhononVersion(
        JNIEnv *env, jobject /*thiz*/) {
    return (jint) yieyu_phonon_version();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativePhononSmoke(
        JNIEnv *env, jobject /*thiz*/) {
    return (jint) yieyu_phonon_smoke();
}

// ---- 会话上的 31 段 EQ（P2-①）----
extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetEq(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jboolean enabled, jint bands,
        jfloatArray gainsDb) {
    yieyu_session *session = (yieyu_session *) (intptr_t) handle;
    if (session == nullptr) return;
    if (gainsDb == nullptr) {
        yieyu_session_set_eq(session, enabled != JNI_FALSE ? 1 : 0, (int) bands, nullptr, 0);
        return;
    }
    jsize length = env->GetArrayLength(gainsDb);
    jsize copy = length < 31 ? length : 31;
    float stack[31];
    for (int i = 0; i < 31; ++i) stack[i] = 0.0f;
    env->GetFloatArrayRegion(gainsDb, 0, copy, stack);
    yieyu_session_set_eq(session, enabled != JNI_FALSE ? 1 : 0, (int) bands, stack, (int) copy);
}

// ---- 会话上的"味精"（黑胶/胆机，P2-②）----
extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetVinyl(
        JNIEnv *, jobject /*thiz*/, jlong handle, jboolean enabled, jfloat amount,
        jboolean tube, jboolean noise, jboolean wow) {
    auto *session = (yieyu_session *) (intptr_t) handle;
    if (session == nullptr) return;
    yieyu_session_set_vinyl(session, enabled != JNI_FALSE ? 1 : 0, (float) amount,
                            tube != JNI_FALSE ? 1 : 0, noise != JNI_FALSE ? 1 : 0,
                            wow != JNI_FALSE ? 1 : 0, 1 /* 蓝牙防毛刺低通默认开 */);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeTiming(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray out) {
    auto *session = (yieyu_session *) (intptr_t) handle;
    if (session == nullptr || out == nullptr) return;
    yieyu_process_timing timing;
    yieyu_session_get_timing(session, &timing);
    const double avg_ns = timing.blocks > 0
                          ? (double) timing.total_ns / (double) timing.blocks
                          : 0.0;
    // 6 个独立数值，不要打包 —— 打包省一次调用，却让读的人猜位运算（属于特判补丁）
    float values[6];
    values[0] = (float) timing.blocks;
    values[1] = (float) timing.last_ns;
    values[2] = (float) avg_ns;
    values[3] = (float) timing.max_ns;
    values[4] = (float) timing.over_budget;
    values[5] = (float) timing.budget_ns;
    const jsize count = env->GetArrayLength(out) < 6 ? env->GetArrayLength(out) : 6;
    env->SetFloatArrayRegion(out, 0, count, values);

}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeLoadIr(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jbyteArray bytes) {
    if (bytes == nullptr) return 0;
    const jsize size = env->GetArrayLength(bytes);
    if (size <= 0) return 0;
    jbyte *data = env->GetByteArrayElements(bytes, nullptr);
    if (data == nullptr) return 0;
    const int ok = yieyu_session_load_ir((yieyu_session *) (intptr_t) handle,
                                        (const unsigned char *) data, (int) size);
    env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);
    return ok;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeConvDebug(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jintArray out) {
    if (out == nullptr) return;
    jint values[10] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    yieyu_session_conv_debug((yieyu_session *) (intptr_t) handle, values, 10);
    const jsize count = env->GetArrayLength(out) < 10 ? env->GetArrayLength(out) : 10;


    env->SetIntArrayRegion(out, 0, count, values);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeIrReady(

        JNIEnv *, jobject /*thiz*/, jlong handle) {
    return (jint) yieyu_session_ir_ready((yieyu_session *) (intptr_t) handle);
}

// ---------------------------------------------------------------- 升频（Hi-Res）

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeCreate(
        JNIEnv *, jobject /*thiz*/, jint in_rate, jint channels, jint out_rate) {
    return (jlong) (intptr_t) yieyu_hires_create(in_rate, channels, out_rate);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeDestroy(JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_hires_destroy((yieyu_hires *) (intptr_t) handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeReset(JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_hires_reset((yieyu_hires *) (intptr_t) handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeMaxFrames(
        JNIEnv *, jobject /*thiz*/, jlong handle, jint in_frames) {
    return (jint) yieyu_hires_max_frames((yieyu_hires *) (intptr_t) handle, in_frames);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeProcess(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jobject input, jint input_frames,
        jobject output, jint out_capacity_frames) {
    yieyu_hires *h = (yieyu_hires *) (intptr_t) handle;
    if (h == nullptr || input == nullptr || output == nullptr) return 0;
    auto *in_bytes = (const uint8_t *) env->GetDirectBufferAddress(input);
    auto *out_bytes = (uint8_t *) env->GetDirectBufferAddress(output);
    if (in_bytes == nullptr || out_bytes == nullptr) return 0;
    return (jint) yieyu_hires_process_i16(h, (const int16_t *) in_bytes, input_frames,
                                          (int16_t *) out_bytes, out_capacity_frames);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeDebug(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jintArray out) {
    if (out == nullptr) return;
    jint values[4] = {0, 0, 0, 0};
    yieyu_hires_debug((yieyu_hires *) (intptr_t) handle, values, 4);
    const jsize count = env->GetArrayLength(out) < 4 ? env->GetArrayLength(out) : 4;
    env->SetIntArrayRegion(out, 0, count, values);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeOutRate(JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_hires *h = (yieyu_hires *) (intptr_t) handle;
    if (h == nullptr) return 0;
    int values[4] = {0, 0, 0, 0};
    yieyu_hires_debug(h, values, 4);
    return values[3];
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeInRate(JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_hires *h = (yieyu_hires *) (intptr_t) handle;
    if (h == nullptr) return 0;
    int values[4] = {0, 0, 0, 0};
    yieyu_hires_debug(h, values, 4);
    return values[2];
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetHrtf(

        JNIEnv *, jobject /*thiz*/, jlong handle, jboolean on) {
    return (jint) yieyu_session_set_hrtf((yieyu_session *) (intptr_t) handle, on != JNI_FALSE ? 1 : 0);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetHrtfListener(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray values) {
    if (values == nullptr) return;
    if (env->GetArrayLength(values) < 9) return;
    float local[9];
    env->GetFloatArrayRegion(values, 0, 9, local);
    yieyu_session_set_hrtf_listener((yieyu_session *) (intptr_t) handle, local);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeHrtfReady(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    return (jint) yieyu_session_hrtf_ready((yieyu_session *) (intptr_t) handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeHrtfDebug(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jintArray out) {
    if (out == nullptr) return;
    jint values[4] = {0, 0, 0, 0};
    yieyu_session_hrtf_debug((yieyu_session *) (intptr_t) handle, values, 4);
    const jsize count = env->GetArrayLength(out) < 4 ? env->GetArrayLength(out) : 4;
    env->SetIntArrayRegion(out, 0, count, values);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetReverb(


        JNIEnv *, jobject /*thiz*/, jlong handle, jint preset, jfloat wet) {
    yieyu_session_set_reverb((yieyu_session *) (intptr_t) handle, (int) preset, (float) wet);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetReverbMix(
        JNIEnv *, jobject /*thiz*/, jlong handle, jfloat dry, jfloat wetGain) {
    yieyu_session_set_reverb_mix((yieyu_session *) (intptr_t) handle, (float) dry, (float) wetGain);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeReverbPreset(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    return (jint) yieyu_session_reverb_preset((yieyu_session *) (intptr_t) handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetSurround(

        JNIEnv *, jobject /*thiz*/, jlong handle, jint mode, jfloat amount, jfloat speed) {
    yieyu_session_set_surround((yieyu_session *) (intptr_t) handle, (int) mode, (float) amount,
                               (float) speed);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSurroundMode(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    return (jint) yieyu_session_surround_mode((yieyu_session *) (intptr_t) handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeVinylEnabled(


        JNIEnv *, jobject /*thiz*/, jlong handle) {
    auto *session = (yieyu_session *) (intptr_t) handle;
    return yieyu_session_vinyl_enabled(session) != 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeEqEnabled(
        JNIEnv *env, jobject /*thiz*/, jlong handle) {
    yieyu_session *session = (yieyu_session *) (intptr_t) handle;
    return yieyu_session_eq_enabled(session) != 0 ? JNI_TRUE : JNI_FALSE;
}
