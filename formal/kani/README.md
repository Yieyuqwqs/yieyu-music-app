# formal/kani — selfcheck-rs 纯文本扫描逻辑的 Kani 证明 harness

## 这是什么 / 证的是什么

`scripts/selfcheck-rs` 是审计工具：它把仓库里任意源码（包括写坏的、畸形的）读进来做
词法级扫描。审计工具自己先崩掉（panic/越界/溢出），所有规则就都查不成了。
本 crate 用 [Kani](https://model-checking.github.io/kani/)（Rust 的有界模型检查器）
证明其中三个下标密集的纯扫描函数在**任意字节内容**下不 panic、不越界、不算术溢出，
并满足各自的输出不变量——未闭合字符串/注释、文件尾转义、任意嵌套、孤零零的定界符
全都在符号输入的覆盖内，不是抽样。

**证的不是被审计代码安全。** 它不证明 yieyu-music-app 的 Kotlin/C++ 代码没有 bug，
不证明 selfcheck 的规则判得对不对（漏报/误报是规则语义问题，Kani 管不着），
也不证明正则、文件 IO、跨文件符号表那部分——那些不是纯函数，Kani 证不了。
一句话：证的是「审计工具吃畸形源码不崩」，仅此而已，但这条恰好是其余一切检查的地基。

## 为什么是等价模型，而不是直接证 main.rs

selfcheck-rs 目前是单文件 `src/main.rs`（HEAD `1f8febe` 时 5376 行），没有 lib 目标，
Kani harness 无从 import 它的函数。拆 lib 是正解（见下「后续拆 lib 建议」），但 main.rs
正在做另一轮优化，此时拆库必然冲突。所以本轮把三个函数**逐行等价移植**成独立小 crate
里的字节版模型，harness 证模型。模型与原函数的对应关系靠逐行移植 + 手推期望值的单测
维持——这意味着证明结论到原函数之间隔着一层「移植等价性」的人工论证，见「漂移风险」。

| 模型（`src/lib.rs`） | 来源（`scripts/selfcheck-rs/src/main.rs` @ `1f8febe`） | 移植差异 |
|---|---|---|
| `mask_source_model` | `maskSource`（92–205 行） | char 下标 → 字节下标；`out = chars.clone()` → 调用方等长 buffer |
| `body_range_model` | `bodyOf`（3747–3762 行） | 返回 `(start, end)` 区间而非 `&str` 切片；原版已是字节扫描 |
| `nested_comment_scan_model` | `checkKotlinNestedComment` 扫描核心（3015–3111 行） | 去掉路径判断与 `Problem` 构造，报告改计数；原版已是字节扫描 |

共同的等价性边界：

- **ASCII 上逐字节等价。** 定界符全是 ASCII。`maskSource` 原版按 char 扫，含多字节
  字符的字符串/注释内部，原版一个 char 屏蔽成一个空格、模型逐字节屏蔽，输出长度
  语义不同（单测 `mask_non_ascii_inside_string_is_bytewise` 钉住模型语义）。
  下标守卫的形状完全相同，所以「不崩」的结论可迁移，「输出逐字相同」只对 ASCII 成立。
- 迭代器搜索（`iter().position(...)`、`windows(3).position(...)`、filter 计数）
  展开成显式循环：结果与边界相同，但 Kani 对符号长度切片上的迭代器适配器极易爆炸。
  展开处在代码里逐处注释了原写法。
- 前置条件显式化：`mask_source_model` 要求 out 与 input 等长（原版由 clone 保证）；
  `body_range_model` 要求 `brace_at <= len`（原版四个调用点的 brace 都来自
  `find('{')`，天然满足；原版在 `brace_at > len` 时会在切片处 panic，模型不复刻
  这个 panic，只把契约写进 harness 的 `kani::assume`）。原版切片还要求 char 边界，
  字节模型不建模：`end` 或是 len、或是 ASCII `}` 的下一格，`brace_at` 是边界则
  `end` 也是。

## 每个 harness 证什么（`src/proofs.rs`）

符号输入 = 符号字节数组 + 符号长度（mask/nested 走等价类代表字母表，
论证见下节；body 全字节）。长度界是证明结论的一部分，界外不在结论内。

| harness | 长度界 | 性质 |
|---|---|---|
| `mask_source_no_panic_and_preserves_newlines` | ≤64 | 不 panic/越界/溢出；输出逐字节 ∈ {原字节, 空格}；换行永不被屏蔽（行列号不变） |
| `body_range_no_panic_and_in_bounds` | ≤128，另符号化 `brace_at ≤ len` | 不 panic/溢出；`start == brace_at ≤ end ≤ len`；提前结束时 `end` 前一字节是 `}` |
| `nested_comment_scan_no_panic_and_invariants` | ≤96 | 不 panic/越界/溢出（含 `index + 3` 切片、字符串 cursor 越尾）；深度 ≥0；行号 ∈ [1, len+1]；报告数 ≤ len；未闭合时 `open_line` 是真实行号 |

界取 64~128 的理由：mask 模型嵌套循环 + blank 最重取 64，body 区间单层扫描取 128，
嵌套注释居中取 96。`#[kani::unwind(N)]` 给足循环展开（界 + 余量）；展开不够时 Kani
报 unwinding assertion 而不是误报通过。想加强结论就调大界、看求解器时间能不能接受——
有界证明的界调大，结论严格变强，没有别的代价，除了跑得慢甚至跑不完。

### 等价类结构化输入（mask / nested 两 harness，不降界）

逐字节展开后两 harness 仍求解爆炸（run 49079827256 求解 10 分钟以上未完，
同轮 TLA+/CBMC/body_range 已绿）。根因不是界太大，是全字节符号输入的
自由变量太多：每字节 8 bit、64/96 字节共 512/768 bit，而被测函数根本
不区分绝大多数字节值。解法是等价类代表字母表，**长度界 64/96、unwind
72/104、断言、harness 数一条不降**；body harness 已绿，保持全字节不动。

**谓词集（逐处核对 `src/lib.rs` 两个模型）**：两函数区分字节的手段只有
与常量的相等比较，出现的常量只有六个——`/`、`*`、`"`、`'`、`\`、换行：

- `mask_source_model`：行/块注释判 `/`+`/`、/`+`*`，块注释内判 `/`+`*`、
  `*`+`/`，行注释找换行，三引号判三个 `"`，字符串内判 `\`/`"`/换行，
  字符字面量内判 `\`/`'`/换行，`blank` 判输出字节是否为换行。
- `nested_comment_scan_model`：判换行，`starts2` 判 `/*`、`*/`、`//`，
  `starts3` 判 `"""`，字符串分支判 `"`/`'`、`\`、换行；唯一一处字节与
  字节比较是 `bytes[cursor] != ch`，而 `ch` 进入该分支时已被限定为
  `"` 或 `'` 之一，等价于与该常量的比较。

两函数都没有对字节做算术、大小比较、哈希或以字节值作下标；字节值只被
原样拷贝（mask 的 copy/blank）或根本不进输出（nested 只产出计数）。
**等价类完备性**：把 256 个字节值按「等于哪个谓词常量」划分，得 7 类——
六个单元素类 + 谓词集之外的 250 个值一类。任一输入逐字节替换为其类
代表元后，每个相等谓词的真假逐处不变，于是控制流、下标轨迹、循环
次数、深度/行号计数全程相同：nested 的四项输出逐值相同；mask 被
blank 的位置集合相同，未 blank 处输出等于各自输入、blank 处输出空格
（换行类代表元就是换行本身，永不被 blank），故断言「输出 ∈ {原字节,
空格}、换行不被屏蔽」与 panic/越界/溢出结论对原输入与代表元输入
同真同假。空格本身属普通类（代表元 `a`）：未 blank 时原输出空格、
代表元输出 `a`，各自等于各自输入；blank 时两者都输出空格——断言
传递无缺口。

**代表元选取**：普通类取 `a`——不在谓词集内、不是空格（否则与 blank
写入值混淆）、不是换行。编码用三个符号布尔的 8 种组合映射 7 类，
多出的一组重复普通类：每类可达、不引入新类，每字节自由变量 8 bit
降到 3 bit。守卫（`scripts/test_logic.py`
`test_kani_equivalence_class_input_no_bound_loss`）钉死代表元齐全、
两 harness 不许改回全字节符号、界/unwind/断言不降，并扫描 `lib.rs`
的字节字面量——模型新增谓词常量（如哪天判 `#`）守卫先红，逼等价类
论证同步更新，不许悄悄失效。

已知界外事项（写明，不藏）：`maskSource` 的块注释深度是 `i32`（模型逐行保留），
嵌套层数 ≤ 长度/2，界内不可能溢出；但理论上 >2^31 层 `/*/*/*…`（>4GB 输入）
在原版和模型里都会溢出。真实源码文件到不了这个量级，要根治把原版改 `i64`
（`bodyOf`/嵌套注释扫描本来就是 `i64`），改完同步模型即可。

## 怎么跑

普通单测（无外部依赖，离线可跑；debug 溢出检查开着）：

```sh
cd formal/kani
cargo test
```

23 个单测：三组手推期望值的等价性用例 + 两组确定性伪随机 fuzz
（4000 例定界符密集字母表 ≤128 字节、500 例任意字节 ≤512 字节，
断言与 harness 相同的不变量）。fuzz 是经验证据、不是证明，作用是
在没有 Kani 的机器上也能先抓回归，并覆盖 Kani 长度界之外的输入。

Kani 证明（需先装 Kani，本机当前未装，见下「验证状态」）：

```sh
cargo install --locked kani-verifier
cargo kani setup
cd formal/kani
cargo kani
```

## 验证状态（如实标注）

- `cargo test`：**已跑，23/23 通过**（cargo 1.100.1，`~/.cargo/bin`，不在默认 PATH；
  构建目录用 `CARGO_TARGET_DIR=/tmp/...`，不在仓库里留 target/）。
- `cargo kani`：本机未安装 kani-verifier，只在 CI 云端跑
  （`.github/workflows/formal.yml` 的 kani job，三 harness 并行分 job）。
  首跑因断言误写成宏编译失败，已按官方函数 API 修。复跑
  （run 49077074472）求解 22 分钟未完，日志卡在 memcmp unwinding：
  来源是模型里切片前缀比较（固定 2/3 字节模式编译成 memcmp）与整段拷贝
  （符号长度 memcpy）。已展开成显式逐字节比较/拷贝循环（固定模式语义全等），
  **长度界 64/128/96、unwind、断言一条未动，证明口径不降**。
  再复跑（run 49079827256）：TLA+、CBMC、body_range 三条已绿，
  mask/nested 两 harness 展开后仍求解 10 分钟以上未完。夜雨拍板
  等价类结构化输入、不降界，已按上节论证落地（代表字母表 +
  守卫钉死）。本地无 kani-verifier，真证明待云端复跑。
  **在云端真正跑出 VERIFICATION SUCCESSFUL 之前，不要把上表性质当作已证明。**
- clippy / rustfmt 组件本机未装，未跑。

## 漂移风险与后续拆 lib 建议

等价移植最大的风险是**漂移**：main.rs 改了 `maskSource`/`bodyOf`/
`checkKotlinNestedComment`，模型没跟上，证明就证了个寂寞——而且不会有任何
编译错误提醒。当前缓解措施只有三条，都是人工的：

1. 每个模型函数头注释写明来源函数名、行号与移植时的 HEAD（`1f8febe`）；
2. 单测期望值按原函数语义手推、不拿模型输出回填，模型改错会被单测抓；
   但原函数改了、模型没改，单测抓不到；
3. 改 main.rs 这三个函数时，同步改模型——靠人记。

根治办法是等 main.rs 优化告一段落之后拆 lib，届时本 crate 的模型整体删除、
harness 直接证真函数，漂移风险归零。建议的最小拆法（不动规则逻辑，只搬家）：

- `scripts/selfcheck-rs/src/lib.rs`：只放纯函数层——`maskSource`、`maskComments`、
  `bodyOf`、`checkKotlinNestedComment` 的扫描核心、`checkBraceBalance` 等
  「喂文本、返回结果」的函数；`main.rs` 只留 IO、规则编排与 selftest 入口，
  通过 `use selfcheck::...` 调用。
- 本 crate 改为依赖该 lib（path dependency），`src/proofs.rs` 的 harness
  直接调真函数；字节/char 差异、迭代器展开等移植差异随之消失，
  长度界与不变量原样保留。
- 拆的时候顺手把 `maskSource` 的 `depth: i32` 改 `i64`，消掉上面那个界外溢出点；
  改前先想清楚这算不算行为变化（>4GB 输入从 panic 变正常扫完，是修复不是回归）。

在拆 lib 之前，每次动 main.rs 上述三个函数，请把本目录当作它的影子一起改；
评审时看到 main.rs 这三处有 diff 而 `formal/kani/` 没有，就该拦下来问一句。
