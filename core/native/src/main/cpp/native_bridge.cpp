#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <new>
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

/* 单次数组路径样本上限：极大 length 以前会 bad_alloc 穿透 JNI（条目 10） */
constexpr jint kMaxArraySamples = 1 << 20;
/* thread_local 缓冲保留上限：超过就释放，避免只增不减常驻（条目 41） */
constexpr size_t kMaxRetained = 1 << 18;

template <typename T>
bool ensure_buffer(std::vector<T> &buffer, size_t needed) {
    try {
        if (buffer.size() < needed) buffer.resize(needed);
        return true;
    } catch (...) {
        return false;
    }
}

template <typename T>
void trim_buffer(std::vector<T> &buffer) {
    if (buffer.capacity() > kMaxRetained) {
        std::vector<T>().swap(buffer);
    }
}

/*
 * 读 ShortArray 前段。先查 length<=数组实际长度（旧实现 length>pcm.size
 * 时 GetShortArrayRegion 挂 pending exception 后仍继续 FFT/增益/Set 回写），
 * 任何 JNI 异常都立即停手返回 false，异常保持挂起由 JVM 抛出。
 */
bool read_region(JNIEnv *env, jshortArray array, jint length) {
    if (array == nullptr || length <= 0 || length > kMaxArraySamples) return false;
    const jsize array_length = env->GetArrayLength(array);
    if (env->ExceptionCheck()) return false;
    if (length > array_length) return false;
    if (!ensure_buffer(t_pcm, static_cast<size_t>(length))) return false;
    env->GetShortArrayRegion(array, 0, length, t_pcm.data());
    return !env->ExceptionCheck();
}

/*
 * DirectByteBuffer 校验（条目 3）：Kotlin 传的 offset/length 为准，
 * 不看 position/limit。查 0<=offset、length>=0、offset+length<=capacity
 * （int64 防溢出）、int16 对齐。output 同样查容量足够。
 */
bool direct_range_ok(JNIEnv *env, jobject buffer, int64_t offset,
                     int64_t length, const uint8_t **out_addr) {
    if (buffer == nullptr || offset < 0 || length < 0) return false;
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity < 0) return false;
    if (offset + length > (int64_t) capacity) return false;
    const uint8_t *base = (const uint8_t *) env->GetDirectBufferAddress(buffer);
    if (base == nullptr) return false;
    if (((uintptr_t) (base + offset) & 1u) != 0) return false;
    *out_addr = base + offset;
    return true;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeSpectrum(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length,
        jint channels, jint fftSize, jfloatArray outBins) {
    if (pcm == nullptr || outBins == nullptr || length <= 0) {
        return 0;
    }
    if (!read_region(env, pcm, length)) return 0;

    const jsize binCount = env->GetArrayLength(outBins);
    if (env->ExceptionCheck() || binCount <= 0 || binCount > 8192) {
        trim_buffer(t_pcm);
        return 0;
    }
    if (!ensure_buffer(t_bins, static_cast<size_t>(binCount))) {
        trim_buffer(t_pcm);
        return 0;
    }
    std::fill(t_bins.begin(), t_bins.begin() + binCount, 0.0f);

    int written = 0;
    try {
        written = yieyu_spectrum_pcm16(t_pcm.data(), length, channels, fftSize,
                                       t_bins.data(), static_cast<int>(binCount));
    } catch (...) {
        written = 0;
    }
    /* 尾部 bin 清零回写，不残留上一帧旧值 */
    env->SetFloatArrayRegion(outBins, 0, binCount, t_bins.data());
    trim_buffer(t_pcm);
    trim_buffer(t_bins);
    if (env->ExceptionCheck()) return 0;
    return written;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeApplyGain(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length, jfloat gain) {
    if (pcm == nullptr || length <= 0) {
        return;
    }
    if (!read_region(env, pcm, length)) return;
    yieyu_apply_gain(t_pcm.data(), length, gain);
    env->SetShortArrayRegion(pcm, 0, length, t_pcm.data());
    trim_buffer(t_pcm);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativeApplyGainSoft(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length, jfloat gain) {
    if (pcm == nullptr || length <= 0) {
        return;
    }
    if (!read_region(env, pcm, length)) return;
    yieyu_apply_gain_soft(t_pcm.data(), length, gain);
    env->SetShortArrayRegion(pcm, 0, length, t_pcm.data());
    trim_buffer(t_pcm);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioBridge_nativePeakLevel(
        JNIEnv *env, jobject /*thiz*/, jshortArray pcm, jint length, jint channels) {
    if (pcm == nullptr || length <= 0) {
        return 0.0f;
    }
    if (!read_region(env, pcm, length)) return 0.0f;
    const float peak = yieyu_peak_level(t_pcm.data(), length, channels);
    trim_buffer(t_pcm);
    return peak;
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
    if (stringClass == nullptr) return nullptr; /* 异常已挂起，不再建数组 */
    if (raw == nullptr) {
        jobjectArray empty = env->NewObjectArray(0, stringClass, nullptr);
        env->DeleteLocalRef(stringClass);
        return empty;
    }

    // ~0.5MB：不能放栈上；thread_local 保证并发解析不串数据
    thread_local yieyu_lrc_result result;
    const char *chars = env->GetStringUTFChars(raw, nullptr);
    if (chars == nullptr) {
        env->DeleteLocalRef(stringClass);
        return nullptr;
    }
    const int count = yieyu_parse_lrc(chars, &result);
    const int truncated = result.truncated;
    env->ReleaseStringUTFChars(raw, chars);

    /*
     * 截断契约（条目 18）：有截断时在末尾多发一条 "\x01TRUNCATED" 标记。
     * 现有 Kotlin 解析对它 mapNotNull 丢弃（分隔符在下标 0），向后兼容；
     * Kotlin 批次可据此提示"歌词不完整"。
     */
    const int total = count + (truncated != 0 ? 1 : 0);
    jobjectArray array = env->NewObjectArray(total, stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    if (array == nullptr) return nullptr;
    for (int i = 0; i < total; ++i) {
        char buffer[YIEYU_LRC_MAX_TEXT + 24];
        if (i < count) {
            snprintf(buffer, sizeof(buffer), "%ld%c%s", result.lines[i].time_ms, 1,
                     result.lines[i].text);
        } else {
            snprintf(buffer, sizeof(buffer), "%cTRUNCATED", 1);
        }
        jstring entry = env->NewStringUTF(buffer);
        if (entry == nullptr) {
            env->DeleteLocalRef(array);
            return nullptr; /* OOM 异常已挂起 */
        }
        env->SetObjectArrayElement(array, i, entry);
        env->DeleteLocalRef(entry); /* 每轮删，避免 1024 条溢出局部引用表 */
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(array);
            return nullptr;
        }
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
    if (stringClass == nullptr) return nullptr;
    if (raw == nullptr) {
        jobjectArray empty = env->NewObjectArray(0, stringClass, nullptr);
        env->DeleteLocalRef(stringClass);
        return empty;
    }

    // 4096 条 * ~1.3KB ≈ 5.3MB，不能放栈上；thread_local 并发互不干扰
    thread_local yieyu_yrc_result result;
    const char *chars = env->GetStringUTFChars(raw, nullptr);
    if (chars == nullptr) {
        env->DeleteLocalRef(stringClass);
        return nullptr;
    }
    const int count = yieyu_parse_yrc(chars, &result);
    const int truncated = result.truncated;
    env->ReleaseStringUTFChars(raw, chars);

    const int total = count + (truncated != 0 ? 1 : 0);
    jobjectArray array = env->NewObjectArray(total, stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    if (array == nullptr) return nullptr;
    for (int i = 0; i < total; ++i) {
        char buffer[YIEYU_YRC_MAX_LINE_TEXT + YIEYU_YRC_MAX_WORD_TEXT + 96];
        if (i < count) {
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
        } else {
            snprintf(buffer, sizeof(buffer), "%cTRUNCATED", 1);
        }
        jstring entry = env->NewStringUTF(buffer);
        if (entry == nullptr) {
            env->DeleteLocalRef(array);
            return nullptr;
        }
        env->SetObjectArrayElement(array, i, entry);
        env->DeleteLocalRef(entry);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(array);
            return nullptr;
        }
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
    if (session == nullptr || lengthBytes <= 0 || (lengthBytes & 1) != 0) {
        return JNI_FALSE;
    }
    /* 容量/偏移/对齐校验（条目 3）：offset/length 为准，不看 position/limit；
     * 奇数 lengthBytes 不是整样本，拒绝让 Kotlin 回退。 */
    const uint8_t *inBytes = nullptr;
    if (!direct_range_ok(env, input, inputOffset, lengthBytes, &inBytes)) {
        return JNI_FALSE;
    }
    const uint8_t *outBytes = nullptr;
    if (output != nullptr &&
        !direct_range_ok(env, output, outputOffset, lengthBytes, &outBytes)) {
        return JNI_FALSE;
    }

    yieyu_block_stats stats;
    memset(&stats, 0, sizeof(stats));
    int processed = 0;
    try {
        processed = yieyu_process_block(
                session,
                (const int16_t *) inBytes,
                (int) (lengthBytes / 2),
                outBytes != nullptr ? (int16_t *) outBytes : nullptr,
                (float) gain,
                applyGain != JNI_FALSE ? 1 : 0,
                &stats);
    } catch (...) {
        return JNI_FALSE;
    }
    /* 会话已死等失败：out 未写，必须报 FALSE 让 Kotlin 字节直传，
     * 以前无条件 TRUE 会把未写的输出缓冲当成功送出（静音/旧样本） */
    if (processed == 0) return JNI_FALSE;

    if (statsOut != nullptr && env->GetArrayLength(statsOut) >= 4 &&
        !env->ExceptionCheck()) {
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
    if (env->ExceptionCheck()) return 0;
    int capacity = (int) length < (int) maxBins ? (int) length : (int) maxBins;
    if (capacity <= 0 || capacity > 8192) return 0;

    jfloat *buffer = env->GetFloatArrayElements(binsOut, nullptr);
    if (buffer == nullptr) return 0;
    int written = 0;
    try {
        /* session 层先把 capacity 个 bin 清零，尾部不残留旧值 */
        written = yieyu_analyze_bins(session, buffer, capacity);
    } catch (...) {
        written = 0;
    }
    env->ReleaseFloatArrayElements(binsOut, buffer, 0);
    return written;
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
    if (env->ExceptionCheck() || length < 0) return;
    jsize copy = length < 31 ? length : 31;
    float stack[31];
    for (int i = 0; i < 31; ++i) stack[i] = 0.0f;
    if (copy > 0) {
        env->GetFloatArrayRegion(gainsDb, 0, copy, stack);
        if (env->ExceptionCheck()) return;
    }
    /* copy==10 时 session 层走十段链路（条目 9），无需新签名 */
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
    /*
     * 协议变更（条目 41）：时间字段单位改微秒。Float 传纳秒超过 2^24
     * （约 16.7ms）就开始量化丢精度；微秒下 2^24 ≈ 16.7 秒，诊断足够。
     * Kotlin 侧 timing() 需同步：last/avg/max/budget 按微秒读（或 *1000
     * 还原纳秒）。blocks/over_budget 仍是计数。
     */
    float values[6];
    values[0] = (float) timing.blocks;
    values[1] = (float) ((double) timing.last_ns / 1000.0);
    values[2] = (float) (avg_ns / 1000.0);
    values[3] = (float) ((double) timing.max_ns / 1000.0);
    values[4] = (float) timing.over_budget;
    values[5] = (float) (timing.budget_ns / 1000.0);
    const jsize out_length = env->GetArrayLength(out);
    if (env->ExceptionCheck() || out_length <= 0) return;
    const jsize count = out_length < 6 ? out_length : 6;
    env->SetFloatArrayRegion(out, 0, count, values);

}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeLoadIr(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jbyteArray bytes) {
    if (bytes == nullptr) return 0;
    const jsize size = env->GetArrayLength(bytes);
    if (env->ExceptionCheck()) return 0;
    /* IR 文件上限 64MB：超限在拷贝前拒绝，不先吃内存（条目 21） */
    if (size <= 0 || size > 64 * 1024 * 1024) return 0;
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
    const jsize out_length = env->GetArrayLength(out);
    if (env->ExceptionCheck() || out_length <= 0) return;
    const jsize count = out_length < 10 ? out_length : 10;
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
    if (h == nullptr || input_frames <= 0 || out_capacity_frames <= 0) return 0;
    const int channels = yieyu_hires_channels(h);
    if (channels <= 0) return 0;
    const uint8_t *in_bytes = nullptr;
    const uint8_t *out_bytes = nullptr;
    if (!direct_range_ok(env, input, 0,
                         (int64_t) input_frames * channels * 2, &in_bytes)) {
        return 0;
    }
    if (!direct_range_ok(env, output, 0,
                         (int64_t) out_capacity_frames * channels * 2,
                         &out_bytes)) {
        return 0;
    }
    try {
        return (jint) yieyu_hires_process_i16(h, (const int16_t *) in_bytes,
                                              input_frames,
                                              (int16_t *) out_bytes,
                                              out_capacity_frames);
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeHires_nativeDebug(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jintArray out) {
    if (out == nullptr) return;
    jint values[4] = {0, 0, 0, 0};
    yieyu_hires_debug((yieyu_hires *) (intptr_t) handle, values, 4);
    const jsize out_length = env->GetArrayLength(out);
    if (env->ExceptionCheck() || out_length <= 0) return;
    const jsize count = out_length < 4 ? out_length : 4;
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
    if (env->ExceptionCheck()) return;
    float local[9];
    env->GetFloatArrayRegion(values, 0, 9, local);
    if (env->ExceptionCheck()) return;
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
    const jsize out_length = env->GetArrayLength(out);
    if (env->ExceptionCheck() || out_length <= 0) return;
    const jsize count = out_length < 4 ? out_length : 4;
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

// ---- 会话上的人声 / R128 响度 / 假无损（第一波四内核接线）----
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetVocal(
        JNIEnv *, jobject /*thiz*/, jlong handle, jint mode, jfloat strength) {
    return (jint) yieyu_session_set_vocal(
            (yieyu_session *) (intptr_t) handle, (int) mode, (float) strength);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeLoudnessSnapshot(
        JNIEnv *env, jobject /*thiz*/, jlong handle,
        jdoubleArray doubles, jlongArray longs) {
    if (doubles == nullptr || longs == nullptr) return JNI_FALSE;
    if (env->GetArrayLength(doubles) < 6 || env->GetArrayLength(longs) < 2 ||
        env->ExceptionCheck()) {
        return JNI_FALSE;
    }
    yieyu_session_loudness snap;
    if (yieyu_session_loudness_snapshot(
                (yieyu_session *) (intptr_t) handle, &snap) == 0) {
        return JNI_FALSE;
    }
    const jdouble values[6] = {snap.momentary_lufs, snap.short_term_lufs,
                               snap.integrated_lufs, snap.true_peak_dbtp,
                               snap.sample_peak_dbfs, snap.duration_seconds};
    const jlong counts[2] = {(jlong) snap.frames, (jlong) snap.gated_blocks};
    env->SetDoubleArrayRegion(doubles, 0, 6, values);
    env->SetLongArrayRegion(longs, 0, 2, counts);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeLosslessReport(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 5 ||
        env->ExceptionCheck()) {
        return JNI_FALSE;
    }
    yieyu_session_lossless report;
    if (yieyu_session_lossless_report(
                (yieyu_session *) (intptr_t) handle, &report) == 0) {
        return JNI_FALSE;
    }
    const jfloat values[5] = {report.cutoff_hz, report.drop_db,
                              (jfloat) report.confidence,
                              (jfloat) report.verdict,
                              report.analyzed_seconds};
    env->SetFloatArrayRegion(out, 0, 5, values);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeResetAnalysis(
        JNIEnv *, jobject /*thiz*/, jlong handle) {
    yieyu_session_reset_analysis((yieyu_session *) (intptr_t) handle);
}

// ---- 会话上的耳机校正 / Crossfeed（第二波接线）----
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetHeadphoneEq(
        JNIEnv *, jobject /*thiz*/, jlong handle, jboolean enabled, jint profile,
        jfloat strength) {
    return (jint) yieyu_session_set_headphone_eq(
            (yieyu_session *) (intptr_t) handle, enabled != JNI_FALSE ? 1 : 0,
            (int) profile, (float) strength);
}
// ---- 会话上的修复（去削波 + 降噪，第三波）----
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetRestore(
        JNIEnv *, jobject /*thiz*/, jlong handle, jboolean declipEnabled,
        jfloat declipStrength, jboolean denoiseEnabled, jfloat denoiseStrength) {
    return (jint) yieyu_session_set_restore(
            (yieyu_session *) (intptr_t) handle,
            declipEnabled == JNI_TRUE ? 1 : 0, (float) declipStrength,
            denoiseEnabled == JNI_TRUE ? 1 : 0, (float) denoiseStrength);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetCrossfeed(
        JNIEnv *, jobject /*thiz*/, jlong handle, jfloat strength) {
    return (jint) yieyu_session_set_crossfeed(
            (yieyu_session *) (intptr_t) handle, (float) strength);
}

// ---- 会话上的四段压缩 + 激励器（第二波）----
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetMultiband(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jboolean enabled,
        jfloatArray gainDb, jfloatArray thresholdDb, jfloatArray ratio,
        jfloat exciter) {
    float gain[4], threshold[4], ratios[4];
    jfloatArray arrays[3] = {gainDb, thresholdDb, ratio};
    float *outs[3] = {gain, threshold, ratios};
    for (int i = 0; i < 3; ++i) {
        if (arrays[i] == nullptr || env->GetArrayLength(arrays[i]) < 4 ||
            env->ExceptionCheck()) {
            return 0;
        }
        env->GetFloatArrayRegion(arrays[i], 0, 4, outs[i]);
        if (env->ExceptionCheck()) return 0;
    }
    return (jint) yieyu_session_set_multiband(
            (yieyu_session *) (intptr_t) handle,
            enabled == JNI_TRUE ? 1 : 0, gain, threshold, ratios,
            (float) exciter);
}

// ---- 会话上的动态范围扩展器 + 房间校正 EQ（A 线）----
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetExpander(
        JNIEnv *, jobject /*thiz*/, jlong handle, jboolean enabled,
        jint mode, jfloat thresholdDb, jfloat ratio, jfloat attackMs,
        jfloat releaseMs) {
    return (jint) yieyu_session_set_expander(
            (yieyu_session *) (intptr_t) handle,
            enabled == JNI_TRUE ? 1 : 0, (int) mode, (float) thresholdDb,
            (float) ratio, (float) attackMs, (float) releaseMs);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetRoomEq(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jboolean enabled,
        jfloatArray gainsDb) {
    if (gainsDb == nullptr || env->GetArrayLength(gainsDb) < 31 ||
        env->ExceptionCheck()) {
        return 0;
    }
    float gains[31];
    env->GetFloatArrayRegion(gainsDb, 0, 31, gains);
    if (env->ExceptionCheck()) return 0;
    return (jint) yieyu_session_set_room_eq(
            (yieyu_session *) (intptr_t) handle,
            enabled == JNI_TRUE ? 1 : 0, gains, 31);
}

// ---- 会话上的 8D 旋转 + 相位分析（专业工具批）----
extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeSetOrbit8d(
        JNIEnv *, jobject /*thiz*/, jlong handle, jboolean enabled,
        jfloat speedHz, jfloat strength) {
    return (jint) yieyu_session_set_orbit8d(
            (yieyu_session *) (intptr_t) handle, enabled == JNI_TRUE ? 1 : 0,
            (float) speedHz, (float) strength);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeAudioSession_nativeAnalyzeStereo(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray statsOut,
        jfloatArray gonioOut) {
    yieyu_session *session = (yieyu_session *) (intptr_t) handle;
    if (session == nullptr || statsOut == nullptr || gonioOut == nullptr) {
        return 0;
    }
    const jsize stats_length = env->GetArrayLength(statsOut);
    const jsize gonio_length = env->GetArrayLength(gonioOut);
    if (env->ExceptionCheck() || stats_length < 9 || gonio_length < 2) {
        return 0;
    }
    jfloat *stats = env->GetFloatArrayElements(statsOut, nullptr);
    if (stats == nullptr) return 0;
    jfloat *gonio = env->GetFloatArrayElements(gonioOut, nullptr);
    if (gonio == nullptr) {
        env->ReleaseFloatArrayElements(statsOut, stats, JNI_ABORT);
        return 0;
    }
    int points = 0;
    try {
        points = yieyu_session_analyze_stereo(
                session, stats, (int) stats_length, gonio,
                (int) (gonio_length / 2));
    } catch (...) {
        points = 0;
    }
    env->ReleaseFloatArrayElements(statsOut, stats, 0);
    env->ReleaseFloatArrayElements(gonioOut, gonio, 0);
    return (jint) points;
}
