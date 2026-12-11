// BPM + 调性内核主机数值验证（合成信号，不依赖 Android/JNI）。
//
// 跑法（仓库根目录）：
//   g++ -std=c++17 -O2 -I core/native/src/main/cpp/dsp
//       core/native/src/test/host/tempo_key_host_test.cpp -o /tmp/tempo_key_test
//   /tmp/tempo_key_test
// 全部断言过返回 0 并打印 PASS；任一不过打印 FAIL 明细并返回 1。
//
// 合成信号：
//   - 节拍：底鼓式衰减正弦脉冲（120Hz 衰减）+ 弱拍，验 90/120/150 BPM；
//   - 调性：C 大调和弦进行（C-F-G-C，带泛音）与 A 小调进行（Am-F-G-Am）；
//   - 未知：静音、持续长音、时长不足都必须报未知，不许编数。
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <vector>

#include "tempo_key.h"

namespace {

constexpr int kSampleRate = 44100;
int g_failures = 0;

void check(bool ok, const char *name, const char *detail) {
    std::printf("%s  %-28s %s\n", ok ? "ok  " : "FAIL", name, detail);
    if (!ok) ++g_failures;
}

void feed(yieyu::TempoKeyCore &core, const std::vector<float> &mono) {
    // 分块喂（模拟播放器块大小），立体声复制
    const int block = 4096;
    std::vector<int16_t> pcm(static_cast<size_t>(block) * 2);
    for (size_t pos = 0; pos < mono.size(); pos += block) {
        const size_t n = std::min<size_t>(block, mono.size() - pos);
        for (size_t i = 0; i < n; ++i) {
            const float v = std::clamp(mono[pos + i], -1.0f, 1.0f);
            pcm[i * 2] = pcm[i * 2 + 1] =
                    static_cast<int16_t>(v * 30000.0f);
        }
        core.feed_i16(pcm.data(), static_cast<int>(n), 2);
    }
}

/** 底鼓脉冲串：每拍一个 120Hz 衰减正弦，弱拍（半拍）幅度 0.35。 */
std::vector<float> beat_signal(double bpm, double seconds) {
    std::vector<float> out(static_cast<size_t>(seconds * kSampleRate), 0.0f);
    const double beat = 60.0 / bpm;
    for (double t = 0.0; t < seconds; t += beat / 2.0) {
        const bool strong = std::fmod(t / beat, 1.0) < 0.01;
        const double amp = strong ? 0.9 : 0.32;
        const size_t start = static_cast<size_t>(t * kSampleRate);
        const size_t len = static_cast<size_t>(0.18 * kSampleRate);
        for (size_t i = 0; i < len && start + i < out.size(); ++i) {
            const double tt = static_cast<double>(i) / kSampleRate;
            out[start + i] += static_cast<float>(
                    amp * std::sin(2.0 * M_PI * 120.0 * tt) *
                    std::exp(-tt * 22.0));
            // 一点高频 click 让通量更像真实鼓点
            out[start + i] += static_cast<float>(
                    amp * 0.4 * std::sin(2.0 * M_PI * 2500.0 * tt) *
                    std::exp(-tt * 160.0));
        }
    }
    return out;
}

double midi_hz(double midi) { return 440.0 * std::pow(2.0, (midi - 69.0) / 12.0); }

/** 和弦进行：每和弦 2s，三音 + 泛音（1/2/3 倍频衰减），淡入淡出防 click。 */
std::vector<float> progression(const std::vector<std::vector<int>> &chords,
                               int repeats) {
    const double chord_seconds = 2.0;
    const size_t total = static_cast<size_t>(
            chords.size() * repeats * chord_seconds * kSampleRate);
    std::vector<float> out(total, 0.0f);
    size_t cursor = 0;
    for (int r = 0; r < repeats; ++r) {
        for (const auto &chord : chords) {
            const size_t len = static_cast<size_t>(chord_seconds * kSampleRate);
            for (size_t i = 0; i < len && cursor + i < out.size(); ++i) {
                const double tt = static_cast<double>(i) / kSampleRate;
                const double env = std::min(1.0, tt / 0.05) *
                                   std::min(1.0, (chord_seconds - tt) / 0.05);
                double v = 0.0;
                for (int midi : chord) {
                    const double f = midi_hz(midi);
                    v += std::sin(2.0 * M_PI * f * tt);
                    v += 0.5 * std::sin(2.0 * M_PI * f * 2.0 * tt);
                    v += 0.25 * std::sin(2.0 * M_PI * f * 3.0 * tt);
                }
                out[cursor + i] = static_cast<float>(0.16 * env * v);
            }
            cursor += len;
        }
    }
    return out;
}

void test_bpm(double bpm) {
    yieyu::TempoKeyCore core;
    core.configure(kSampleRate, 2);
    feed(core, beat_signal(bpm, 30.0));
    const auto snap = core.snapshot();
    char detail[128];
    std::snprintf(detail, sizeof(detail),
                  "want %.0f got %.1f conf %.2f onsets %lld energy %.2f", bpm,
                  snap.bpm, snap.bpm_confidence,
                  static_cast<long long>(snap.onset_count), snap.energy);
    char name[64];
    std::snprintf(name, sizeof(name), "bpm %.0f", bpm);
    check(std::fabs(snap.bpm - bpm) <= 3.0 && snap.bpm_confidence > 0.3f, name,
          detail);
    check(snap.pulse_age_seconds >= 0.0f && snap.pulse_age_seconds < 1.0f &&
                  snap.pulse_strength > 0.0f,
          "pulse published", detail);
}

void test_key(const char *name, const std::vector<std::vector<int>> &chords,
              int want_pc, int want_minor) {
    yieyu::TempoKeyCore core;
    core.configure(kSampleRate, 2);
    feed(core, progression(chords, 4));  // 32s
    const auto snap = core.snapshot();
    char detail[128];
    std::snprintf(detail, sizeof(detail),
                  "want pc=%d minor=%d got pc=%d minor=%d conf %.2f", want_pc,
                  want_minor, snap.key_pc, snap.key_minor, snap.key_confidence);
    check(snap.key_pc == want_pc && snap.key_minor == want_minor &&
                  snap.key_confidence > 0.3f,
          name, detail);
}

}  // namespace

int main() {
    test_bpm(90.0);
    test_bpm(120.0);
    test_bpm(150.0);

    // C 大调：C(60,64,67) F(65,69,72) G(67,71,74) C
    test_key("key C major", {{60, 64, 67}, {65, 69, 72}, {67, 71, 74}, {60, 64, 67}},
             0, 0);
    // A 小调：Am(57,60,64) F(53,57,60) G(55,59,62) Am —— 主音 A=9
    test_key("key A minor", {{57, 60, 64}, {53, 57, 60}, {55, 59, 62}, {57, 60, 64}},
             9, 1);
    // G 大调：G(55,59,62) C(60,64,67) D(62,66,69) G —— 主音 G=7
    test_key("key G major", {{55, 59, 62}, {60, 64, 67}, {62, 66, 69}, {55, 59, 62}},
             7, 0);

    {
        // 静音：BPM/调性都必须未知
        yieyu::TempoKeyCore core;
        core.configure(kSampleRate, 2);
        feed(core, std::vector<float>(kSampleRate * 20, 0.0f));
        const auto snap = core.snapshot();
        char detail[96];
        std::snprintf(detail, sizeof(detail), "bpm %.1f key_pc %d energy %.3f",
                      snap.bpm, snap.key_pc, snap.energy);
        check(snap.bpm == 0.0f && snap.key_pc == -1, "silence unknown", detail);
    }
    {
        // 持续长音（无节拍）：BPM 未知（调性可以判，单音色度集中）
        yieyu::TempoKeyCore core;
        core.configure(kSampleRate, 2);
        std::vector<float> tone(kSampleRate * 20);
        for (size_t i = 0; i < tone.size(); ++i) {
            tone[i] = 0.5f * std::sin(2.0 * M_PI * 440.0 * i / kSampleRate);
        }
        feed(core, tone);
        const auto snap = core.snapshot();
        char detail[96];
        std::snprintf(detail, sizeof(detail), "bpm %.1f conf %.2f onsets %lld",
                      snap.bpm, snap.bpm_confidence,
                      static_cast<long long>(snap.onset_count));
        check(snap.bpm == 0.0f, "drone bpm unknown", detail);
    }
    {
        // 时长不足（5s 节拍）：BPM 未知，不许抢跑给数
        yieyu::TempoKeyCore core;
        core.configure(kSampleRate, 2);
        feed(core, beat_signal(120.0, 5.0));
        const auto snap = core.snapshot();
        char detail[96];
        std::snprintf(detail, sizeof(detail), "bpm %.1f analyzed %.1fs", snap.bpm,
                      snap.analyzed_seconds);
        check(snap.bpm == 0.0f, "short bpm unknown", detail);
    }
    {
        // reset 后立刻未知（不串上一首），关累积时 analyzed 冻结但脉冲活着
        yieyu::TempoKeyCore core;
        core.configure(kSampleRate, 2);
        feed(core, beat_signal(120.0, 20.0));
        core.reset();
        const auto after_reset = core.snapshot();
        check(after_reset.bpm == 0.0f && after_reset.key_pc == -1,
              "reset unknown", "");
        core.set_accumulation_enabled(false);
        feed(core, beat_signal(120.0, 5.0));
        const auto frozen = core.snapshot();
        char detail[96];
        std::snprintf(detail, sizeof(detail),
                      "analyzed %.1fs pulse_age %.2f onsets %lld",
                      frozen.analyzed_seconds, frozen.pulse_age_seconds,
                      static_cast<long long>(frozen.onset_count));
        check(frozen.analyzed_seconds < 0.1f && frozen.onset_count > 0 &&
                      frozen.pulse_age_seconds >= 0.0f,
              "accumulation off pulse on", detail);
    }

    {
        // 短时色度（和弦）：C 和弦 2s 后 C/E/G 三音级应占前三；
        // 换 Am 后 A 音级升起（短时衰减跟得上换和弦）；
        // 关累积（缓存命中）时短时色度仍更新；静音能量趋零。
        yieyu::TempoKeyCore core;
        core.configure(kSampleRate, 2);
        feed(core, progression({{60, 64, 67}}, 1));
        const auto c_chroma = core.chroma_snapshot();
        int top[3] = {-1, -1, -1};
        for (int pc = 0; pc < 12; ++pc) {
            for (int slot = 0; slot < 3; ++slot) {
                if (top[slot] < 0 ||
                    c_chroma.chroma[pc] > c_chroma.chroma[top[slot]]) {
                    for (int s = 2; s > slot; --s) top[s] = top[s - 1];
                    top[slot] = pc;
                    break;
                }
            }
        }
        char detail[160];
        std::snprintf(detail, sizeof(detail),
                      "top %d %d %d energy %.3f C %.3f E %.3f G %.3f A %.3f",
                      top[0], top[1], top[2], c_chroma.energy,
                      c_chroma.chroma[0], c_chroma.chroma[4],
                      c_chroma.chroma[7], c_chroma.chroma[9]);
        const bool c_top = (top[0] == 0 || top[0] == 4 || top[0] == 7) &&
                           (top[1] == 0 || top[1] == 4 || top[1] == 7) &&
                           (top[2] == 0 || top[2] == 4 || top[2] == 7);
        check(c_top && c_chroma.energy > 0.02f, "short chroma C chord",
              detail);

        core.set_accumulation_enabled(false);
        feed(core, progression({{57, 60, 64}}, 1));  // Am，关累积仍更新
        const auto am_chroma = core.chroma_snapshot();
        std::snprintf(detail, sizeof(detail),
                      "A %.3f (was %.3f) E %.3f energy %.3f",
                      am_chroma.chroma[9], c_chroma.chroma[9],
                      am_chroma.chroma[4], am_chroma.energy);
        check(am_chroma.chroma[9] > c_chroma.chroma[9] * 2.0f &&
                      am_chroma.chroma[9] > am_chroma.chroma[4] * 0.5f,
              "short chroma follows Am (accum off)", detail);

        feed(core, std::vector<float>(kSampleRate * 3, 0.0f));
        const auto silent = core.chroma_snapshot();
        std::snprintf(detail, sizeof(detail), "energy %.4f", silent.energy);
        check(silent.energy < am_chroma.energy * 0.05f,
              "short chroma silence decays", detail);
    }

    std::printf(g_failures == 0 ? "PASS\n" : "FAIL %d\n", g_failures);
    return g_failures == 0 ? 0 : 1;
}
