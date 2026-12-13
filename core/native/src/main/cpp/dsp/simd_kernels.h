// ---------------------------------------------------------------------------
// 热路径 SIMD 内核：卷积复数 MAC + 升频双声道点积 + 单点积（半带 FIR /
// 响度真峰值）+ 双声道同系数 biquad（EQ31 立体声配对）（纯 C++17，无 JNI）。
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

// 双声道配对版（float32x2，一条指令算左右两声道）：acc += a * b
inline float32x2_t mul_add2(float32x2_t acc, float32x2_t a, float32x2_t b) {
#if defined(__aarch64__)
    return vfma_f32(acc, a, b);
#else
    return vmla_f32(acc, a, b);
#endif
}

// acc -= a * b（双声道配对版）
inline float32x2_t mul_sub2(float32x2_t acc, float32x2_t a, float32x2_t b) {
#if defined(__aarch64__)
    return vfms_f32(acc, a, b);
#else
    return vmls_f32(acc, a, b);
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
#else
    // 标量兜底也写死 4 路部分和：单累加器是浮点加法延迟链（每步等上一步），
    // 部分和把链拆成 4 条独立链，x86/老 ARM 上都快一截；求和顺序变化的
    // 舍入差与向量版同量级（~1e-7），容差对拍口径不变。
    float sa0 = 0.0f, sa1 = 0.0f, sa2 = 0.0f, sa3 = 0.0f;
    float sb0 = 0.0f, sb1 = 0.0f, sb2 = 0.0f, sb3 = 0.0f;
    for (; k + 4 <= n; k += 4) {
        sa0 += a[k] * coeff[k];
        sa1 += a[k + 1] * coeff[k + 1];
        sa2 += a[k + 2] * coeff[k + 2];
        sa3 += a[k + 3] * coeff[k + 3];
        sb0 += b[k] * coeff[k];
        sb1 += b[k + 1] * coeff[k + 1];
        sb2 += b[k + 2] * coeff[k + 2];
        sb3 += b[k + 3] * coeff[k + 3];
    }
    *acc_a += (sa0 + sa1) + (sa2 + sa3);
    *acc_b += (sb0 + sb1) + (sb2 + sb3);
#endif
    for (; k < n; ++k) {
        *acc_a += a[k] * coeff[k];
        *acc_b += b[k] * coeff[k];
    }
}

/**
 * 单点积 Σ a[k]*b[k]（半带 FIR 16 抽头、真峰值插值 24 抽头）。
 * a/b 互不重叠，n 任意（含 0）。归约顺序同 dot2 口径。
 */
inline float dot(const float *__restrict a, const float *__restrict b, int n) {
    int k = 0;
    float acc = 0.0f;
#if YIEYU_SIMD_NEON
    float32x4_t sum0 = vdupq_n_f32(0.0f);
    float32x4_t sum1 = vdupq_n_f32(0.0f);
    for (; k + 8 <= n; k += 8) {
        sum0 = detail::mul_add(sum0, vld1q_f32(a + k), vld1q_f32(b + k));
        sum1 = detail::mul_add(sum1, vld1q_f32(a + k + 4), vld1q_f32(b + k + 4));
    }
    for (; k + 4 <= n; k += 4) {
        sum0 = detail::mul_add(sum0, vld1q_f32(a + k), vld1q_f32(b + k));
    }
    acc = detail::hsum(vaddq_f32(sum0, sum1));
#else
    float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
    for (; k + 4 <= n; k += 4) {
        s0 += a[k] * b[k];
        s1 += a[k + 1] * b[k + 1];
        s2 += a[k + 2] * b[k + 2];
        s3 += a[k + 3] * b[k + 3];
    }
    acc = (s0 + s1) + (s2 + s3);
#endif
    for (; k < n; ++k) acc += a[k] * b[k];
    return acc;
}

/**
 * 双声道同系数 biquad（转置直接 II 型，EQ31 立体声配对）：
 *   y = b0*x + s1;  s1 = b1*x - a1*y + s2;  s2 = b2*x - a2*y
 * 两声道共用一组系数、状态独立。IIR 逐样本递推无法沿时间向量化，
 * 但左右声道彼此独立——NEON 用 float32x2 一条指令算两声道，
 * 标量兜底把两条递推链交错写，靠指令级并行藏 FMA 延迟
 * （每声道运算顺序与逐声道标量版逐项一致，舍入差只来自 FMA 融合）。
 * buf_a/buf_b 就地处理、互不重叠，n 任意（含 0，状态不变）；
 * state = {s1_a, s2_a, s1_b, s2_b}，进出同布局。
 */
inline void biquad_pair(float *__restrict buf_a, float *__restrict buf_b, int n,
                        float b0, float b1, float b2, float a1, float a2,
                        float state[4]) {
#if YIEYU_SIMD_NEON
    const float32x2_t cb0 = vdup_n_f32(b0);
    const float32x2_t cb1 = vdup_n_f32(b1);
    const float32x2_t cb2 = vdup_n_f32(b2);
    const float32x2_t ca1 = vdup_n_f32(a1);
    const float32x2_t ca2 = vdup_n_f32(a2);
    float32x2_t s1 = vset_lane_f32(state[2], vdup_n_f32(state[0]), 1);
    float32x2_t s2 = vset_lane_f32(state[3], vdup_n_f32(state[1]), 1);
    for (int i = 0; i < n; ++i) {
        const float32x2_t x = vset_lane_f32(buf_b[i], vdup_n_f32(buf_a[i]), 1);
        const float32x2_t y = detail::mul_add2(s1, cb0, x);
        s1 = detail::mul_sub2(detail::mul_add2(s2, cb1, x), ca1, y);
        s2 = detail::mul_sub2(vmul_f32(cb2, x), ca2, y);
        buf_a[i] = vget_lane_f32(y, 0);
        buf_b[i] = vget_lane_f32(y, 1);
    }
    state[0] = vget_lane_f32(s1, 0);
    state[1] = vget_lane_f32(s2, 0);
    state[2] = vget_lane_f32(s1, 1);
    state[3] = vget_lane_f32(s2, 1);
#else
    float s1a = state[0], s2a = state[1], s1b = state[2], s2b = state[3];
    for (int i = 0; i < n; ++i) {
        const float xa = buf_a[i];
        const float xb = buf_b[i];
        const float ya = b0 * xa + s1a;
        const float yb = b0 * xb + s1b;
        s1a = b1 * xa - a1 * ya + s2a;
        s1b = b1 * xb - a1 * yb + s2b;
        s2a = b2 * xa - a2 * ya;
        s2b = b2 * xb - a2 * yb;
        buf_a[i] = ya;
        buf_b[i] = yb;
    }
    state[0] = s1a;
    state[1] = s2a;
    state[2] = s1b;
    state[3] = s2b;
#endif
}

}  // namespace simd
}  // namespace yieyu

#endif
