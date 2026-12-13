/*
 * 波形 + 静音的 C ABI 实现与 JNI 薄壳（同 eq31 的分层：内核 waveform.h
 * 纯 C++，这里只做句柄搬运；JNI 段仅 Android 编译，主机测试可直接链本文件）。
 */
#include "waveform_abi.h"

#include <limits>
#include <memory>

#include "waveform.h"

struct yieyu_waveform {
    yieyu::WaveformCore core;
};

struct yieyu_silence {
    yieyu::SilenceCore core;
};

extern "C" {

yieyu_waveform *yieyu_waveform_create(int64_t total_frames, int bucket_count,
                                      int channels) {
    auto wave = std::make_unique<yieyu_waveform>();
    if (!wave->core.configure(total_frames, bucket_count, channels)) return nullptr;
    return wave.release();
}

yieyu_waveform *yieyu_waveform_create_ms(int64_t duration_ms, int sample_rate,
                                         int bucket_count, int channels) {
    // 短路顺序保证做除法时 sample_rate 已在 8k..768k；duration 过大时
    // duration*sample_rate 会溢出 int64，先挡
    if (duration_ms <= 0 || sample_rate < 8000 || sample_rate > 768000 ||
        duration_ms > std::numeric_limits<int64_t>::max() / sample_rate) {
        return nullptr;
    }
    const int64_t total_frames = duration_ms * sample_rate / 1000;
    return yieyu_waveform_create(total_frames, bucket_count, channels);
}

void yieyu_waveform_destroy(yieyu_waveform *wave) { delete wave; }

void yieyu_waveform_reset(yieyu_waveform *wave) {
    if (wave != nullptr) wave->core.reset();
}

int yieyu_waveform_bucket_count(const yieyu_waveform *wave) {
    return wave == nullptr ? 0 : wave->core.bucket_count();
}

int64_t yieyu_waveform_total_frames(const yieyu_waveform *wave) {
    return wave == nullptr ? 0 : wave->core.total_frames();
}

int yieyu_waveform_channels(const yieyu_waveform *wave) {
    return wave == nullptr ? 0 : wave->core.channels();
}

int64_t yieyu_waveform_feed_i16(yieyu_waveform *wave, const int16_t *in,
                                int64_t start_frame, int64_t frame_count) {
    return wave == nullptr ? 0 : wave->core.feed_i16(in, start_frame, frame_count);
}

float yieyu_waveform_snapshot(const yieyu_waveform *wave, float *out_peaks,
                              float *out_bucket_coverage, int capacity) {
    if (wave == nullptr || out_peaks == nullptr ||
        capacity < wave->core.bucket_count()) {
        return -1.0f;
    }
    return wave->core.snapshot(out_peaks, out_bucket_coverage);
}

yieyu_silence *yieyu_silence_create(int64_t total_frames, int sample_rate,
                                    int channels, float threshold_dbfs,
                                    int min_silence_ms, int confirm_ms,
                                    int window_ms) {
    auto silence = std::make_unique<yieyu_silence>();
    if (!silence->core.configure(total_frames, sample_rate, channels, threshold_dbfs,
                                 min_silence_ms, confirm_ms, window_ms)) {
        return nullptr;
    }
    return silence.release();
}

void yieyu_silence_destroy(yieyu_silence *silence) { delete silence; }

void yieyu_silence_reset(yieyu_silence *silence) {
    if (silence != nullptr) silence->core.reset();
}

int64_t yieyu_silence_total_frames(const yieyu_silence *silence) {
    return silence == nullptr ? 0 : silence->core.total_frames();
}

int yieyu_silence_channels(const yieyu_silence *silence) {
    return silence == nullptr ? 0 : silence->core.channels();
}

void yieyu_silence_set_threshold_dbfs(yieyu_silence *silence, float threshold_dbfs) {
    if (silence != nullptr) silence->core.set_threshold_dbfs(threshold_dbfs);
}

void yieyu_silence_set_min_silence_ms(yieyu_silence *silence, int min_silence_ms) {
    if (silence != nullptr) silence->core.set_min_silence_ms(min_silence_ms);
}

int64_t yieyu_silence_feed_i16(yieyu_silence *silence, const int16_t *in,
                               int64_t start_frame, int64_t frame_count) {
    return silence == nullptr ? 0
                              : silence->core.feed_i16(in, start_frame, frame_count);
}

int yieyu_silence_snapshot(const yieyu_silence *silence,
                           yieyu_silence_result *out) {
    if (silence == nullptr || out == nullptr) return 0;
    const yieyu::SilenceResult result = silence->core.snapshot();
    out->head_silence_end_frame = result.head_silence_end_frame;
    out->tail_silence_start_frame = result.tail_silence_start_frame;
    out->coverage = result.coverage;
    return 1;
}

}  // extern "C"

#ifdef __ANDROID__

#include <jni.h>

#include <cstdint>

/* DirectByteBuffer 校验，与 eq31_jni 同契约：offset/length 为字节，
 * 须落在容量内且 2 字节对齐（int16）。 */
static bool direct_range_ok(JNIEnv *env, jobject buffer, int64_t offset,
                            int64_t length, const uint8_t **out_addr) {
    if (buffer == nullptr || offset < 0 || length < 0) return false;
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity < 0) return false;
    if (offset + length > static_cast<int64_t>(capacity)) return false;
    const uint8_t *base =
            static_cast<const uint8_t *>(env->GetDirectBufferAddress(buffer));
    if (base == nullptr) return false;
    if ((reinterpret_cast<uintptr_t>(base + offset) & 1u) != 0) return false;
    *out_addr = base + offset;
    return true;
}

static inline yieyu_waveform *wave_of(jlong handle) {
    return reinterpret_cast<yieyu_waveform *>(static_cast<intptr_t>(handle));
}

static inline yieyu_silence *silence_of(jlong handle) {
    return reinterpret_cast<yieyu_silence *>(static_cast<intptr_t>(handle));
}

/* 两个门面的 feed 形状一致：帧数由字节数/帧宽推出。声道须与 create
 * 配置一致（内核按配置声道读样本，传错会越界），且须整帧；短路保证
 * 算 channels*2 时 channels 已等于配置声道（1..8），不溢出不除零。 */
template <typename Handle, typename Feed>
static jint feed_buffer(JNIEnv *env, Handle *handle, int expected_channels,
                        jobject buffer, jint offset, jint length_bytes,
                        jlong start_frame, int channels, Feed feed) {
    const uint8_t *addr = nullptr;
    if (handle == nullptr || channels != expected_channels ||
        length_bytes % (channels * 2) != 0 ||
        !direct_range_ok(env, buffer, offset, length_bytes, &addr)) {
        return 0;
    }
    const int64_t frames = length_bytes / (channels * 2);
    return static_cast<jint>(feed(handle, reinterpret_cast<const int16_t *>(addr),
                                  static_cast<int64_t>(start_frame), frames));
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeWaveform_nativeCreate(
        JNIEnv *, jobject, jlong total_frames, jint bucket_count, jint channels) {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(yieyu_waveform_create(
            static_cast<int64_t>(total_frames), bucket_count, channels)));
}

JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeWaveform_nativeDestroy(JNIEnv *, jobject,
                                                              jlong handle) {
    yieyu_waveform_destroy(wave_of(handle));
}

JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeWaveform_nativeReset(JNIEnv *, jobject,
                                                            jlong handle) {
    yieyu_waveform_reset(wave_of(handle));
}

JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeWaveform_nativeFeed(
        JNIEnv *env, jobject, jlong handle, jobject buffer, jint offset,
        jint length_bytes, jlong start_frame, jint channels) {
    yieyu_waveform *wave = wave_of(handle);
    return feed_buffer(env, wave, yieyu_waveform_channels(wave), buffer, offset,
                       length_bytes, start_frame, channels,
                       yieyu_waveform_feed_i16);
}

JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeWaveform_nativeSnapshot(
        JNIEnv *env, jobject, jlong handle, jfloatArray peaks,
        jfloatArray bucket_coverage) {
    yieyu_waveform *wave = wave_of(handle);
    if (wave == nullptr || peaks == nullptr) return -1.0f;
    const int buckets = yieyu_waveform_bucket_count(wave);
    if (env->GetArrayLength(peaks) < buckets) return -1.0f;
    if (bucket_coverage != nullptr && env->GetArrayLength(bucket_coverage) < buckets) {
        return -1.0f;
    }
    if (env->ExceptionCheck()) return -1.0f;
    // 桶数 <= 8192，栈上两块临时缓冲封顶 64KB 内；实际 240 桶仅 1.9KB。
    float peak_buf[yieyu::kWaveformMaxBuckets];
    float coverage_buf[yieyu::kWaveformMaxBuckets];
    const float coverage = yieyu_waveform_snapshot(
            wave, peak_buf, bucket_coverage != nullptr ? coverage_buf : nullptr,
            buckets);
    if (coverage < 0.0f) return -1.0f;
    env->SetFloatArrayRegion(peaks, 0, buckets, peak_buf);
    if (bucket_coverage != nullptr) {
        env->SetFloatArrayRegion(bucket_coverage, 0, buckets, coverage_buf);
    }
    return env->ExceptionCheck() ? -1.0f : coverage;
}

JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeSilence_nativeCreate(
        JNIEnv *, jobject, jlong total_frames, jint sample_rate, jint channels,
        jfloat threshold_dbfs, jint min_silence_ms, jint confirm_ms, jint window_ms) {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(yieyu_silence_create(
            static_cast<int64_t>(total_frames), sample_rate, channels, threshold_dbfs,
            min_silence_ms, confirm_ms, window_ms)));
}

JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeSilence_nativeDestroy(JNIEnv *, jobject,
                                                             jlong handle) {
    yieyu_silence_destroy(silence_of(handle));
}

JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeSilence_nativeReset(JNIEnv *, jobject,
                                                           jlong handle) {
    yieyu_silence_reset(silence_of(handle));
}

JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeSilence_nativeFeed(
        JNIEnv *env, jobject, jlong handle, jobject buffer, jint offset,
        jint length_bytes, jlong start_frame, jint channels) {
    yieyu_silence *silence = silence_of(handle);
    return feed_buffer(env, silence, yieyu_silence_channels(silence), buffer,
                       offset, length_bytes, start_frame, channels,
                       yieyu_silence_feed_i16);
}

JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeSilence_nativeSetThresholdDbfs(
        JNIEnv *, jobject, jlong handle, jfloat threshold_dbfs) {
    yieyu_silence_set_threshold_dbfs(silence_of(handle), threshold_dbfs);
}

JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeSilence_nativeSetMinSilenceMs(
        JNIEnv *, jobject, jlong handle, jint min_silence_ms) {
    yieyu_silence_set_min_silence_ms(silence_of(handle), min_silence_ms);
}

/** out[0]=head 结束帧，out[1]=tail 开始帧（-1 未知）；返回覆盖率，-1 失败。 */
JNIEXPORT jfloat JNICALL
Java_com_yieyu_core_nativebridge_NativeSilence_nativeSnapshot(
        JNIEnv *env, jobject, jlong handle, jlongArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 2) return -1.0f;
    if (env->ExceptionCheck()) return -1.0f;
    yieyu_silence_result result;
    if (!yieyu_silence_snapshot(silence_of(handle), &result)) return -1.0f;
    const jlong frames[2] = {static_cast<jlong>(result.head_silence_end_frame),
                             static_cast<jlong>(result.tail_silence_start_frame)};
    env->SetLongArrayRegion(out, 0, 2, frames);
    return env->ExceptionCheck() ? -1.0f : result.coverage;
}

}  // extern "C"

#endif  // __ANDROID__
