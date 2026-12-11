// 动态范围扩展器内核主机数值验证（合成信号，不依赖 Android/JNI）。
//
// 跑法（仓库根目录）：
//   g++ -std=c++17 -O2 -I core/native/src/main/cpp/dsp
//       core/native/src/test/host/expander_host_test.cpp
//       core/native/src/main/cpp/dsp/expander_abi.cpp -o /tmp/expander_test
//   /tmp/expander_test
// 全部断言过返回 0 并打印 PASS；任一不过打印 FAIL 明细并返回 1。
//
// 验证口径：
//   - 向下扩展：阈值下稳态信号按比率被压低（输出 dB = 阈值 +
//     (输入-阈值)×ratio），阈值上逐样本不变；
//   - 向上扩展：阈值上按比率抬高（封顶 +12dB + 软限幅不削波），
//     阈值下逐样本不变；
//   - 关闭逐字节直通；ratio=1 逐样本不变；静音不爆（输出恒 0）；
//   - 参数非法整组拒绝；增益曲线软拐点连续、封顶正确。
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

#include "expander.h"
#include "expander_abi.h"

namespace {

constexpr int kSampleRate = 44100;
int g_failures = 0;

void check(bool ok, const char *name, const char *detail) {
    std::printf("%s  %-30s %s\n", ok ? "ok  " : "FAIL", name, detail);
    if (!ok) ++g_failures;
}

float dbToAmp(float db) { return std::pow(10.0f, db / 20.0f); }
float ampToDb(float amp) { return 20.0f * std::log10(amp + 1e-12f); }

/** 生成 seconds 秒立体声正弦（峰值电平 peak_db），分块喂内核，返回输出 */
std::vector<int16_t> runSine(yieyu::expander::ExpanderCore &core,
                             float peak_db, float seconds, float freq_hz) {
    const int frames = (int) (kSampleRate * seconds);
    std::vector<int16_t> pcm((size_t) frames * 2);
    const float amp = dbToAmp(peak_db);
    for (int i = 0; i < frames; ++i) {
        const float v = amp * std::sin(2.0f * 3.14159265f * freq_hz *
                                       (float) i / kSampleRate);
        const int16_t s = (int16_t) std::lrint(v * 32767.0f);
        pcm[(size_t) i * 2] = s;
        pcm[(size_t) i * 2 + 1] = s;
    }
    std::vector<int16_t> out = pcm;
    const int block = 1024;
    for (int pos = 0; pos < frames; pos += block) {
        const int n = std::min(block, frames - pos);
        core.process_i16(pcm.data() + (size_t) pos * 2,
                         out.data() + (size_t) pos * 2, n * 2);
    }
    return out;
}

/** 尾部稳态段的峰值电平 dBFS（跳过包络建立期） */
float tailPeakDb(const std::vector<int16_t> &pcm, float tail_seconds) {
    const int frames = (int) (pcm.size() / 2);
    const int start = frames - (int) (kSampleRate * tail_seconds);
    int peak = 0;
    for (int i = start; i < frames; ++i) {
        const int v = std::abs((int) pcm[(size_t) i * 2]);
        if (v > peak) peak = v;
    }
    return ampToDb((float) peak / 32768.0f);
}

void initCore(yieyu::expander::ExpanderCore &core, int mode,
              float threshold_db, float ratio) {
    core.configure(kSampleRate, 2);
    yieyu::expander::Params params;
    params.mode = mode;
    params.threshold_db = threshold_db;
    params.ratio = ratio;
    params.attack_ms = 1.0f;
    params.release_ms = 50.0f;
    core.setParams(params);
    core.setEnabled(true);
}

}  // namespace

int main() {
    char detail[160];
    using yieyu::expander::ExpanderCore;
    using yieyu::expander::kModeDownward;
    using yieyu::expander::kModeUpward;

    // ---- 增益曲线纯函数 ----
    {
        // 向下：阈值 -24、ratio 2，电平 -34（低 10dB）→ 衰减 10dB
        const float g = ExpanderCore::gainDbForLevel(-34.0f, kModeDownward,
                                                     -24.0f, 2.0f);
        std::snprintf(detail, sizeof(detail), "gain=%.2f dB (expect -10)", g);
        check(std::fabs(g + 10.0f) < 0.01f, "curve downward below", detail);
        // 向下阈值上 10dB → 0
        const float g2 = ExpanderCore::gainDbForLevel(-14.0f, kModeDownward,
                                                      -24.0f, 2.0f);
        check(g2 == 0.0f, "curve downward above", "gain=0");
        // 向上：阈值 -24、ratio 2，电平 -14（高 10dB）→ +10dB
        const float g3 = ExpanderCore::gainDbForLevel(-14.0f, kModeUpward,
                                                      -24.0f, 2.0f);
        std::snprintf(detail, sizeof(detail), "gain=%.2f dB (expect +10)", g3);
        check(std::fabs(g3 - 10.0f) < 0.01f, "curve upward above", detail);
        // 向上阈值下 → 0；封顶：向下 -30、向上 +12；ratio=1 → 0
        check(ExpanderCore::gainDbForLevel(-40.0f, kModeUpward, -24.0f,
                                           2.0f) == 0.0f,
              "curve upward below", "gain=0");
        check(ExpanderCore::gainDbForLevel(-90.0f, kModeDownward, -24.0f,
                                           4.0f) == -30.0f,
              "curve downward cap", "gain=-30");
        check(ExpanderCore::gainDbForLevel(0.0f, kModeUpward, -24.0f,
                                           4.0f) == 12.0f,
              "curve upward cap", "gain=+12");
        check(ExpanderCore::gainDbForLevel(-34.0f, kModeDownward, -24.0f,
                                           1.0f) == 0.0f,
              "curve ratio=1", "gain=0");
        // 软拐点连续：阈值处增益在 0 与全额之间且单调
        const float at = ExpanderCore::gainDbForLevel(-24.0f, kModeDownward,
                                                      -24.0f, 2.0f);
        std::snprintf(detail, sizeof(detail), "gain at threshold=%.2f dB", at);
        check(at < 0.0f && at > -3.0f, "curve soft knee", detail);
    }

    // ---- 向下扩展稳态：-34dB 输入（阈值 -24、ratio 2）→ 约 -44dB ----
    {
        ExpanderCore core; initCore(core, kModeDownward, -24.0f, 2.0f);
        const auto out = runSine(core, -34.0f, 1.5f, 1000.0f);
        const float peak = tailPeakDb(out, 0.3f);
        std::snprintf(detail, sizeof(detail),
                      "tail peak=%.2f dBFS (expect ~-44)", peak);
        check(std::fabs(peak + 44.0f) < 1.5f, "downward steady state",
              detail);
    }

    // ---- 向下扩展阈值上逐样本不变：-10dB 输入 ----
    {
        ExpanderCore core; initCore(core, kModeDownward, -24.0f, 2.0f);
        const int frames = kSampleRate;  // 1 秒
        std::vector<int16_t> pcm((size_t) frames * 2);
        const float amp = dbToAmp(-10.0f);
        for (int i = 0; i < frames; ++i) {
            const float v = amp * std::sin(2.0f * 3.14159265f * 1000.0f *
                                           (float) i / kSampleRate);
            const int16_t s = (int16_t) std::lrint(v * 32767.0f);
            pcm[(size_t) i * 2] = s;
            pcm[(size_t) i * 2 + 1] = s;
        }
        std::vector<int16_t> out = pcm;
        core.process_i16(pcm.data(), out.data(), frames * 2);
        // 包络建立后（尾部 0.5 秒）必须逐样本一致
        const size_t tail_start = (size_t) (frames / 2) * 2;
        const bool same =
            std::memcmp(pcm.data() + tail_start, out.data() + tail_start,
                        (pcm.size() - tail_start) * sizeof(int16_t)) == 0;
        check(same, "downward above untouched", "tail byte-identical");
    }

    // ---- 向上扩展稳态：-20dB 输入（阈值 -30、ratio 1.5）→ 约 -15dB ----
    {
        ExpanderCore core; initCore(core, kModeUpward, -30.0f, 1.5f);
        const auto out = runSine(core, -20.0f, 1.5f, 1000.0f);
        const float peak = tailPeakDb(out, 0.3f);
        std::snprintf(detail, sizeof(detail),
                      "tail peak=%.2f dBFS (expect ~-15)", peak);
        check(std::fabs(peak + 15.0f) < 1.5f, "upward steady state", detail);
    }

    // ---- 向上扩展不削波：-3dB 输入、阈值 -24、ratio 4（增益封顶+限幅）----
    {
        ExpanderCore core; initCore(core, kModeUpward, -24.0f, 4.0f);
        const auto out = runSine(core, -3.0f, 1.0f, 1000.0f);
        int peak = 0;
        for (int16_t s : out) peak = std::max(peak, std::abs((int) s));
        std::snprintf(detail, sizeof(detail), "peak=%d (limit 32112)", peak);
        check(peak <= 32112 && peak > 29000, "upward soft limit", detail);
    }

    // ---- 关闭逐字节直通 + 静音不爆 + ratio=1 不变 ----
    {
        ExpanderCore core;
        core.configure(kSampleRate, 2);
        std::vector<int16_t> pcm(4096);
        for (size_t i = 0; i < pcm.size(); ++i) {
            pcm[i] = (int16_t) ((i * 2654435761u) >> 16);
        }
        std::vector<int16_t> out(pcm.size(), 0);
        core.process_i16(pcm.data(), out.data(), (int) pcm.size());
        check(pcm == out, "disabled passthrough", "byte-identical");

        ExpanderCore silent; initCore(silent, kModeDownward, -24.0f, 4.0f);
        std::vector<int16_t> zeros(88200, 0);
        std::vector<int16_t> zout(zeros.size(), 12345);
        silent.process_i16(zeros.data(), zout.data(), (int) zeros.size());
        bool all_zero = true;
        for (int16_t s : zout) all_zero = all_zero && s == 0;
        check(all_zero, "silence stays silence", "output all zero");

        ExpanderCore flat; initCore(flat, kModeDownward, -24.0f, 1.0f);
        std::vector<int16_t> fout(pcm.size(), 0);
        flat.process_i16(pcm.data(), fout.data(), (int) pcm.size());
        check(pcm == fout, "ratio=1 passthrough", "byte-identical");
    }

    // ---- C ABI：非法参数整组拒绝、合法接受 ----
    {
        yieyu_expander *e = yieyu_expander_create(kSampleRate, 2);
        check(e != nullptr, "abi create", e ? "ok" : "null");
        const int bad = yieyu_expander_set_params(
            e, 7, -24.0f, 2.0f, 5.0f, 150.0f);
        const int nan = yieyu_expander_set_params(
            e, 0, NAN, 2.0f, 5.0f, 150.0f);
        const int good = yieyu_expander_set_params(
            e, 1, -30.0f, 1.5f, 5.0f, 150.0f);
        std::snprintf(detail, sizeof(detail), "bad=%d nan=%d good=%d", bad,
                      nan, good);
        check(bad == 0 && nan == 0 && good == 1, "abi param validation",
              detail);
        yieyu_expander_destroy(e);
        check(yieyu_expander_create(100, 2) == nullptr, "abi bad rate",
              "null");
    }

    std::printf(g_failures == 0 ? "PASS\n" : "FAIL (%d)\n", g_failures);
    return g_failures == 0 ? 0 : 1;
}
