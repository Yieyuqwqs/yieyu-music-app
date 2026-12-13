# CBMC 形式化验证 — simd_kernels 标量同构路径

对象：`core/native/src/main/cpp/dsp/simd_kernels.h` 的 `complex_mac`
（六数组、n 任意）与 `dot2`（三数组 + 双累加器）。
本目录只新增文件，不改任何现有代码；内核是逐行转写的纯 C 版
（`simd_kernels_cbmc.c`），与原文件靠人工对照 + 下方证据链绑定，
改原文件时必须同步改这里（转写漂移是本方法的主要风险，见末节）。

## 能证什么

在 `n ∈ [-8, MAX_N]`、任意基址偏移 `off ∈ [0,8]`（dot2 喂环形历史
分段、complex_mac 喂分区切片，指针都是 base+off）、数组互不重叠
（`__restrict` 契约，由 harness 里各数组是独立 static 对象按构造
满足）的前提下，CBMC 穷举所有 n / 偏移 / 输入值组合证明：

- **无越界读/写**（`--bounds-check --pointer-check`）；
- **不写 `[off, off+n)` 之外**（harness 的 canary 断言，比 bounds 更强：
  写进自己数组的错误位置也抓）；
- **n=0 / n<0 不碰任何元素**（canary 全覆盖；dot2 累加器不变仅在
  FULL_FLOAT 模式断言，原因见下）；
- **块/尾巴结构在每个余数类都安全**：complex_mac 的 `k+4<=n` 步进 4
  + 标量尾巴，dot2 的 `k+8<=n` 步进 8 + `k+4<=n` 步进 4 + 标量尾巴，
  对 n mod 4 / n mod 8 的全部余数无 overrun——SIMD 尾巴越界是这类
  内核最经典的 bug，host 测试只能抽样 n，这里是穷举。

## 证不了什么（如实清单）

- **NEON intrinsics 本体**：CBMC 没有 `arm_neon.h` 的模型，
  `vld1q_f32/vst1q_f32/vfmaq_f32/vfmsq_f32/vaddvq_f32` 一概证不了。
  harness 把向量循环按 lane 标量化，**索引算术与原代码逐字同构**
  （`k+4<=n`、`k+8<=n`、步进、尾巴条件），所以索引/边界结论可迁移；
  但 lane 语义、FMA 舍入、16 字节 load/store 宽度不在证明内。
- **浮点数值正确性**（默认模式）：两内核控制流不依赖浮点值
  （没有任何分支读计算结果），而 IEEE-754 乘加位爆破会让求解器
  慢几个数量级、对边界性质毫无贡献。故默认把乘加抽象为
  nondet 返回值——对内存安全性质是可靠抽象，对数值性质什么都不说。
  `FULL_FLOAT=1 MAX_N=16 ./run.sh` 可开真浮点（仍只查边界/canary，
  不查与参考实现的数值等价；数值等价归 host 对拍）。
- **无界 n**：这是有界证明，上限 MAX_N。循环体无数据相关分支，
  更大 n 不产生新控制流形状，但形式上保证止于 MAX_N。
  要无界需 k-induction / 循环不变式，列为后续项，未做。
- **调用方契约**：数组真重叠、n 超过实际缓冲、指针悬空——
  harness 按契约建模，契约被违反时证明不适用。

## NEON 本体的证据链（与本证明互补，缺一不可）

1. **host 对拍**：`core/native/src/test/host/simd_kernels_host_test.cpp`
   标量参考容差对拍（向量归约顺序不同，~1e-6 / to_i16 后 ≤1 LSB，
   不假装逐位一致——见 simd_kernels.h 头注）。
2. **反汇编核查**：arm64 产物 objdump 确认热循环确为
   `ld1/fmla/fmls/st1`（complex_mac）与双累加器交错（dot2）、
   尾巴为标量 `ldr/fmadd/str`，无意外标量化或越界宽载。
3. **本 CBMC 证明**：块/尾巴索引逻辑对全部 n 余数、偏移、n=0 穷举安全。

三者合起来才是「NEON 路径可信」的完整论证；任何单独一环都不够。

## MAX_N 权衡（64 / 128 / 512）

- 展开界 `--unwind = MAX_N + 16`（harness 填充/canary 循环跑
  `MAX_N+8` 次，内核循环 ≤ MAX_N；`--unwinding-assertions` 保证
  展开不足是验证失败而非静默通过）。
- **64（CI 默认）**：覆盖 n mod 8 全部余数 × 8 个周期、dot2 的
  48 抽头真实量级（升频多相 FIR）之上还有余量；抽象算术下公式
  规模小，预期秒级到分钟级，CI 可常跑。
- **128（nightly 可选）**：公式规模约翻倍，求解时间超线性增长；
  换来的只是更多同形状周期，边际价值低。
- **512（不推荐）**：unwind 528，SAT 公式巨大，CI 大概率超时；
  且不产生任何新控制流形状——纯属用算力买心理安慰。
  真要更强保证，正确投入是 k-induction 无界证明，不是堆 MAX_N。

## 运行

```sh
./run.sh                              # MAX_N=64 抽象算术（CI 默认）
MAX_N=128 ./run.sh                    # 更深界
FULL_FLOAT=1 MAX_N=16 ./run.sh        # 真 IEEE 浮点，小 n
REQUIRE_CBMC=1 ./run.sh               # CI 用：无 cbmc 直接失败
```

本地无 cbmc 时 `run.sh` 自动降级为 gcc 具体自检
（`-fsanitize=address,undefined`，n 扫全部余数类 + 偏移 + canary +
参考值对拍）并明确警告「CBMC 未跑」——那是测试不是证明。
CI 必须装 cbmc 并以 `REQUIRE_CBMC=1` 运行，否则等于没验。

## 状态（如实标注）

- 本机（2026-12-13）**无 cbmc，CBMC 证明未在本地跑过**；
  已跑 gcc 自检验证 C 代码无语法错、具体用例全过（见提交说明/
  任务报告）。首次 CI 运行结果出来前，本目录是「待验证的证明
  脚本」，不是「已证明」。
- 转写漂移风险：`simd_kernels.h` 正在优化中。若其循环结构
  （块宽、步进、尾巴条件、累加器组织）变化，本目录的转写必须
  同步更新并重跑，否则证明对象与真实代码脱钩。
