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
| 8 个 `*_contract` 独立契约 harness | 64/96（见模块化证明节） | 真实版内层函数弱契约：范围 + 推进性 + blank/copy 帧条件，全字节符号输入 |

mask/nested 两主 harness 调的是抽象版外层（内层 nondet + assume 弱契约），
真实版性质经下节组合论证传递；body harness 直接证真实版。

界取 64~128 的理由：mask 模型嵌套循环 + blank 最重取 64，body 区间单层扫描取 128，
嵌套注释居中取 96。`#[kani::unwind(N)]` 给足循环展开（界 + 余量）；展开不够时 Kani
报 unwinding assertion 而不是误报通过。想加强结论就调大界、看求解器时间能不能接受——
有界证明的界调大，结论严格变强，没有别的代价，除了跑得慢甚至跑不完。

### 等价类结构化输入（mask / nested 两 harness，不降界）

逐字节展开后两 harness 仍求解爆炸（run 49079827256 求解 10 分钟以上未完，
同轮 TLA+/CBMC/body_range 已绿）。根因不是界太大，是全字节符号输入的
自由变量太多：每字节 8 bit、64/96 字节共 512/768 bit，而被测函数根本
不区分绝大多数字节值。解法是等价类代表字母表，**长度界 64/96、unwind
72/104（nested 主 harness 后经方案1精确化为 unwind 97，界仍 96）、
断言、harness 数一条不降**；body harness 已绿，保持全字节不动。

**谓词集（逐处核对 `src/lib.rs` 两个模型）**：两函数区分字节的手段只有
与常量的相等比较，出现的常量只有六个——`/`、`*`、`"`、`'`、`\`、换行：

- `mask_source_model`：行/块注释判 `/`+`/`、/`+`*`，块注释内判 `/`+`*`、
  `*`+`/`，行注释找换行，三引号判三个 `"`，字符串内判 `\`/`"`/换行，
  字符字面量内判 `\`/`'`/换行，`blank` 判输出字节是否为换行。
- `nested_comment_scan_model`：判换行，前缀比较判 `/*`、`*/`、`//`、
  `"""`（读提升复用 b0/b1/b2，见下「nested 方案1加速」），
  字符串分支判 `"`/`'`、`\`、换行；唯一一处字节与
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

### 模块化证明（内层契约 + 抽象外层，不降界）

等价类复跑仍卡在 blank unwinding（9 分钟以上）：等价类只减自由变量，
不减展开副本数——mask 外层 64 次展开内含 7 个内层循环、nested 外层
96 次内含 4 个，BMC 按语法嵌套展开成乘积（约 5 万个循环体副本），
这才是爆炸主因。夜雨拍板模块化证明、不等该轮：11 个内层循环全抽，
字符串/字符字面量同形合并 `quoted_end`，实际 8 个函数。**主 harness
长度界 64/96、unwind 72/104（nested 主 harness 后经方案1
精确化为 unwind 97）、断言一条不降**，等价类输入保留；
body_range 已绿不动。**不用 Kani 官方 function contracts**：0.68 里
仍是实验特性，要叠 `-Z function-contracts` 与 `-Z stubbing`，实验
特性的健全性 bug 会直接污染证明可信度。用手工稳定版：真实版
`*_real` 保留逐行等价实现，独立 harness 证弱契约；抽象版
`*_abstract` 同签名、nondet + assume 弱契约（仅 `#[cfg(kani)]`）；
外层控制流用宏以函数名为参数双实例化，单一源码防漂移，不用函数指针。
前缀比较是 O(1) 无循环，保持内联（nested 侧已读提升复用，见下节）。

**弱契约表**（当前断言只需要范围 + 推进性，不需要内层精确语义；
推进性下界不可省，它是主 harness unwind 有界与真实执行终止的根据）：

| 函数 | requires（调用点 discharge） | ensures | 独立 harness 界 |
|---|---|---|---|
| `copy_out` | out 与 input 等长（harness 等长构造） | ∀k `out[k] == input[k]` | len≤64, unwind 72 |
| `blank` | 无（任意 from/to，内部守卫） | `[from, min(to,n))` 内非换行→空格，其余不变 | len≤64, from/to≤65, unwind 72 |
| `find_newline` | `from ≤ n` | `from ≤ stop ≤ n ∧ (stop == n ∨ bytes[stop] == '\n')` | n≤96, unwind 104 |
| `block_comment_end` | `i + 2 ≤ n`（`next == Some(b'*')` 保证） | `i + 2 ≤ j ≤ n + 1` | n≤64, unwind 72 |
| `triple_end` | `i + 3 ≤ n`（三引号匹配保证） | `i + 3 ≤ stop ≤ n` | n≤96, unwind 104 |
| `quoted_end` | `i < n ∧ quote ∈ {'"', '\''}` | `i + 1 ≤ j ≤ n + 1` | n≤64, unwind 72 |
| `count_newlines` | `from ≤ to ≤ n`（segment_end ≥ index 由 triple 契约保证） | `c ≤ to - from` | n≤96, unwind 104 |
| `nested_string_cursor` | `index < n ∧ ch ∈ {'"', '\''}` | `index + 1 ≤ cursor ≤ n + 1` | n≤96, unwind 104 |

独立 harness 全字节符号输入（单层循环，连等价类论证都不需要），
全称后置（copy/blank 帧条件）用顺序断言循环表达，与内层循环串行、
不产生乘积。抽象后主 harness 只剩单层外循环 + 每轮 O(1) nondet
返回，与已绿的 body_range 同量级；每个独立 harness 也是单层 ≤96 循环。

**组合论证（Hoare 式传递）**：独立 harness 证 ∀ 满足 requires 的
输入（界内）：内层真实版不 panic/不溢出 ∧ ensures 成立。主 harness
证 ∀ 满足 ensures 的 nondet 返回序列：抽象外层不 panic ∧ 输出断言
∧ unwind 内终止（推进性保证每轮下标严格增）。真实执行的每次内层
返回都满足 ensures，故真实执行是主 harness 覆盖的抽象执行之一，
性质传递到真实版。界覆盖：mask 内层 ≤64、nested 内层 ≤96、共用
函数（find_newline/triple_end）≤96 覆盖 mask 的 64。调用点 requires
逐处由分支条件 discharge（上表括号内）。

**blank/copy 归纳引理**：外层从不读 out、也不直接写 out（只经
copy/blank 调用，守卫扫描宏体钉死），blank 效果不影响控制流。
抽象版 blank/copy 取 no-op，主 harness 从 out == input 起步。
引理：定义 P(k) := `out[k] ∈ {input[k], ' '} ∧ (input[k] == '\n'
→ out[k] == '\n')`。copy 后 out == input，P(k) 全成立；每次真实
blank 只把 `[from, min(to,n))` 内非换行写成空格、其余不动，保持
P(k)；外层其余代码不写 out。故真实终态满足 P(k)，即主 harness
断言。no-op 不是偷工，是 P 的一个模型 + 引理覆盖全部真实写效果；
**不许只报主 harness 绿**，copy/blank 独立契约与本引理是结论的一半。

**口径零损失声明**：相对此前声明（界内不 panic/不越界/不溢出 +
现有输出断言），模块化证明结论强度不变——弱契约正是当前断言所
需要的全部内层事实。边界同样写明：**不证精确屏蔽范围**（blank 的
精确位置集合、扫描的精确终点不在弱契约内，那本来就没声称过）；
强契约（首现位置等）需全称量词，留作将来加强选项。守卫
（`scripts/test_logic.py` `test_kani_modular_contracts_no_bound_loss`）
钉死 harness 清单、契约 assume 原文、界/unwind 不降、外层不写 out。

### nested 方案1加速（读提升 + unwind 97 + kissat A/B，不降界）

门禁跑 run 49083660928：TLA+/CBMC/mask 与 10/11 Kani harness 绿，
nested 主 harness 21 分钟未完，SAT 实例 251 万变量/2830 万子句、
逐 check 求解且单 check 耗时递增（1.4s→47s→81s）。根因不是界 96，
是每轮公式密度：nested 每轮最多 13 次符号下标读数组（mask 只有
2 次），每次读是 96 选 1 mux + 64 位下标比较 + 越界检查公式，
是公式第一大头。夜雨拍板方案1、不等该轮，**界 96、断言、契约
一条不降**：

1. **读提升复用**：nested 外层每轮开头只读 b0/b1/b2 三次、
   index+1/index+2 只算一次，四个前缀比较（`//`、`/*`、`*/`、
   `"""`）全部复用提升字节，读次数 13→4。b1/b2 越界取哑值 0、
   靠 next/next2 < len 守卫不误判，与原 starts2/starts3 长度守卫
   逐字等价，语义不变。真实版/抽象版宏双实例化同改，单一源码
   防漂移，差分 fuzz 与手推单测钉等价。find_newline 抽象 assume
   里 `bytes[stop]` 那次读保留——stop 是 nondet 契约返回、与本轮
   index 无关，复用不了 b0/b1/b2，13→4 已含它在内。
2. **unwind 精确化 104→97**：index 每轮严格增、len≤96，主循环
   迭代≤96，any_class_input 构造恰 96 次，Kani 口径最大迭代+1
   =97 足够，unwinding assertion 兜底（展开不够报失败、不误报
   通过）。界仍 96，口径零损失。
3. **kissat solver A/B（已回滚）**：nested harness 单条加过
   `#[kani::solver(kissat)]`（Kani 0.68 官方属性）做 A/B。
   **回滚条件**：云端门禁复跑中 kissat 比 CaDiCaL 更慢、报错
   或超时，撤掉该属性恢复默认求解器，读提升与 unwind 97
   保留。云端实测触发回滚：kissat 是外部求解器，每 check
   重写 CNF、无增量复用，单 check 60-137s，比 CaDiCaL
   增量求解更慢，A/B 失败。已撤属性，读提升与 unwind 97
   保留（两者与求解器无关、口径零损失），转方案2。

守卫（`scripts/test_logic.py`
`test_kani_nested_scheme1_acceleration_no_bound_loss`）钉死读提升
形态、unwind 97、solver 属性已回滚不存在、界/断言不降。

### nested 方案2加速（状态收窄 u16/i16，不降界）

kissat 回滚后夜雨拍板立刻上方案2、不等该轮。nested 独慢的
另一大头是 5 个 64 位状态变量每轮 phi 合并 + 约 10 处
64 位加减/比较（每处独立溢出 check）+ 4 个 64 位 nondet
契约返回。方案2把 nested **抽象版**状态与契约返回收窄到
16 位，加法器/比较器/phi 宽度 64→16，该部分公式约砍 3/4；
下标转 usize 读数组时高位恒零。**界 96、断言、契约一条
不降**，真实版与独立契约 harness 原类型不动，mask 侧抽象版
（usize）不动——收窄只动 nested 抽象外层这一条慢路。

**收窄形态**：nested 外层宏参数化状态类型（`$idx`/`$depth`），
单一源码三实例化防漂移——真实版 `usize`/`i64`、收窄真实版
`u16`/`i16`（差分 fuzz 钉等价）、收窄抽象版 `u16`/`i16`
（主 harness）。index/line/open_line/nested_reports 用 `u16`，
depth 用 `i16`（保留符号，`depth>=0` 断言仍有意义，不用
无符号偷掉性质）。4 个收窄抽象契约返回 `any::<u16>` +
assume 范围（与 usize 版弱契约逐条对应，推进性下界保留），
调用点转回状态类型赋值。抽象外层包装入口
`nested_comment_scan_abstract` 先
`kani::assume(bytes.len() <= 96)` 钉抽象域——主 harness 界
本就是 96，证明声明是界内结论；在此域内 `len as u16`
不截断、`len as u16 + 1` 不溢出、stop 转 usize 读字节
在界内。

**等价论证（上界）**：界内 len≤96，各变量真实上界远小于
65535——index≤98（cursor 契约 ≤len+1，调用点再 +1）、
line≤97（初值 1 + 每字节至多一行）、open_line≤line、
reports≤48（每次 +1 伴随 index+=2）、depth∈[0,48]
（每次 +1 伴随 index+=2 或由 1 起步，闭合 -1 不为负由
depth>0 分支守卫）。收窄版加减/比较与 64 位版在这些范围
内逐值相同、无溢出，终态 `depth as i64` 符号扩展、
其余 `as usize` 零扩展转回无损。i16 depth 转换口径：初值
0、开注释置 1、嵌套 +1、闭合 -1，与 i64 版同运算。
差分 fuzz（`nested_narrow_differential_fuzz`，8000 例
len≤96 + 48 层极端嵌套）钉收窄真实版与真实版逐例全等，
是可测部分的经验证据；抽象 nondet 版靠契约组合论证传递，
与模块化证明同一先例。**口径零损失**：结论仍是界 96 内
不 panic/不越界/不溢出 + 原断言，收窄只是公式编码宽度。

守卫（`scripts/test_logic.py`
`test_kani_nested_scheme2_narrow_state_no_bound_loss`）钉死
u16/i16 类型与三实例化、assume 原文、solver 属性不存在、
界/断言不降、差分 fuzz 存在。若方案2后仍超门禁预算，
后手是单步归纳 harness，降界仍需夜雨拍板。

### nested 方案3加速（单步归纳，不降界）

方案2云端实测：公式从 251 万变量/2830 万子句降到
81 万变量/734 万子句，单 check 大多秒级，但 nested
主 harness 40 分钟仍未完、60 分钟超时风险。夜雨拍板
方案三单步归纳、连报告页一起推，不等该轮。**界 96、
断言口径、契约一条不降**，harness 名
`nested_comment_scan_no_panic_and_invariants` 与 matrix
不变，其余十 harness 不动。

**单步抽取**：nested 外层循环体抽成单步函数
`nested_step_*`（状态结构体 `NestedStepState`，真实/
收窄真实/收窄抽象三实例化，u16/i16 与读提升口径
与方案1/2 一致），扫描 = 初始状态（index 0、line 1、
depth 0、open_line 0、reports 0）反复单步到
index>=len。差分 fuzz（`nested_step_differential_fuzz`，
8000 例）钉单步迭代终态与扫描模型逐例全等、每步
不变式与 index 严格推进。

**不变式**（len≤96，i32 域表述防符号加法溢出）：
index≤len+2、line∈[1,len+1]、line≤index+1、depth≥0、
2·depth≤index、open_line≤line、depth>0→open_line≥1、
2·reports≤index、reports≤len。初始状态逐条满足
（len=0 时 line=1≤len+1）。终态断言由不变式直接
推出：depth≥0、line∈[1,len+1]、reports≤len、
open_line≤line、depth>0→open_line≥1，与原全展开
harness 断言逐条相同，harness 里仍逐条显式断言。

**不变式闭合表**（单步各分支，index<len 前提下）：
换行 line+1/index+1，line≤index+1 与 index<len 给
line+1≤len+1；depth>0 嵌套 reports+1/depth+1/
index+2（slash_star 守卫 next<len 给 index+2≤len），
2·depth≤index 与 2·reports≤index 同步 +2 保持，
reports+1≤len 由 2·reports≤index 与 index+1<len
推出；depth>0 闭合 depth-1（分支守卫 depth>0 保
≥0）/index+2；depth>0 其余 index+1；行注释
index=find_newline 契约 stop∈[index,len] 且
bytes[stop] 为换行或 stop=len，b0='/' 非换行给
stop>index；开注释 depth=1/open_line=line/index+2，
2≤index+2 与 open_line∈[1,line] 由 line≥1；
三引号 segment_end∈[index+3,len]、
line+=count 且 count≤segment_end-index，line≤index+1
给 line'≤segment_end+1≤len+1；字符串
index=cursor+1 且 cursor∈(index,len+1] 给
index'≤len+2 且严格推进；其余 index+1。各分支
index 严格增且 ≤len+2，终止性由此给出，迭代
≤96 步。归纳组合：初始满足不变式，每步保持，
故任意步数后（含终态）不变式成立，终态断言
成立；单步不 panic/不越界/不溢出由 harness 对
任意满足不变式的符号状态证明，覆盖真实执行每一步。

**信任转移诚实声明**：结论强度不变，但信任从
「求解器展开 96 轮」转移一部分到「人工归纳组合
论证」（初始满足、闭合表、终态推出、终止性），
与模块化契约、blank/copy 归纳引理 P(k) 同类，
不是裸 assume 不变式——不变式是 assert 证明的，
不是当前提白拿的。守卫
（`test_kani_nested_scheme3_induction_no_bound_loss`）
钉死不变式原文、单步形态、界/断言不降。公式从
96 轮塌到 1 轮，unwind 97 只剩 any_class_input
构造 96 次。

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

27 个单测（23 集成 + 4 内层函数单元）：三组手推期望值的等价性用例 +
内层函数手推期望与差分 fuzz（钉抽函数不改语义）+ 两组确定性伪随机 fuzz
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

- `cargo test`：**已跑，27/27 通过**（23 集成 + 4 内层单元）（cargo 1.100.1，`~/.cargo/bin`，不在默认 PATH；
  构建目录用 `CARGO_TARGET_DIR=/tmp/...`，不在仓库里留 target/）。
- `cargo kani`：本机未安装 kani-verifier，只在 CI 云端跑
  （`.github/workflows/formal.yml` 的 kani job，十一 harness 并行分 job：
  3 主 + 8 独立契约，fail-fast 关闭）。
  首跑因断言误写成宏编译失败，已按官方函数 API 修。复跑
  （run 49077074472）求解 22 分钟未完，日志卡在 memcmp unwinding：
  来源是模型里切片前缀比较（固定 2/3 字节模式编译成 memcmp）与整段拷贝
  （符号长度 memcpy）。已展开成显式逐字节比较/拷贝循环（固定模式语义全等），
  **长度界 64/128/96、unwind、断言一条未动，证明口径不降**。
  再复跑（run 49079827256）：TLA+、CBMC、body_range 三条已绿，
  mask/nested 两 harness 展开后仍求解 10 分钟以上未完。夜雨拍板
  等价类结构化输入、不降界，已按上节论证落地（代表字母表 +
  守卫钉死）；等价类复跑仍卡 blank unwinding（9 分钟以上，
  展开乘积未动），夜雨拍板不等该轮、直接上模块化证明，已按
  「模块化证明」节落地（8 内层函数抽取 + 独立契约 harness +
  抽象外层 + 组合论证，界/断言不降）。模块化复跑
  （run 49082388191）：TLA+/CBMC 绿，mask 主 harness 绿
  （模块化生效），8 契约 6 绿，block_comment_end /
  triple_end 两契约 assertion.1 失败——断言数学上为真，
  根因是 requires 表述 `kani::assume(i + 2 <= len)` 里符号
  i 未钉界、加法在 assume 过滤前先求值，i 近 usize::MAX
  时溢出检查本身可达。已修：两 harness 先 assume(i < len)
  钉界再写 i + 2 / i + 3（口径不变，i+2≤len 蕴含 i<len），
  lib.rs 抽象版 assume 改内在溢出安全表述（减法/严格小于，
  与原加法表述全等），守卫扫描 assume/assert 符号加法
  钉死。门禁跑（run 49083660928）TLA+/CBMC/mask 与
  10/11 Kani harness 绿、nested 主 harness 21 分钟未完
  （251 万变量/2830 万子句），夜雨拍板方案1加速不等该轮：
  读提升复用（13→4）+ unwind 97 + kissat 单条 A/B，
  已按「nested 方案1加速」节落地，界/断言/契约不降。
  kissat 云端实测 A/B 失败（外部求解器每 check 重写 CNF、
  无增量复用，单 check 60-137s 更慢），已按回滚条件撤
  solver 属性，读提升与 unwind 97 保留；夜雨拍板立刻上
  方案2状态收窄 u16/i16 不等该轮，已按「nested 方案2
  加速」节落地，界/断言/契约不降。方案2云端实测
  公式 251 万→81 万变量、2830 万→734 万子句，
  nested 40 分钟仍未完，夜雨拍板方案三单步归纳
  连报告页一起推，已按「nested 方案3加速」节落地，
  界/断言/契约不降，真证明待云端门禁复跑。
  本地无 kani-verifier，
  proofs.rs 用替身在 /tmp 编译验证语法，真证明待云端门禁复跑。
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
