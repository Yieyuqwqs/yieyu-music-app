#include "audio_engine.h"

#include <algorithm>
#include <cmath>
#include <vector>

namespace {

constexpr float kPi = 3.14159265358979323846f;

/**
 * 实时安全的复用缓冲。
 *
 * 旧实现每次调用都 new 两个 std::vector（1024 点 = 8KB），
 * 而这条路径每秒被音频线程调用约 20~40 次；malloc 在音频线程上可能造成爆音/抖动。
 * 改成 thread_local + 按需扩容后，稳态下**零分配**。
 */
thread_local std::vector<float> g_re;
thread_local std::vector<float> g_im;

/* FFT 上限 8192：首次使用时一次性预分配到上限，之后 resize 只改 size 不分配，
 * 音频/UI 线程稳态零分配；分配失败返回 false，绝不让 bad_alloc 穿透 extern "C"。 */
constexpr int kMaxFftSize = 8192;

bool ensureCapacity(int n) {
    try {
        if (g_re.capacity() < static_cast<size_t>(kMaxFftSize)) {
            g_re.reserve(static_cast<size_t>(kMaxFftSize));
            g_im.reserve(static_cast<size_t>(kMaxFftSize));
        }
        g_re.resize(static_cast<size_t>(n));
        g_im.resize(static_cast<size_t>(n));
        return true;
    } catch (...) {
        return false;
    }
}

/** 迭代式 radix-2 FFT，就地运算（要求 n 是 2 的幂） */
void fft(std::vector<float> &re, std::vector<float> &im) {
    const int n = static_cast<int>(re.size());

    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) {
            j ^= bit;
        }
        j ^= bit;
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }

    for (int len = 2; len <= n; len <<= 1) {
        const float angle = -2.0f * kPi / static_cast<float>(len);
        for (int i = 0; i < n; i += len) {
            for (int k = 0; k < len / 2; ++k) {
                const float a = angle * static_cast<float>(k);
                const float wr = std::cos(a);
                const float wi = std::sin(a);
                const int u = i + k;
                const int v = i + k + len / 2;
                const float tr = re[v] * wr - im[v] * wi;
                const float ti = re[v] * wi + im[v] * wr;
                re[v] = re[u] - tr;
                im[v] = im[u] - ti;
                re[u] += tr;
                im[u] += ti;
            }
        }
    }
}

/** 把任意 fft_size 收成 [64, 8192] 内的 2 的幂（radix-2 的硬要求，旧实现没校验） */
int normalizeFftSize(int requested) {
    int n = std::max(64, std::min(kMaxFftSize, requested));
    int power = 64;
    while (power * 2 <= n) {
        power *= 2;
    }
    return power;
}

inline float clamp01(float v) { return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v); }

}  // namespace

int yieyu_spectrum_pcm16(const int16_t *pcm, int sample_count, int channels,
                         int fft_size, float *out_bins, int bin_count) {
    if (pcm == nullptr || out_bins == nullptr || sample_count <= 0 || bin_count <= 0) {
        return 0;
    }
    /* 声道数封顶 8：channels 极大时 frames/base 计算与 acc 累加都会溢出 */
    if (channels < 1 || channels > 8) return 0;
    /* 先把整个输出清零：bin_count > half 时尾部 bin 以前残留上一帧的旧值 */
    for (int b = 0; b < bin_count; ++b) out_bins[b] = 0.0f;
    const int n = normalizeFftSize(fft_size);

    const int frames = sample_count / channels;
    if (frames <= 0) {
        return 0;
    }

    if (!ensureCapacity(n)) return 0;
    std::fill(g_re.begin(), g_re.end(), 0.0f);
    std::fill(g_im.begin(), g_im.end(), 0.0f);

    // 取最新的一批帧，混单声道 + Hann 窗
    const int used = std::min(frames, n);
    const int start_frame = frames - used;
    for (int i = 0; i < used; ++i) {
        const int base = (start_frame + i) * channels;
        int acc = 0;
        for (int c = 0; c < channels; ++c) {
            acc += pcm[base + c];
        }
        const float sample = static_cast<float>(acc) / (32768.0f * static_cast<float>(channels));
        const float window = 0.5f - 0.5f * std::cos(2.0f * kPi * static_cast<float>(i) /
                                                     static_cast<float>(n > 1 ? n - 1 : 1));
        g_re[i] = sample * window;
    }

    fft(g_re, g_im);

    const int half = n / 2;
    const int group = std::max(1, half / bin_count);
    const float norm = 2.0f / static_cast<float>(n);

    int written = 0;
    for (int b = 0; b < bin_count; ++b) {
        const int lo = b * group;
        if (lo >= half) {
            break;
        }
        const int hi = std::min(half, lo + group);
        float peak = 0.0f;
        for (int k = lo; k < hi; ++k) {
            const float mag = std::sqrt(g_re[k] * g_re[k] + g_im[k] * g_im[k]) * norm;
            if (mag > peak) {
                peak = mag;
            }
        }
        // -60dB .. 0dB 映射到 0..1，UI 直接画柱子
        const float db = 20.0f * std::log10(peak + 1e-6f);
        out_bins[b] = clamp01((db + 60.0f) / 60.0f);
        written = b + 1;
    }
    return written;
}

extern "C" const char *yieyu_engine_version(void) {
    return "yieyu-audio-engine/1.2 (C11 + C++17 JNI, fft=radix2, window=hann, rt=noalloc)";
}
