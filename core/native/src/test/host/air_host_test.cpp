// 空气感激励器内核主机数值验证（真实信号实测频谱/限幅，不依赖 Android/JNI）。
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <vector>

#include "air.h"
#include "air_abi.h"

namespace {

constexpr int kSampleRate = 44100;
int g_failures = 0;

void check(bool ok, const char *name, const char *detail) {
    std::printf("%s  %-28s %s\n", ok ? "ok  " : "FAIL", name, detail);
    if (!ok) ++g_failures;
}

std::vector<int16_t> run(yieyu::air::AirCore &core,
                         const std::vector<int16_t> &pcm, int channels) {
    std::vector<int16_t> out = pcm;
    const int frames = (int) (pcm.size() / (size_t) channels);
    const int block = 1024;
    for (int pos = 0; pos < frames; pos += block) {
        const int n = std::min(block, frames - pos);
        core.process_i16(pcm.data() + (size_t) pos * channels,
                         out.data() + (size_t) pos * channels, n * channels);
    }
    return out;
}

std::vector<int16_t> sine(float freq, float amp, float seconds, int channels) {
    const int frames = (int) (kSampleRate * seconds);
    std::vector<int16_t> pcm((size_t) frames * channels);
    for (int i = 0; i < frames; ++i) {
        const float v = amp * std::sin(2.0f * 3.14159265f * freq *
                                       (float) i / kSampleRate);
        const int16_t s = (int16_t) std::lrint(v * 32767.0f);
        for (int ch = 0; ch < channels; ++ch) pcm[(size_t) i * channels + ch] = s;
    }
    return pcm;
}

/** 带限音乐式信号：三基频谐波栈只到 15kHz（模拟 128k MP3 截止），峰值归一 0.7。 */
std::vector<int16_t> bandLimitedMusic(float seconds) {
    const int frames = (int) (kSampleRate * seconds);
    std::vector<float> mix((size_t) frames, 0.0f);
    const float roots[] = {196.0f, 261.63f, 392.0f};
    uint32_t seed = 20261214u;  // 确定性伪随机相位，波峰因数接近真实音乐
    auto nextPhase = [&seed]() {
        seed = seed * 1664525u + 1013904223u;
        return (float) (seed >> 8) / 16777216.0f * 6.2831853f;
    };
    for (float root : roots) {
        for (int n = 1; root * (float) n <= 15000.0f; ++n) {
            const float amp = 0.55f / std::pow((float) n, 0.7f);
            const float phase = nextPhase();
            for (int i = 0; i < frames; ++i) {
                mix[(size_t) i] += amp * std::sin(2.0f * 3.14159265f *
                                                  root * (float) n *
                                                  (float) i / kSampleRate +
                                                  phase);
            }
        }
    }
    float peak = 0.0f;
    for (float v : mix) peak = std::max(peak, std::fabs(v));
    std::vector<int16_t> pcm((size_t) frames * 2);
    for (int i = 0; i < frames; ++i) {
        const int16_t s = (int16_t) std::lrint(mix[(size_t) i] / peak * 0.85f *
                                               32767.0f);
        pcm[(size_t) i * 2] = s;
        pcm[(size_t) i * 2 + 1] = s;
    }
    return pcm;
}

/** 尾段左声道 [lo,hi]Hz 能量（dBFS，Goertzel 逐 100Hz 扫）。 */
float bandEnergyDb(const std::vector<int16_t> &pcm, float lo, float hi) {
    const int frames = (int) (pcm.size() / 2);
    const int start = frames - kSampleRate / 2;  // 尾 0.5s 稳态
    const int count = frames - start;
    double energy = 0.0;
    for (float f = lo; f <= hi; f += 100.0f) {
        const double w = 2.0 * 3.14159265358979 * (double) f / kSampleRate;
        const double coeff = 2.0 * std::cos(w);
        double s0 = 0.0, s1 = 0.0, s2 = 0.0;
        for (int i = start; i < frames; ++i) {
            s0 = (double) pcm[(size_t) i * 2] / 32768.0 + coeff * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        energy += (s1 * s1 + s2 * s2 - coeff * s1 * s2) /
                  ((double) count * (double) count / 4.0);
    }
    return (float) (10.0 * std::log10(energy + 1e-15));
}

float tailWetRms(const std::vector<int16_t> &in,
                 const std::vector<int16_t> &out) {
    const size_t start = in.size() - (size_t) kSampleRate;  // 尾 0.5s 立体声
    double sum = 0.0;
    for (size_t i = start; i < in.size(); ++i) {
        const double d = ((double) out[i] - (double) in[i]) / 32768.0;
        sum += d * d;
    }
    return (float) std::sqrt(sum / (double) (in.size() - start));
}

int peakOf(const std::vector<int16_t> &pcm) {
    int peak = 0;
    for (int16_t s : pcm) peak = std::max(peak, std::abs((int) s));
    return peak;
}

std::unique_ptr<yieyu::air::AirCore> makeCore(bool enabled, float amount,
                                              int channels = 2) {
    auto core = std::make_unique<yieyu::air::AirCore>();
    core->configure(kSampleRate, channels);
    core->setParams(enabled, amount);
    return core;
}

}  // namespace

int main() {
    char detail[160];

    // 默认关：逐字节直通
    {
        auto core = makeCore(false, 1.0f);
        const auto in = bandLimitedMusic(0.5f);
        const auto out = run(*core, in, 2);
        check(out == in, "disabled_identity", "off = byte identical");
    }
    // 静音进静音出（开满）
    {
        auto core = makeCore(true, 1.0f);
        const std::vector<int16_t> in((size_t) kSampleRate * 2, 0);
        const auto out = run(*core, in, 2);
        check(peakOf(out) == 0, "silence_stays_silent", "peak 0");
    }
    // 带限信号：16.5-20kHz 原本近乎没有，开后实测补出
    {
        const auto in = bandLimitedMusic(1.5f);
        auto core = makeCore(true, 0.5f);
        const auto out = run(*core, in, 2);
        const float before = bandEnergyDb(in, 16500.0f, 20000.0f);
        const float after = bandEnergyDb(out, 16500.0f, 20000.0f);
        const float sourceHf = bandEnergyDb(in, 5000.0f, 10000.0f);
        std::snprintf(detail, sizeof(detail),
                      "16.5-20kHz %.1f -> %.1f dBFS (source 5-10k %.1f)",
                      before, after, sourceHf);
        // 绝对电平随信号波峰因数漂移， 有意义的口径是相对源高频带：
        // 补出的顶层须在源高频 25dB 内，且比原本高 15dB 以上
        check(after > before + 15.0f && after > sourceHf - 25.0f,
              "top_octave_filled", detail);
        const float lowBefore = bandEnergyDb(in, 100.0f, 1000.0f);
        const float lowAfter = bandEnergyDb(out, 100.0f, 1000.0f);
        std::snprintf(detail, sizeof(detail), "100-1kHz %.2f -> %.2f dBFS",
                      lowBefore, lowAfter);
        check(std::fabs(lowAfter - lowBefore) < 0.5f, "lows_untouched",
              detail);
    }
    // 限幅：满幅高频开满，峰值封在 0.98 内且信号还在
    {
        const auto in = sine(6000.0f, 0.99f, 1.0f, 2);
        auto core = makeCore(true, 1.0f);
        const auto out = run(*core, in, 2);
        std::snprintf(detail, sizeof(detail), "peak %d (cap %d)",
                      peakOf(out), (int) (0.98f * 32768));
        check(peakOf(out) <= (int) (0.98f * 32768) + 1 &&
                  peakOf(out) > (int) (0.85f * 32768),
              "soft_limit_caps_peak", detail);
    }
    // 动态高频保护：高频已很响时，单位输入补的湿声明显更少
    {
        const auto quiet = sine(6000.0f, 0.05f, 1.0f, 2);
        const auto hot = sine(6000.0f, 0.8f, 1.0f, 2);
        auto coreQ = makeCore(true, 1.0f);
        auto coreH = makeCore(true, 1.0f);
        const float wetQ = tailWetRms(quiet, run(*coreQ, quiet, 2)) / 0.05f;
        const float wetH = tailWetRms(hot, run(*coreH, hot, 2)) / 0.8f;
        std::snprintf(detail, sizeof(detail),
                      "wet/input quiet %.3f hot %.3f", wetQ, wetH);
        check(wetQ > wetH * 1.8f, "dynamic_hf_protection", detail);
    }
    // 强度单调：湿声随 amount 涨
    {
        const auto in = bandLimitedMusic(1.0f);
        float prev = -1.0f;
        bool mono = true;
        for (float amount : {0.25f, 0.5f, 1.0f}) {
            auto core = makeCore(true, amount);
            const float wet = tailWetRms(in, run(*core, in, 2));
            mono = mono && wet > prev;
            prev = wet;
        }
        std::snprintf(detail, sizeof(detail), "wet rms max %.4f", prev);
        check(mono && prev > 0.001f, "amount_monotonic", detail);
    }
    // 低频不喂激励器：100Hz 满幅湿声可忽略
    {
        const auto in = sine(100.0f, 0.8f, 1.0f, 2);
        auto core = makeCore(true, 1.0f);
        const float wet = tailWetRms(in, run(*core, in, 2));
        std::snprintf(detail, sizeof(detail), "wet rms %.5f", wet);
        check(wet < 0.004f, "sidechain_rejects_lows", detail);
    }
    // 关掉淡出后逐字节直通（不硬切）
    {
        const auto in = bandLimitedMusic(1.0f);
        auto core = makeCore(true, 1.0f);
        run(*core, in, 2);
        core->setParams(false, 1.0f);
        run(*core, in, 2);  // 1s 足够淡完
        const auto out = run(*core, in, 2);
        check(out == in, "fade_out_to_identity", "off settles identical");
    }
    // 参数校验：NaN 拒绝保旧值，越界钳制
    {
        auto core = makeCore(true, 0.5f);
        const bool rejected = !core->setParams(true, NAN);
        const bool clamped = core->setParams(true, 5.0f) && core->amount() == 1.0f;
        check(rejected && clamped, "param_validation", "NaN rejected, clamp");
    }
    // 单声道 + 就地处理 + C ABI 冒烟
    {
        const auto in = sine(6000.0f, 0.3f, 0.5f, 1);
        auto core = makeCore(true, 0.5f, 1);
        std::vector<int16_t> buf = in;
        const int done = core->process_i16(buf.data(), buf.data(),
                                          (int) buf.size());
        check(done == (int) buf.size() && buf != in, "mono_in_place",
              "frames done, wet present");
        yieyu_air *abi = yieyu_air_create(kSampleRate, 2);
        const bool ok = abi != nullptr &&
                        yieyu_air_set_params(abi, 1, 0.5f) == 1 &&
                        yieyu_air_enabled(abi) == 1;
        yieyu_air_destroy(abi);
        check(ok, "c_abi_smoke", "create/set/enabled");
    }

    std::printf(g_failures == 0 ? "ALL PASS\n" : "%d FAILURES\n", g_failures);
    return g_failures == 0 ? 0 : 1;
}
