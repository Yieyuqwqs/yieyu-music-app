#include "audio_engine.h"

#include <algorithm>
#include <cmath>
#include <vector>

namespace {

constexpr float kPi = 3.14159265358979323846f;

/** 迭代式 radix-2 FFT，就地运算 */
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

inline float clamp01(float v) { return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v); }

}  // namespace

int yieyu_spectrum_pcm16(const int16_t *pcm, int sample_count, int channels,
                         int fft_size, float *out_bins, int bin_count) {
    if (pcm == nullptr || out_bins == nullptr || sample_count <= 0 || channels <= 0 || bin_count <= 0) {
        return 0;
    }
    if (fft_size < 64) fft_size = 64;
    if (fft_size > 8192) fft_size = 8192;

    const int frames = sample_count / channels;
    if (frames <= 0) {
        return 0;
    }

    std::vector<float> re(static_cast<size_t>(fft_size), 0.0f);
    std::vector<float> im(static_cast<size_t>(fft_size), 0.0f);

    // 取最新的一批帧，混单声道 + Hann 窗
    const int used = std::min(frames, fft_size);
    const int start_frame = frames - used;
    for (int i = 0; i < used; ++i) {
        const int base = (start_frame + i) * channels;
        int acc = 0;
        for (int c = 0; c < channels; ++c) {
            acc += pcm[base + c];
        }
        const float sample = static_cast<float>(acc) / (32768.0f * static_cast<float>(channels));
        const float window = 0.5f - 0.5f * std::cos(2.0f * kPi * static_cast<float>(i) /
                                                     static_cast<float>(std::max(1, fft_size - 1)));
        re[i] = sample * window;
    }

    fft(re, im);

    const int half = fft_size / 2;
    const int group = std::max(1, half / bin_count);
    const float norm = 2.0f / static_cast<float>(fft_size);

    int written = 0;
    for (int b = 0; b < bin_count; ++b) {
        const int lo = b * group;
        if (lo >= half) {
            break;
        }
        const int hi = std::min(half, lo + group);
        float peak = 0.0f;
        for (int k = lo; k < hi; ++k) {
            const float mag = std::sqrt(re[k] * re[k] + im[k] * im[k]) * norm;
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
    return "yieyu-audio-engine/1.0 (C11 + C++17 JNI, fft=radix2, window=hann)";
}
