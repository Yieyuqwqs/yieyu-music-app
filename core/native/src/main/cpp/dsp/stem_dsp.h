#pragma once

// AI 分轨 DSP：Spleeter 口径 STFT/ISTFT（FFT4096、hop1024、周期 Hann、
// center=false、前 1024 bin 掩码、1024..2048 bin 置零），纯头文件可主机测。
// 布局约定：时域 planar [2][样本]；频域 [2][512 帧][1024 bin]，与模型
// 输入/输出 [2,1,512,1024] 逐元素对应。一块 512 帧推进 512*hop 个样本，
// 窗尾多出的 3072 样本以 carry 形式跨块传递，块间相位/重叠连续。

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <vector>

namespace yieyu::stem {

constexpr int kFftSize = 4096;
constexpr int kHop = 1024;
constexpr int kFramesPerChunk = 512;
constexpr int kBins = 1024;
constexpr int kChannels = 2;
constexpr int kChunkAdvance = kFramesPerChunk * kHop;             // 524288
constexpr int kChunkSamples = (kFramesPerChunk - 1) * kHop + kFftSize;  // 527360
constexpr int kCarrySamples = kChunkSamples - kChunkAdvance;      // 3072
constexpr std::size_t kSpecSize =
    static_cast<std::size_t>(kChannels) * kFramesPerChunk * kBins;  // 1048576

namespace detail {

struct Tables {
    float window[kFftSize];
    float twiddleRe[kFftSize / 2];
    float twiddleIm[kFftSize / 2];
    int reversed[kFftSize];

    Tables() {
        constexpr double kPi = 3.14159265358979323846;
        for (int i = 0; i < kFftSize; ++i) {
            // 周期 Hann（分母 N 不是 N-1）：与 Spleeter 训练口径一致
            window[i] = static_cast<float>(
                0.5 - 0.5 * std::cos(2.0 * kPi * i / kFftSize));
            int bits = 0;
            for (int v = i, b = 0; b < 12; ++b, v >>= 1) {
                bits = (bits << 1) | (v & 1);
            }
            reversed[i] = bits;
        }
        for (int i = 0; i < kFftSize / 2; ++i) {
            const double angle = -2.0 * kPi * i / kFftSize;
            twiddleRe[i] = static_cast<float>(std::cos(angle));
            twiddleIm[i] = static_cast<float>(std::sin(angle));
        }
    }
};

inline const Tables &tables() {
    static const Tables instance;
    return instance;
}

/** 迭代 radix-2 FFT 就地运算；inverse 时取共轭旋转因子并除以 N。 */
inline void fft(float *re, float *im, bool inverse) {
    const Tables &t = tables();
    for (int i = 0; i < kFftSize; ++i) {
        const int j = t.reversed[i];
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int len = 2; len <= kFftSize; len <<= 1) {
        const int half = len / 2;
        const int step = kFftSize / len;
        for (int base = 0; base < kFftSize; base += len) {
            for (int k = 0; k < half; ++k) {
                const float wr = t.twiddleRe[k * step];
                const float wi = inverse ? -t.twiddleIm[k * step]
                                         : t.twiddleIm[k * step];
                const int u = base + k;
                const int v = u + half;
                const float tr = re[v] * wr - im[v] * wi;
                const float ti = re[v] * wi + im[v] * wr;
                re[v] = re[u] - tr;
                im[v] = im[u] - ti;
                re[u] += tr;
                im[u] += ti;
            }
        }
    }
    const float scale = inverse ? 1.0f / kFftSize : 1.0f;
    for (int i = 0; i < kFftSize; ++i) {
        re[i] *= scale;
        im[i] *= scale;
    }
}

/** 限幅是管线必备件：掩码/ISTFT 会产出孤立尖峰（POC 实测峰值数百），
 * 非有限值一律归零，绝不把尖峰送进编码器。 */
inline float limitSample(float value) {
    return std::isfinite(value) ? std::clamp(value, -1.0f, 1.0f) : 0.0f;
}

/** Wiener 软掩码（sherpa-onnx 同式）：est^2 / (voc^2 + acc^2 + 1e-10)。 */
inline float wienerMask(float estimate, float other) {
    const float self = std::isfinite(estimate) ? estimate * estimate : 0.0f;
    const float rival = std::isfinite(other) ? other * other : 0.0f;
    return (self + 5e-11f) / (self + rival + 1e-10f);
}

}  // namespace detail

/** 一块时域 -> 幅度谱（模型输入）+ 复数谱（掩码用），三者同布局。 */
inline void stft(const float *planar, float *magnitude, float *real,
                 float *imag) {
    const detail::Tables &t = detail::tables();
    thread_local float re[kFftSize];
    thread_local float im[kFftSize];
    for (int ch = 0; ch < kChannels; ++ch) {
        const float *samples = planar + static_cast<std::size_t>(ch) * kChunkSamples;
        for (int frame = 0; frame < kFramesPerChunk; ++frame) {
            const float *windowed = samples + frame * kHop;
            for (int i = 0; i < kFftSize; ++i) {
                re[i] = windowed[i] * t.window[i];
                im[i] = 0.0f;
            }
            detail::fft(re, im, false);
            const std::size_t offset =
                (static_cast<std::size_t>(ch) * kFramesPerChunk + frame) * kBins;
            for (int bin = 0; bin < kBins; ++bin) {
                real[offset + bin] = re[bin];
                imag[offset + bin] = im[bin];
                magnitude[offset + bin] =
                    std::sqrt(re[bin] * re[bin] + im[bin] * im[bin]);
            }
        }
    }
}

/**
 * 双轨估计幅度 -> Wiener 掩码 -> ISTFT 重叠相加，输出推进的 524288 样本/声道。
 * carry/normCarry 是上一块窗尾的 OLA 累加与窗平方和（planar [2][3072] /
 * [3072]），入参承接、出参更新；首块传全零。输出已限幅。
 */
inline void istftPair(const float *real, const float *imag,
                      const float *estimateVocals,
                      const float *estimateAccompaniment, float *carryVocals,
                      float *carryAccompaniment, float *normCarry,
                      float *outVocals, float *outAccompaniment) {
    const detail::Tables &t = detail::tables();
    thread_local float re[kFftSize];
    thread_local float im[kFftSize];
    // OLA 累加：[轨][声道][kChunkSamples]，norm 两轨两声道共用一份
    std::vector<float> ola(static_cast<std::size_t>(2) * kChannels * kChunkSamples, 0.0f);
    std::vector<float> norm(kChunkSamples, 0.0f);
    float *carries[2] = {carryVocals, carryAccompaniment};
    for (int stem = 0; stem < 2; ++stem) {
        for (int ch = 0; ch < kChannels; ++ch) {
            float *dst = &ola[(static_cast<std::size_t>(stem) * kChannels + ch) * kChunkSamples];
            const float *src = carries[stem] + static_cast<std::size_t>(ch) * kCarrySamples;
            std::copy(src, src + kCarrySamples, dst);
        }
    }
    std::copy(normCarry, normCarry + kCarrySamples, norm.begin());
    for (int frame = 0; frame < kFramesPerChunk; ++frame) {
        float *normDst = &norm[frame * kHop];
        for (int i = 0; i < kFftSize; ++i) {
            normDst[i] += t.window[i] * t.window[i];
        }
    }

    const float *estimates[2] = {estimateVocals, estimateAccompaniment};
    for (int stem = 0; stem < 2; ++stem) {
        for (int ch = 0; ch < kChannels; ++ch) {
            float *dst = &ola[(static_cast<std::size_t>(stem) * kChannels + ch) * kChunkSamples];
            for (int frame = 0; frame < kFramesPerChunk; ++frame) {
                const std::size_t offset =
                    (static_cast<std::size_t>(ch) * kFramesPerChunk + frame) * kBins;
                std::fill(re, re + kFftSize, 0.0f);
                std::fill(im, im + kFftSize, 0.0f);
                for (int bin = 0; bin < kBins; ++bin) {
                    const float mask = detail::wienerMask(
                        estimates[stem][offset + bin],
                        estimates[1 - stem][offset + bin]);
                    re[bin] = mask * real[offset + bin];
                    im[bin] = mask * imag[offset + bin];
                }
                // 1024..2048 bin 保持零（Spleeter 口径）；镜像共轭补齐实信号谱
                for (int bin = 1; bin < kBins; ++bin) {
                    re[kFftSize - bin] = re[bin];
                    im[kFftSize - bin] = -im[bin];
                }
                detail::fft(re, im, true);
                float *olaDst = dst + frame * kHop;
                for (int i = 0; i < kFftSize; ++i) {
                    olaDst[i] += re[i] * t.window[i];
                }
            }
        }
    }

    float *outs[2] = {outVocals, outAccompaniment};
    for (int stem = 0; stem < 2; ++stem) {
        for (int ch = 0; ch < kChannels; ++ch) {
            const float *src =
                &ola[(static_cast<std::size_t>(stem) * kChannels + ch) * kChunkSamples];
            float *dst = outs[stem] + static_cast<std::size_t>(ch) * kChunkAdvance;
            for (int i = 0; i < kChunkAdvance; ++i) {
                // 窗平方和过小处（块首数十样本）不做除法放大，宁可淡出
                dst[i] = detail::limitSample(
                    norm[i] > 1e-4f ? src[i] / norm[i] : 0.0f);
            }
            float *carryDst = carries[stem] + static_cast<std::size_t>(ch) * kCarrySamples;
            std::copy(src + kChunkAdvance, src + kChunkSamples, carryDst);
        }
    }
    std::copy(norm.begin() + kChunkAdvance, norm.end(), normCarry);
}

}  // namespace yieyu::stem
