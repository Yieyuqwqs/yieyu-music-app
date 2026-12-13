// ---------------------------------------------------------------------------
// 热路径 SIMD 内核：卷积复数 MAC + 升频双声道点积（纯 C++17，无 JNI 依赖）。
//
// 为什么手写 intrinsics 而不是裸汇编：
//   编译器 -O2 已自动向量化逐元素循环（卷积 MAC 本就吃 NEON），但升频的
//   点积是归约型循环——没有快速数学许可时编译器不敢重排浮点加法顺序，
//   一直是标量一条条算。intrinsics 把归约顺序写死在代码里（4 路部分和），
//   拿到向量 FMA 的收益，又保留类型检查与标量兜底对照；裸汇编多拿的那
//   一截不值得三 ABI 三份维护 + 音频线程崩了没法查。
//   也不开 -ffast-math：finite-math-only 会把 NaN 净化检查优化成恒假，
//   那是承重墙（见 pcm_utils.c / convolver.h 的 isfinite 兜底）。
//
// 分发是编译期的，运行时零分支：
//   arm64-v8a        NEON + FMA（ARMv8 基线必带，无需运行时探测）
//   armeabi-v7a      仅当构建开了 NEON（__ARM_NEON）才走向量路，
//                    默认构建无此宏 → 标量兜底，老设备不 SIGILL
//   x86_64 / 宿主机  标量兜底（模拟器与主机测试；MAC 仍被编译器向量化）
//
// 数值口径：向量归约改变浮点求和顺序，与标量版差 ~1e-6 量级、
// to_i16 后至多 1 LSB，听感与标定（-58dB 等）不受影响；
// 主机测试以容差对拍标量参考，不假装逐位一致。
// ---------------------------------------------------------------------------

#ifndef YIEYU_SIMD_KERNELS_H
#define YIEYU_SIMD_KERNELS_H

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define YIEYU_SIMD_NEON 1
#else
#define YIEYU_SIMD_NEON 0
#endif

namespace yieyu {
namespace simd {

#if YIEYU_SIMD_NEON
namespace detail {

// 4 路部分和水平相加。arm64 有单指令 vaddvq；arm32 NEON 只能成对加。
inline float hsum(float32x4_t v) {
#if defined(__aarch64__)
    return vaddvq_f32(v);
#else
    const float32x2_t pair = vpadd_f32(vget_low_f32(v), vget_high_f32(v));
    return vget_lane_f32(vpadd_f32(pair, pair), 0);
#endif
}

// acc += a * b（arm64 真 FMA；arm32 NEON 无 FMA，用 MLA，精度同标量乘加）
inline float32x4_t mul_add(float32x4_t acc, float32x4_t a, float32x4_t b) {
#if defined(__aarch64__)
    return vfmaq_f32(acc, a, b);
#else
    return vmlaq_f32(acc, a, b);
#endif
}

// acc -= a * b
inline float32x4_t mul_sub(float32x4_t acc, float32x4_t a, float32x4_t b) {
#if defined(__aarch64__)
    return vfmsq_f32(acc, a, b);
#else
    return vmlsq_f32(acc, a, b);
#endif
}

}  // namespace detail
#endif  // YIEYU_SIMD_NEON

/**
 * 复数乘加累积（卷积分区 MAC 热循环）：
 *   acc_re[k] += hr[k]*xr[k] - hi[k]*xi[k]
 *   acc_im[k] += hr[k]*xi[k] + hi[k]*xr[k]
 * 六个数组互不重叠（调用方 acc 与 h/x 是不同缓冲），n 任意（含 0）。
 */
inline void complex_mac(float *__restrict acc_re, float *__restrict acc_im,
                        const float *__restrict hr, const float *__restrict hi,
                        const float *__restrict xr, const float *__restrict xi, int n) {
    int k = 0;
#if YIEYU_SIMD_NEON
    for (; k + 4 <= n; k += 4) {
        const float32x4_t h_r = vld1q_f32(hr + k);
        const float32x4_t h_i = vld1q_f32(hi + k);
        const float32x4_t x_r = vld1q_f32(xr + k);
        const float32x4_t x_i = vld1q_f32(xi + k);
        float32x4_t a_r = vld1q_f32(acc_re + k);
        float32x4_t a_i = vld1q_f32(acc_im + k);
        a_r = detail::mul_sub(detail::mul_add(a_r, h_r, x_r), h_i, x_i);
        a_i = detail::mul_add(detail::mul_add(a_i, h_r, x_i), h_i, x_r);
        vst1q_f32(acc_re + k, a_r);
        vst1q_f32(acc_im + k, a_i);
    }
#endif
    for (; k < n; ++k) {
        acc_re[k] += hr[k] * xr[k] - hi[k] * xi[k];
        acc_im[k] += hr[k] * xi[k] + hi[k] * xr[k];
    }
}

/**
 * 双声道同核点积（升频多相 FIR）：*acc_a += Σ a[k]*coeff[k]，
 * *acc_b += Σ b[k]*coeff[k]。coeff 只载一次喂两声道；n 任意（含 0，
 * 升频环形历史分两段调用时段长不定）。a/b/coeff 互不重叠。
 */
inline void dot2(const float *__restrict a, const float *__restrict b,
                 const float *__restrict coeff, int n,
                 float *__restrict acc_a, float *__restrict acc_b) {
    int k = 0;
#if YIEYU_SIMD_NEON
    // 两组向量累加器交错，藏 FMA 延迟（48 抽头时 6 轮 8-wide）
    float32x4_t sum_a0 = vdupq_n_f32(0.0f);
    float32x4_t sum_a1 = vdupq_n_f32(0.0f);
    float32x4_t sum_b0 = vdupq_n_f32(0.0f);
    float32x4_t sum_b1 = vdupq_n_f32(0.0f);
    for (; k + 8 <= n; k += 8) {
        const float32x4_t c0 = vld1q_f32(coeff + k);
        const float32x4_t c1 = vld1q_f32(coeff + k + 4);
        sum_a0 = detail::mul_add(sum_a0, vld1q_f32(a + k), c0);
        sum_a1 = detail::mul_add(sum_a1, vld1q_f32(a + k + 4), c1);
        sum_b0 = detail::mul_add(sum_b0, vld1q_f32(b + k), c0);
        sum_b1 = detail::mul_add(sum_b1, vld1q_f32(b + k + 4), c1);
    }
    for (; k + 4 <= n; k += 4) {
        const float32x4_t c = vld1q_f32(coeff + k);
        sum_a0 = detail::mul_add(sum_a0, vld1q_f32(a + k), c);
        sum_b0 = detail::mul_add(sum_b0, vld1q_f32(b + k), c);
    }
    *acc_a += detail::hsum(vaddq_f32(sum_a0, sum_a1));
    *acc_b += detail::hsum(vaddq_f32(sum_b0, sum_b1));
#endif
    for (; k < n; ++k) {
        *acc_a += a[k] * coeff[k];
        *acc_b += b[k] * coeff[k];
    }
}

}  // namespace simd
}  // namespace yieyu

#endif
