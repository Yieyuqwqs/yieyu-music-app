// NEON intrinsics 内核（卷积复数 MAC + 升频点积）主机验证。
//
// 跑法（仓库根目录）：
//   g++ -std=c++17 -O2 -I core/native/src/main/cpp
//       core/native/src/test/host/simd_kernels_host_test.cpp -o /tmp/simd_test
//   /tmp/simd_test
// 宿主机是 x86_64 时走标量兜底路径，验证数值与标量参考一致（容差内）；
// NEON 路径靠 clang 交叉语法检查 + 反汇编确认 fmla 指令（见提交说明），
// 真机加速比以真机为准，不拿宿主机数字冒充。
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <new>
#include <vector>

#include "dsp/convolver.h"
#include "dsp/eq31.h"
#include "dsp/hires.h"
#include "dsp/loudness.h"
#include "dsp/multiband.h"
#include "dsp/simd_kernels.h"
#include "dsp/vinyl.h"

// 稳态零分配钉子：全局 operator new 计数，热路径跑块前后比对。
// 只钉本测试二进制，不进产品代码。
namespace {
std::atomic<long long> g_allocs{0};
}  // namespace
void *operator new(std::size_t n) {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    void *p = std::malloc(n ? n : 1);
    if (p == nullptr) throw std::bad_alloc();
    return p;
}
void *operator new[](std::size_t n) { return operator new(n); }
void *operator new(std::size_t n, const std::nothrow_t &) noexcept {
    g_allocs.fetch_add(1, std::memory_order_relaxed);
    return std::malloc(n ? n : 1);
}
void *operator new[](std::size_t n, const std::nothrow_t &) noexcept {
    return operator new(n, std::nothrow);
}
// operator new 底层就是 malloc，free 配对正确；GCC 看不穿这一层会报
// -Wmismatched-new-delete，只在这四行局部关掉。
#if defined(__GNUC__) && !defined(__clang__)
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wmismatched-new-delete"
#endif
void operator delete(void *p) noexcept { std::free(p); }
void operator delete[](void *p) noexcept { std::free(p); }
void operator delete(void *p, std::size_t) noexcept { std::free(p); }
void operator delete[](void *p, std::size_t) noexcept { std::free(p); }
#if defined(__GNUC__) && !defined(__clang__)
#pragma GCC diagnostic pop
#endif

namespace {

int g_failures = 0;

void check(bool ok, const char *name) {
    std::printf("%s  %s\n", ok ? "ok  " : "FAIL", name);
    if (!ok) ++g_failures;
}

// 确定性伪随机（LCG），不用 rand() 的平台差异
struct Lcg {
    uint32_t state;
    explicit Lcg(uint32_t seed) : state(seed) {}
    float next() {
        state = state * 1664525u + 1013904223u;
        return (float) ((state >> 8) & 0xFFFF) / 32768.0f - 1.0f;
    }
};

bool near(float a, float b, float tol) { return std::fabs(a - b) <= tol; }

void test_complex_mac(int n, const char *name) {
    Lcg rng(12345u + (uint32_t) n);
    std::vector<float> hr(n), hi(n), xr(n), xi(n), acc_re(n), acc_im(n);
    std::vector<float> ref_re(n), ref_im(n);
    for (int k = 0; k < n; ++k) {
        hr[k] = rng.next(); hi[k] = rng.next();
        xr[k] = rng.next(); xi[k] = rng.next();
        acc_re[k] = ref_re[k] = rng.next();
        acc_im[k] = ref_im[k] = rng.next();
    }
    for (int k = 0; k < n; ++k) {
        ref_re[k] += hr[k] * xr[k] - hi[k] * xi[k];
        ref_im[k] += hr[k] * xi[k] + hi[k] * xr[k];
    }
    yieyu::simd::complex_mac(acc_re.data(), acc_im.data(), hr.data(), hi.data(),
                             xr.data(), xi.data(), n);
    bool ok = true;
    for (int k = 0; k < n; ++k) {
        ok = ok && near(acc_re[k], ref_re[k], 1e-5f) && near(acc_im[k], ref_im[k], 1e-5f);
    }
    check(ok, name);
}

void test_dot2(int n, const char *name) {
    Lcg rng(6789u + (uint32_t) n);
    std::vector<float> a(n), b(n), coeff(n);
    double ref_a = 0.0, ref_b = 0.0;
    for (int k = 0; k < n; ++k) {
        a[k] = rng.next(); b[k] = rng.next(); coeff[k] = rng.next() * 0.25f;
        ref_a += (double) a[k] * coeff[k];
        ref_b += (double) b[k] * coeff[k];
    }
    float acc_a = 0.5f, acc_b = -0.25f;
    yieyu::simd::dot2(a.data(), b.data(), coeff.data(), n, &acc_a, &acc_b);
    check(near(acc_a, (float) (ref_a + 0.5), 1e-4f) &&
              near(acc_b, (float) (ref_b - 0.25), 1e-4f),
          name);
}

void test_dot(int n, const char *name) {
    Lcg rng(2468u + (uint32_t) n);
    std::vector<float> a(n), b(n);
    double ref = 0.0;
    for (int k = 0; k < n; ++k) {
        a[k] = rng.next();
        b[k] = rng.next() * 0.25f;
        ref += (double) a[k] * b[k];
    }
    check(near(yieyu::simd::dot(a.data(), b.data(), n), (float) ref, 1e-4f), name);
}

// 双声道同系数 biquad（转置 DF2）：与逐声道标量参考对拍，状态也要对上
void test_biquad_pair(int n, const char *name) {
    Lcg rng(1357u + (uint32_t) n);
    std::vector<float> buf_a(n), buf_b(n), ref_a(n), ref_b(n);
    for (int k = 0; k < n; ++k) {
        buf_a[k] = ref_a[k] = rng.next() * 0.5f;
        buf_b[k] = ref_b[k] = rng.next() * 0.5f;
    }
    const float b0 = 1.02f, b1 = -1.85f, b2 = 0.86f, a1 = -1.85f, a2 = 0.88f;
    float state[4] = {0.01f, -0.02f, 0.03f, -0.04f};
    float ref_state[4] = {0.01f, -0.02f, 0.03f, -0.04f};
    for (int ch = 0; ch < 2; ++ch) {
        std::vector<float> &buf = ch == 0 ? ref_a : ref_b;
        float v1 = ref_state[ch * 2], v2 = ref_state[ch * 2 + 1];
        for (int i = 0; i < n; ++i) {
            const float x = buf[i];
            const float y = b0 * x + v1;
            v1 = b1 * x - a1 * y + v2;
            v2 = b2 * x - a2 * y;
            buf[i] = y;
        }
        ref_state[ch * 2] = v1;
        ref_state[ch * 2 + 1] = v2;
    }
    yieyu::simd::biquad_pair(buf_a.data(), buf_b.data(), n, b0, b1, b2, a1, a2, state);
    bool ok = true;
    for (int k = 0; k < n; ++k) {
        ok = ok && near(buf_a[k], ref_a[k], 1e-5f) && near(buf_b[k], ref_b[k], 1e-5f);
    }
    for (int k = 0; k < 4; ++k) ok = ok && near(state[k], ref_state[k], 1e-5f);
    check(ok, name);
}

long long allocs_now() { return g_allocs.load(std::memory_order_relaxed); }

}  // namespace

int main() {
    // 卷积半谱 513 bin（尾巴 1）、整除、小于向量宽、空
    test_complex_mac(yieyu::ConvolverCore::kBins, "complex_mac kBins=513");
    test_complex_mac(512, "complex_mac 512");
    test_complex_mac(5, "complex_mac tail 5");
    test_complex_mac(3, "complex_mac sub-vector 3");
    test_complex_mac(0, "complex_mac empty");

    // 升频 48 抽头、环形分段的任意长度、空
    test_dot2(yieyu::HiresCore::kTaps, "dot2 kTaps=48");
    test_dot2(37, "dot2 segment 37");
    test_dot2(11, "dot2 segment 11");
    test_dot2(1, "dot2 single");
    test_dot2(0, "dot2 empty");

    // 卷积整链：冲激 IR + 正弦输入，湿声应非零且有界、关闭直通逐字节
    {
        yieyu::ConvolverCore core;
        check(core.configure(48000, 2), "convolver configure");
        std::vector<float> ir(4800 * 2, 0.0f);
        Lcg rng(42u);
        for (size_t i = 0; i < ir.size(); ++i) ir[i] = rng.next() * std::exp(-(float) i / 4000.0f);
        check(core.load_ir(ir.data(), 4800, 2, 48000), "convolver load_ir");
        std::vector<int16_t> in(512 * 2), out(512 * 2, 0);
        for (int i = 0; i < 512; ++i) {
            in[i * 2] = in[i * 2 + 1] = (int16_t) (12000.0 * std::sin(i * 0.11));
        }
        long energy = 0;
        for (int block = 0; block < 20; ++block) {
            core.process_i16(in.data(), out.data(), 512 * 2);
            for (int16_t v : out) energy += std::abs((int) v);
        }
        check(energy > 0, "convolver wet output nonzero");
        core.set_enabled(0);
        core.process_i16(in.data(), out.data(), 512 * 2);
        check(out == in, "convolver disabled passthrough exact");
    }

    // 升频整链：44.1k→192k 正弦，输出帧数比例对、波形有界非零
    {
        yieyu::HiresCore core;
        check(core.configure(44100, 2, 192000), "hires configure 44.1k->192k");
        const int in_frames = 4410;
        std::vector<int16_t> in(in_frames * 2);
        for (int i = 0; i < in_frames; ++i) {
            in[i * 2] = in[i * 2 + 1] = (int16_t) (10000.0 * std::sin(i * 0.05));
        }
        std::vector<int16_t> out((size_t) core.max_output_frames(in_frames) * 2, 0);
        const int produced = core.process_i16(in.data(), in_frames, out.data(),
                                              core.max_output_frames(in_frames));
        check(produced > in_frames * 4 && produced < in_frames * 5,
              "hires output ratio ~4.35x");
        long energy = 0;
        int peak = 0;
        for (int i = 0; i < produced * 2; ++i) {
            energy += std::abs((int) out[i]);
            peak = std::max(peak, std::abs((int) out[i]));
        }
        check(energy > 0 && peak <= 32767, "hires output bounded nonzero");
        // 直流输入升频后仍是同电平直流（核 DC 归一化没被分段/反序弄坏）
        yieyu::HiresCore dc;
        check(dc.configure(48000, 1, 96000), "hires configure dc");
        std::vector<int16_t> dc_in(4800, 8192), dc_out((size_t) dc.max_output_frames(4800), 0);
        const int dc_produced = dc.process_i16(dc_in.data(), 4800, dc_out.data(),
                                               dc.max_output_frames(4800));
        bool dc_ok = dc_produced > 9000;
        for (int i = dc_produced / 2; i < dc_produced; ++i) {
            dc_ok = dc_ok && std::abs((int) dc_out[i] - 8192) <= 64;
        }
        check(dc_ok, "hires dc level preserved");
    }

    // 半带/真峰值单点积：16/24 抽头与任意尾长、空
    test_dot(16, "dot halfband 16");
    test_dot(24, "dot truepeak 24");
    test_dot(7, "dot tail 7");
    test_dot(0, "dot empty");

    // EQ31 双声道同系数 biquad：32 帧一拍、任意长、空（状态不变）
    test_biquad_pair(32, "biquad_pair chunk 32");
    test_biquad_pair(13, "biquad_pair tail 13");
    test_biquad_pair(0, "biquad_pair empty");

    // EQ31 整链：31 段全活立体声 vs 两条单声道链逐声道对拍 + 稳态零分配。
    // 立体声走双声道配对内核、单声道走原逐声道内核，两条路必须等价。
    {
        float gains[yieyu::kMaxBands];
        for (int i = 0; i < yieyu::kMaxBands; ++i) gains[i] = (i % 2 ? -6.f : 6.f);
        auto make_eq = [&](int channels) {
            auto *eq = new yieyu::Eq31Core();
            eq->configure(48000, channels);
            eq->setGains31(gains);
            eq->setBands(yieyu::kMaxBands);
            eq->setEnabled(true);
            eq->setHeadroom(true);
            return eq;
        };
        yieyu::Eq31Core *stereo = make_eq(2);
        yieyu::Eq31Core *mono_l = make_eq(1);
        yieyu::Eq31Core *mono_r = make_eq(1);
        const int frames = 1024;
        std::vector<float> in_l(frames), in_r(frames);
        for (int i = 0; i < frames; ++i) {
            in_l[i] = 0.4f * std::sin(i * 0.11f) + 0.2f * std::sin(i * 0.013f);
            in_r[i] = 0.4f * std::sin(i * 0.09f + 1.f) + 0.2f * std::cos(i * 0.017f);
        }
        std::vector<float> sl, sr, ml, mr;
        bool equiv = true;
        long long alloc_before = 0;
        for (int block = 0; block < 60; ++block) {
            sl = in_l; sr = in_r; ml = in_l; mr = in_r;
            float *sdata[2] = {sl.data(), sr.data()};
            float *ldata[1] = {ml.data()};
            float *rdata[1] = {mr.data()};
            if (block == 30) alloc_before = allocs_now();
            stereo->process(sdata, frames, 2);
            mono_l->process(ldata, frames, 1);
            mono_r->process(rdata, frames, 1);
            for (int i = 0; i < frames; ++i) {
                equiv = equiv && near(sl[i], ml[i], 1e-5f) && near(sr[i], mr[i], 1e-5f);
            }
        }
        check(equiv, "eq31 stereo pair == mono chains");
        check(stereo->liveBands() == yieyu::kMaxBands, "eq31 all 31 live");
        check(allocs_now() == alloc_before, "eq31 steady-state zero alloc");
        delete stereo;
        delete mono_l;
        delete mono_r;
    }

    // Vinyl 整链：全开有界非零、关闭逐字节直通、稳态零分配
    {
        yieyu::vinyl::VinylCore core;
        check(core.configure(48000, 2), "vinyl configure");
        const int frames = 1024;
        std::vector<float> l(frames), r(frames), l0(frames), r0(frames);
        for (int i = 0; i < frames; ++i) {
            l0[i] = 0.4f * std::sin(i * 0.11f);
            r0[i] = 0.4f * std::sin(i * 0.09f + 1.f);
        }
        l = l0; r = r0;
        float *data[2] = {l.data(), r.data()};
        core.process(data, frames, 2);  // 未启用
        check(l == l0 && r == r0, "vinyl disabled passthrough exact");
        core.setAmount(0.7f);
        core.setEnabled(true);
        double energy = 0.0;
        bool bounded = true;
        long long alloc_before = 0;
        for (int block = 0; block < 60; ++block) {
            l = l0; r = r0;
            if (block == 30) alloc_before = allocs_now();
            core.process(data, frames, 2);
            for (int i = 0; i < frames; ++i) {
                energy += std::fabs(l[i]) + std::fabs(r[i]);
                bounded = bounded && std::isfinite(l[i]) && std::fabs(l[i]) <= 8.f &&
                          std::isfinite(r[i]) && std::fabs(r[i]) <= 8.f;
            }
        }
        check(energy > 0 && bounded, "vinyl all-on bounded nonzero");
        check(allocs_now() == alloc_before, "vinyl steady-state zero alloc");
    }

    // Loudness 整链：-20dBFS 正弦真峰值约 -20dBTP（容差同 androidTest）、零分配
    {
        yieyu::LoudnessCore core;
        check(core.configure(48000, 2), "loudness configure");
        const int frames = 1024;
        std::vector<int16_t> in(frames * 2);
        const double amp = 32768.0 * std::pow(10.0, -20.0 / 20.0);
        long long alloc_before = 0;
        for (int block = 0; block < 240; ++block) {  // ~5.1 秒
            for (int i = 0; i < frames; ++i) {
                const double t = (block * frames + i) * 2.0 * 3.141592653589793 *
                                 1000.0 / 48000.0;
                in[i * 2] = in[i * 2 + 1] = (int16_t) (amp * std::sin(t));
            }
            if (block == 120) alloc_before = allocs_now();
            core.feed_i16(in.data(), frames);
        }
        const auto snap = core.snapshot();
        check(near((float) snap.true_peak_dbtp, -20.f, 0.15f),
              "loudness true peak -20dBTP");
        check(near((float) snap.momentary_lufs, -19.99f, 0.15f),
              "loudness momentary -19.99 LUFS");
        check(allocs_now() == alloc_before, "loudness steady-state zero alloc");
    }

    // Multiband 整链：预设全开有界非零、关闭逐字节直通、稳态零分配
    {
        yieyu::multiband::MultibandCore core;
        check(core.configure(48000, 2), "multiband configure");
        yieyu::multiband::Params params;
        check(yieyu::multiband::presetParams(yieyu::multiband::kPresetAir, &params),
              "multiband preset");
        check(core.setParams(params), "multiband setParams");
        const int frames = 1024;
        std::vector<int16_t> in(frames * 2), out(frames * 2, 0);
        for (int i = 0; i < frames; ++i) {
            in[i * 2] = (int16_t) (14000.0 * std::sin(i * 0.11));
            in[i * 2 + 1] = (int16_t) (14000.0 * std::sin(i * 0.09 + 1.0));
        }
        core.process_i16(in.data(), out.data(), frames * 2);  // 未启用
        check(out == in, "multiband disabled passthrough exact");
        core.setEnabled(true);
        long energy = 0;
        long long alloc_before = 0;
        for (int block = 0; block < 60; ++block) {
            if (block == 30) alloc_before = allocs_now();
            core.process_i16(in.data(), out.data(), frames * 2);
            for (int16_t v : out) energy += std::abs((int) v);
        }
        check(energy > 0, "multiband enabled bounded nonzero");
        check(allocs_now() == alloc_before, "multiband steady-state zero alloc");
    }

    std::printf(g_failures == 0 ? "ALL PASS\n" : "%d FAILURES\n", g_failures);
    return g_failures == 0 ? 0 : 1;
}
