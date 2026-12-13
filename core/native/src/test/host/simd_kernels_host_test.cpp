// NEON intrinsics 内核（卷积复数 MAC + 升频点积）主机验证。
//
// 跑法（仓库根目录）：
//   g++ -std=c++17 -O2 -I core/native/src/main/cpp
//       core/native/src/test/host/simd_kernels_host_test.cpp -o /tmp/simd_test
//   /tmp/simd_test
// 宿主机是 x86_64 时走标量兜底路径，验证数值与标量参考一致（容差内）；
// NEON 路径靠 clang 交叉语法检查 + 反汇编确认 fmla 指令（见提交说明），
// 真机加速比以真机为准，不拿宿主机数字冒充。
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <vector>

#include "dsp/convolver.h"
#include "dsp/hires.h"
#include "dsp/simd_kernels.h"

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

    std::printf(g_failures == 0 ? "ALL PASS\n" : "%d FAILURES\n", g_failures);
    return g_failures == 0 ? 0 : 1;
}
