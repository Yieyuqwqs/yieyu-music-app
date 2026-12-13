# 形式化验证（Formal Verification）

CI：`.github/workflows/formal.yml`。**正式版出包前必过门禁**
（2026-12-13 夜雨拍板，晚间修订口径）：形式化太慢，微调不跑——
只有正式版（tag `v*` 推送）`android.yml` 才以可复用工作流调用它，
`release` job `needs: [compile, formal]`，三条不全绿正式包出不来；
测试版（main 推送 CI 包）formal skipped、release 照常出包，
`publish-ci-apk` 仅 main 推送不变。独立触发保留手动 + 每夜，
相关路径变更的 push 触发已移除。
**不进 APK**（与 Rust 审计 / Python 测试同口径，端侧零增重）。

## 三条精准打击

| 目录 | 工具 | 证什么 | 界定 |
|---|---|---|---|
| `tla/` | TLA+ / TLC | 音频焦点状态机任意事件交错下不变量成立（不无故续播、拔耳机不自动续播、duck 一致、焦点不泄漏等） | 状态空间百级，TLC 穷举全部可达状态 |
| `kani/` | Kani | Rust 审计纯边界函数吃任意畸形文本不 panic / 不越界 / 不溢出 | 符号化输入长度界定（见 `kani/README.md`） |
| `cbmc/` | CBMC | SIMD 内核标量同构路径（complex_mac / dot2）无越界读写、尾巴与 n=0 正确 | n 上限界定（见 `cbmc/README.md`） |

## 诚实边界（先说清，再看证明）

形式化验证证明的是「模型 / 有界范围内的性质」，不是「整个 App 绝对没 bug」：

- **TLA 证模型，不直接证 Kotlin 代码。** 模型与 `AudioInterruptionPolicy.kt`
  一一对应翻译；代码改了模型没跟上，证明会假绿。后续应配轨迹回放对拍
  （TLC 轨迹喂 Kotlin 单测），见 `tla/README.md`。策略层无锁，「死锁」不在此模型范围。
- **Kani 证的是审计工具自己不崩**，不是被审计代码的安全性；审计规则对不对它证不了。
  本轮为等价移植 crate（拆 `selfcheck-rs` lib 与其他工作冲突时先行），有漂移风险，
  见 `kani/README.md`。
- **CBMC 证不了 NEON intrinsics 本体**（无 arm_neon 模型），证的是标量同构路径的
  边界/尾巴逻辑。NEON 路完整证据链 = CBMC 标量边界 + host 测试数值对拍 +
  反汇编确认向量指令生成，见 `cbmc/README.md`。

## 证明报告

每次 CI 运行三条各上传一份 artifact（`formal-tla-report` / `formal-kani-report` /
`formal-cbmc-report`）：工具版本、界定范围、检查结果、反例（如有）。
报告里写的界定之外，不承诺。
