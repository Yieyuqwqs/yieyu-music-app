//! selfcheck-rs 纯文本扫描逻辑的等价小模型，供 Kani 证明「吃畸形源码不崩」。
//!
//! 来源：`scripts/selfcheck-rs/src/main.rs` @ HEAD `1f8febe8f8f3df67473d93f3ad3ec16d57b586c3`
//! （5376 行单文件版）。本 crate 不 import 它——它没有 lib 目标，拆库又会与正在进行的
//! main.rs 优化冲突——所以这里把三个下标密集的纯函数逐行等价移植成字节版小函数，
//! proof harness 在 `src/proofs.rs`（`#[cfg(kani)]`），普通单测在 `tests/invariants.rs`。
//!
//! ## 等价性边界（先说清，免得把证明读过头）
//!
//! - 证明对象是**本文件里的模型**，不是 main.rs 原函数本身。模型与原函数的对应关系靠
//!   逐行移植 + 单测期望值维持，存在漂移风险，见 README 的「漂移风险」一节。
//! - `maskSource` 原版按 `char` 下标扫，模型按字节扫。定界符全是 ASCII，ASCII 输入上
//!   两者逐字节等价；非 ASCII 字符在原版是一个 char（屏蔽后变一个空格），在模型里是
//!   多个字节（逐字节屏蔽），所以含多字节字符的字符串/注释内部，输出长度语义不同。
//!   但「不越界/不溢出」的下标守卫形状完全相同，这正是要证的性质。
//! - `checkKotlinNestedComment` 与 `bodyOf` 原版本来就按字节扫，模型只去掉
//!   `Problem` 构造与 `&str` 切片，返回计数/区间，下标算术逐行保留。
//! - 迭代器搜索（`iter().position(...)`、`windows(3).position(...)`、计数 filter）
//!   在模型里展开成显式循环：结果与边界相同，但 Kani 对符号长度切片上的迭代器
//!   适配器展开极易爆炸。展开处均有注释标明原写法。
//! - 切片前缀比较（原版 `bytes[index..]` 后接 starts_with 固定 2/3 字节模式）
//!   与整段拷贝在模型里展开成显式逐字节比较/拷贝循环：固定模式下语义全等，
//!   但切片比较编译成 memcmp、整段拷贝编译成 memcpy，符号下标+符号长度会让
//!   求解器展开 libc 比较循环（云端实测 22 分钟未完，卡在 memcmp unwinding）。
//!   展开后长度界与断言不变，证明口径不降。
//! - 模块化证明：11 个内层循环抽成 8 个函数（字符串/字符字面量同形合并
//!   `quoted_end`）。真实版 `*_real` 保留逐行等价实现，独立 harness 证其
//!   弱契约（范围 + 推进性，见 proofs.rs 与 README「模块化证明」）；抽象版
//!   `*_abstract` 同签名、nondet + assume 弱契约，仅 `#[cfg(kani)]`，供主
//!   harness 替代内联展开，拆掉外层×内层的乘积展开。外层控制流用宏以
//!   内层函数名为参数双实例化（真实版供单测、抽象版供主 harness），单一
//!   源码防漂移。不用 Kani 官方 function contracts（0.68 实验特性）。
//!   `blank`/`copy_out` 抽象版为 no-op：主 harness 从 out == input 起步，
//!   组合靠 README 的归纳引理 P(k)，不是偷工。

#[cfg(kani)]
mod proofs;

// ---------------------------------------------------------------------------
// 内层函数真实版：逐行等价实现，独立 harness 证弱契约
// ---------------------------------------------------------------------------

/// 整段拷贝（原版 `out = chars.clone()`，展开成逐字节拷贝避免符号长度 memcpy）。
/// requires：`out.len() == input.len()`（原版由 clone 保证）。
/// ensures：∀k `out[k] == input[k]`。
pub(crate) fn copy_out_real(input: &[u8], out: &mut [u8]) {
    let mut copy_at = 0usize;
    while copy_at < input.len() {
        out[copy_at] = input[copy_at];
        copy_at += 1;
    }
}

/// 把 `[from, to)` 内非换行字节替换成空格，越界部分靠 `k < n` 守卫截断。
/// requires：无（任意 from/to，内部守卫）。
/// ensures：`[from, min(to, n))` 内非换行→空格，其余位置不变。
pub(crate) fn blank_real(out: &mut [u8], from: usize, to: usize) {
    let n = out.len();
    let mut k = from;
    while k < to && k < n {
        if out[k] != b'\n' {
            out[k] = b' ';
        }
        k += 1;
    }
}

/// 行注释找换行（原版 `bytes[from..].iter().position(|b| *b == b'\n')`）。
/// requires：`from <= bytes.len()`。
/// ensures：`from <= stop <= n ∧ (stop == n ∨ bytes[stop] == '\n')`。
pub(crate) fn find_newline_real(bytes: &[u8], from: usize) -> usize {
    let mut p = from;
    while p < bytes.len() && bytes[p] != b'\n' {
        p += 1;
    }
    p
}

/// 块注释扫描（Kotlin 嵌套，depth i32 与原版一致：嵌套层数 ≤ n/2，
/// 界内不溢出；>2^31 层需 >4GB 输入，属已知边界，见 README）。
/// requires：`i + 2 <= bytes.len()`（调用点 `next == Some(b'*')` 保证）。
/// ensures：`i + 2 <= j <= n + 1`（`j += 2` 可越过尾部一格）。
pub(crate) fn block_comment_end_real(bytes: &[u8], i: usize) -> usize {
    let n = bytes.len();
    let mut depth = 1i32;
    let mut j = i + 2;
    while j < n && depth > 0 {
        if bytes[j] == b'/' && j + 1 < n && bytes[j + 1] == b'*' {
            depth += 1;
            j += 2;
        } else if bytes[j] == b'*' && j + 1 < n && bytes[j + 1] == b'/' {
            depth -= 1;
            j += 2;
        } else {
            j += 1;
        }
    }
    j
}

/// 三引号原始字符串搜索（原版 `bytes[i + 3..].windows(3).position(...)`，
/// 闭合三引号必须完整落在界内，循环条件 `k + 2 < n` 与之等价）。
/// requires：`i + 3 <= bytes.len()`（调用点三引号匹配保证）。
/// ensures：`i + 3 <= stop <= n`（闭合时 stop = 闭合处 + 3，未闭合 stop = n）。
pub(crate) fn triple_end_real(bytes: &[u8], i: usize) -> usize {
    let n = bytes.len();
    let mut k = i + 3;
    while k + 2 < n {
        if bytes[k] == b'"' && bytes[k + 1] == b'"' && bytes[k + 2] == b'"' {
            return k + 3;
        }
        k += 1;
    }
    n
}

/// 普通字符串/字符字面量扫描（两分支同形，quote 区分）。
/// requires：`i < bytes.len() ∧ quote ∈ {'"', '\''}`。
/// ensures：`i + 1 <= j <= n + 1`（尾部转义 `j += 2` 可越过尾部一格；
/// 未闭合遇换行停在换行处，不吞整份文件）。
pub(crate) fn quoted_end_real(bytes: &[u8], i: usize, quote: u8) -> usize {
    let n = bytes.len();
    let mut j = i + 1;
    while j < n {
        if bytes[j] == b'\\' {
            j += 2;
            continue;
        }
        if bytes[j] == quote {
            j += 1;
            break;
        }
        if bytes[j] == b'\n' {
            break;
        }
        j += 1;
    }
    j
}

/// 段内换行计数（原版 `bytes[from..to].iter().filter(|b| **b == b'\n').count()`）。
/// requires：`from <= to <= bytes.len()`。
/// ensures：`c <= to - from`。
pub(crate) fn count_newlines_real(bytes: &[u8], from: usize, to: usize) -> usize {
    let mut c = 0usize;
    let mut p = from;
    while p < to {
        if bytes[p] == b'\n' {
            c += 1;
        }
        p += 1;
    }
    c
}

/// nested 字符串分支 cursor 扫描（与 mask 的 quoted_end 形状不同，逐行保留：
/// 转义只多跳一格、换行检查在转义跳格之后）。
/// requires：`index < bytes.len() ∧ ch ∈ {'"', '\''}`。
/// ensures：`index + 1 <= cursor <= n + 1`（调用点再 `index = cursor + 1`
/// 可越过 len 一至两格，靠下一轮循环条件退出兜底）。
pub(crate) fn nested_string_cursor_real(bytes: &[u8], index: usize, ch: u8) -> usize {
    let mut cursor = index + 1;
    while cursor < bytes.len() && bytes[cursor] != ch {
        if bytes[cursor] == b'\\' {
            cursor += 1;
        }
        if cursor < bytes.len() && bytes[cursor] == b'\n' {
            break;
        }
        cursor += 1;
    }
    cursor
}

// ---------------------------------------------------------------------------
// 内层函数抽象版（仅 Kani）：同签名，nondet + assume 弱契约。
// 主 harness 用它们替代内联展开；契约的真实性由独立 harness 对真实版证明，
// 组合论证见 README「模块化证明」。推进性下界不可省——它是主 harness
// unwind 有界与真实执行终止的根据。
// ---------------------------------------------------------------------------

/// no-op：主 harness 从 out == input 起步，copy 后 P(k) 成立
/// （见 README 归纳引理）；真实拷贝的契约由 copy_out_contract 证明。
#[cfg(kani)]
pub(crate) fn copy_out_abstract(_input: &[u8], _out: &mut [u8]) {}

/// no-op：P(k) 的一个模型。真实 blank 只把范围内非换行写成空格、
/// 保持 P(k)，引理覆盖全部真实写效果（见 README）。
#[cfg(kani)]
pub(crate) fn blank_abstract(_out: &mut [u8], _from: usize, _to: usize) {}

#[cfg(kani)]
pub(crate) fn find_newline_abstract(bytes: &[u8], from: usize) -> usize {
    let stop: usize = kani::any();
    kani::assume(from <= stop && stop <= bytes.len()
        && (stop == bytes.len() || bytes[stop] == b'\n'));
    stop
}

#[cfg(kani)]
pub(crate) fn block_comment_end_abstract(bytes: &[u8], i: usize) -> usize {
    let j: usize = kani::any();
    // 内在溢出安全表述：i + 2 <= j 与 i <= j && j - i >= 2 全等，
    // 后者不依赖调用方把 i 钉在界内（符号加法在 assume 过滤前
    // 先求值，见 proofs.rs block_comment_end_contract 注释）。
    kani::assume(i <= j && j - i >= 2 && j <= bytes.len() + 1);
    j
}

#[cfg(kani)]
pub(crate) fn triple_end_abstract(bytes: &[u8], i: usize) -> usize {
    let stop: usize = kani::any();
    kani::assume(i <= stop && stop - i >= 3 && stop <= bytes.len());
    stop
}

#[cfg(kani)]
pub(crate) fn quoted_end_abstract(bytes: &[u8], i: usize, _quote: u8) -> usize {
    let j: usize = kani::any();
    kani::assume(i < j && j <= bytes.len() + 1);
    j
}

#[cfg(kani)]
pub(crate) fn count_newlines_abstract(_bytes: &[u8], from: usize, to: usize) -> usize {
    let c: usize = kani::any();
    kani::assume(c <= to - from);
    c
}

#[cfg(kani)]
pub(crate) fn nested_string_cursor_abstract(bytes: &[u8], index: usize, _ch: u8) -> usize {
    let cursor: usize = kani::any();
    kani::assume(index < cursor && cursor <= bytes.len() + 1);
    cursor
}

// ---------------------------------------------------------------------------
// nested 收窄内层（方案2）：真实版包装供差分 fuzz 钉等价，抽象版供
// 主 harness。状态与契约返回收窄 u16，界内上界远小于 65535
// （index≤98、line≤97、reports≤48，见 README「nested 方案2」），
// 收窄算术与 64 位逐值相同。真实版与独立契约 harness 原类型不动，
// mask 侧抽象版（usize）不动——收窄只动 nested 抽象外层这一条慢路。
// ---------------------------------------------------------------------------

pub(crate) fn find_newline_narrow_real(bytes: &[u8], from: u16) -> u16 {
    find_newline_real(bytes, from as usize) as u16
}

pub(crate) fn triple_end_narrow_real(bytes: &[u8], i: u16) -> u16 {
    triple_end_real(bytes, i as usize) as u16
}

pub(crate) fn count_newlines_narrow_real(bytes: &[u8], from: u16, to: u16) -> u16 {
    count_newlines_real(bytes, from as usize, to as usize) as u16
}

pub(crate) fn nested_string_cursor_narrow_real(bytes: &[u8], index: u16, ch: u8) -> u16 {
    nested_string_cursor_real(bytes, index as usize, ch) as u16
}

/// 收窄抽象契约与 usize 版弱契约逐条对应，只是 nondet 返回与
/// assume 比较都在 u16 域：bytes.len()<=96 由抽象外层包装
/// assume 钉死（nested_comment_scan_abstract），len as u16
/// 不截断、len as u16 + 1 不溢出。stop 转 usize 读字节时
/// stop<=len 保证在界内。
#[cfg(kani)]
pub(crate) fn find_newline_abstract_narrow(bytes: &[u8], from: u16) -> u16 {
    let stop: u16 = kani::any();
    kani::assume(from <= stop && stop <= bytes.len() as u16
        && (stop as usize == bytes.len() || bytes[stop as usize] == b'\n'));
    stop
}

#[cfg(kani)]
pub(crate) fn triple_end_abstract_narrow(bytes: &[u8], i: u16) -> u16 {
    let stop: u16 = kani::any();
    kani::assume(i <= stop && stop - i >= 3 && stop <= bytes.len() as u16);
    stop
}

#[cfg(kani)]
pub(crate) fn count_newlines_abstract_narrow(_bytes: &[u8], from: u16, to: u16) -> u16 {
    let c: u16 = kani::any();
    kani::assume(c <= to - from);
    c
}

#[cfg(kani)]
pub(crate) fn nested_string_cursor_abstract_narrow(
    bytes: &[u8],
    index: u16,
    _ch: u8,
) -> u16 {
    let cursor: u16 = kani::any();
    kani::assume(index < cursor && cursor <= bytes.len() as u16 + 1);
    cursor
}

// ---------------------------------------------------------------------------
// 模型 1：maskSource（main.rs:92-205）外层控制流，宏双实例化
// ---------------------------------------------------------------------------

/// 等价移植 `maskSource(text: &str) -> String`：把字符串/字符字面量/行注释/块注释
/// （含 Kotlin 嵌套块注释、三引号原始字符串）的内容替换成空格，保留换行与长度。
///
/// 与原版的对应：`chars` → `input`，`out = chars.clone()` → 调用方给的 `out`
/// （先整段拷贝再 blank，与原版 clone 后 blank 一致）；`char` 比较 → `u8` 比较。
///
/// 前置条件：`out.len() == input.len()`（原版由 clone 保证）。不满足时拷贝会 panic，
/// 这是调用方契约，不是被证性质的一部分；harness 与单测都按等长构造。
/// 抽象版另要求调用前 out == input（主 harness 构造保证，见 README 引理）。
///
/// 下标密集点（Kani 要覆盖的）：块注释 `j += 2`、转义 `j += 2` 都可越过 `n` 一格，
/// 靠循环条件 `j < n` 与 `blank` 内部的 `k < n` 守卫兜底；三引号搜索 `k + 2 < n`。
/// 外层不直接写 out（只经 copy/blank 调用），归纳引理 P(k) 才成立，守卫钉死。
macro_rules! mask_source_impl {
    ($vis:vis $name:ident, $copy:ident, $blank:ident, $find:ident,
     $block:ident, $triple:ident, $quoted:ident) => {
        $vis fn $name(input: &[u8], out: &mut [u8]) {
            $copy(input, out);
            let chars = input;
            let n = chars.len();
            let mut i = 0usize;
            while i < n {
                let c = chars[i];
                let next = if i + 1 < n { Some(chars[i + 1]) } else { None };
                // 行注释：stop > i（stop == i 时 bytes[stop] 是 '/' 不是换行，
                // 或 stop == n > i），推进性由 find_newline 契约保证
                if c == b'/' && next == Some(b'/') {
                    let stop = $find(chars, i);
                    $blank(out, i, stop);
                    i = stop;
                    continue;
                }
                // 块注释（Kotlin 支持嵌套）
                if c == b'/' && next == Some(b'*') {
                    let j = $block(chars, i);
                    $blank(out, i, j);
                    i = j;
                    continue;
                }
                // 三引号原始字符串
                if c == b'"' && i + 2 < n && chars[i + 1] == b'"' && chars[i + 2] == b'"' {
                    let stop = $triple(chars, i);
                    $blank(out, i, stop);
                    i = stop;
                    continue;
                }
                // 普通字符串（整体屏蔽，含 ${...}）与字符字面量同形
                if c == b'"' || c == b'\'' {
                    let j = $quoted(chars, i, c);
                    $blank(out, i, j);
                    i = j;
                    continue;
                }
                i += 1;
            }
        }
    };
}

mask_source_impl!(
    pub mask_source_model,
    copy_out_real, blank_real, find_newline_real,
    block_comment_end_real, triple_end_real, quoted_end_real
);

#[cfg(kani)]
mask_source_impl!(
    pub(crate) mask_source_abstract,
    copy_out_abstract, blank_abstract, find_newline_abstract,
    block_comment_end_abstract, triple_end_abstract, quoted_end_abstract
);

// ---------------------------------------------------------------------------
// 模型 2：bodyOf（main.rs:3747-3762）
// ---------------------------------------------------------------------------

/// 等价移植 `bodyOf(text: &str, braceAt: usize) -> &str` 的下标算术：
/// 从 `brace_at` 起数大括号深度，深度归零处（闭合 `}` 的下一格）为终点；
/// 数不到归零则终点为 `bytes.len()`。返回 `(brace_at, end)`，原版返回
/// `&text[brace_at..end]`。
///
/// 前置条件（原版靠调用方保证，模型 harness 用 `kani::assume` 显式写出）：
/// `brace_at <= bytes.len()`。原版四个调用点（main.rs:3803/3814/3840/3854）的
/// `brace` 都来自 `text[hit.start()..].find('{')`，天然在界内且落在 ASCII `{`
/// 的 char 边界上；原版切片还额外要求 char 边界，字节模型不建模这一条——
/// `end` 或是 `len`、或是 ASCII `}` 的下一格，`brace_at` 是边界则 `end` 也是。
/// 若 `brace_at > len`，原版在 `&text[braceAt..]` 处 panic，模型不复刻这个 panic，
/// 只把契约写明。
///
/// 语义怪癖（逐行保留，单测钉住）：深度从 0 起、只在 `}` 分支查归零，所以
/// `brace_at` 不指向 `{` 时（如指向 `}`）深度先变 -1，之后再遇到 `{` 回到 0
/// 也不返回，最终扫到尾。
pub fn body_range_model(bytes: &[u8], brace_at: usize) -> (usize, usize) {
    let mut depth = 0i64;
    for i in brace_at..bytes.len() {
        let ch = bytes[i];
        if ch == b'{' {
            depth += 1;
        } else if ch == b'}' {
            depth -= 1;
            if depth == 0 {
                return (brace_at, i + 1);
            }
        }
    }
    (brace_at, bytes.len())
}

// ---------------------------------------------------------------------------
// 模型 3：checkKotlinNestedComment 扫描核心（main.rs:3015-3111）外层，宏双实例化
// ---------------------------------------------------------------------------

/// `checkKotlinNestedComment` 去掉路径判断与 `Problem` 构造后的扫描结果。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NestedCommentScan {
    /// 扫完时未闭合的块注释嵌套深度（原版 `depth != 0` 时报「块注释没有闭合」）。
    pub depth: i64,
    /// 扫完时的行号（从 1 起）。
    pub line: usize,
    /// 当前未闭合块注释的起始行（原版 `openLine`；无未闭合时为最后一次的值或 0）。
    pub open_line: usize,
    /// 「块注释里又出现 /*」的报告次数（原版每处 push 一个 Problem）。
    pub nested_reports: usize,
}

/// 等价移植 `checkKotlinNestedComment(path, original)` 中 `.kt/.kts` 判断之后的
/// 字节扫描核心。原版注释已说明按字节扫的理由（判据全 ASCII），模型与原版同为字节版，
/// 这是三个模型里等价性最强的一个。
///
/// 下标密集点：原版切片前缀比较靠循环条件 `index < len` 守卫，模型展开成
/// 显式逐字节比较（语义与固定模式前缀比较全等）；
/// 三引号分支切 `bytes[index + 3..]` 靠三引号匹配保证 `index + 3 <= len`；
/// 字符串分支 `index = cursor + 1` 可越过 `len` 一至两格（转义在文件尾时 cursor 先
/// 跳到 len 再 +1），靠下一轮循环条件退出、不再切片兜底。逐行保留，不「修」。
///
/// 读提升（方案1加速，真实版/抽象版宏双实例化同改，单一源码防漂移）：
/// 每轮开头只读 b0/b1/b2 三次、index+1/index+2 只算一次，四个前缀
/// 比较全部复用提升字节。此前每轮最多 13 次符号下标读数组（每次是
/// 96 选 1 mux + 64 位下标比较），是 nested 公式 251 万变量/2830 万
/// 子句的第一大头（门禁跑 run 49083660928 求解 21 分钟未完）。
/// b1/b2 越界时取哑值 0，靠 next/next2 < len 守卫不误判，与原
/// starts2/starts3 的长度守卫逐字等价。find_newline 抽象 assume 里
/// bytes[stop] 那次读保留：stop 是 nondet 契约返回、与本轮 index
/// 无关，复用不了 b0/b1/b2；读次数 13→4 即含它在内。
///
/// 状态收窄（方案2，宏参数化状态类型，单一源码三实例化）：
/// 真实版 usize/i64 原样；收窄版 index/line/open_line/
/// nested_reports 用 u16、depth 用 i16（保留符号，depth>=0
/// 断言仍有意义，不用无符号偷掉性质）。界内（len<=96）上界
/// index≤98、line≤97、open_line≤line、reports≤48、
/// depth∈[0,48]，远小于 u16/i16 上限，收窄加减/比较与
/// 64 位逐值相同，终态 as i64/usize 转回无损。收窄真实版
/// 供差分 fuzz 钉等价，收窄抽象版供主 harness（包装入口
/// assume bytes.len()<=96 钉抽象域，len as u16 不截断）。
/// i16 depth 转换口径：初值 0、每嵌套 +1、每闭合 -1、
/// 开注释置 1，与 i64 版同运算，界内不溢出，终态 as i64
/// 符号扩展无损。
/// nested 扫描单步状态（方案3单步归纳）：外层循环体抽成
/// 单步函数，扫描 = 初始状态反复单步到 index>=len。
/// 真实版 usize/i64、收窄版 u16/i16，宏参数化状态类型，
/// 单一源码三实例化防漂移（真实/收窄真实/收窄抽象）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NestedStepState<I, D> {
    pub index: I,
    pub line: I,
    pub depth: D,
    pub open_line: I,
    pub nested_reports: I,
}

/// 单步转移：前置 index < len（扫描循环条件 / 归纳 harness
/// assume 保证）。分支顺序与原循环体逐字相同，读提升
/// b0/b1/b2 复用（方案1），只是 continue 改为返回新状态。
macro_rules! nested_step_impl {
    ($vis:vis $name:ident, $find:ident, $triple:ident, $count:ident,
     $cursor:ident, $idx:ty, $depth:ty) => {
        $vis fn $name(
            bytes: &[u8],
            mut state: NestedStepState<$idx, $depth>,
        ) -> NestedStepState<$idx, $depth> {
            let len = bytes.len() as $idx;
            let index = state.index;
            let b0 = bytes[index as usize];
            let next = index + 1;
            let next2 = index + 2;
            let b1 = bytes.get(next as usize).copied().unwrap_or(0);
            let b2 = bytes.get(next2 as usize).copied().unwrap_or(0);
            let slash_slash = next < len && b0 == b'/' && b1 == b'/';
            let slash_star = next < len && b0 == b'/' && b1 == b'*';
            let star_slash = next < len && b0 == b'*' && b1 == b'/';
            let triple_quote = next2 < len && b0 == b'"' && b1 == b'"' && b2 == b'"';
            if b0 == b'\n' {
                state.line += 1;
                state.index = next;
            } else if state.depth > 0 {
                if slash_star {
                    state.nested_reports += 1;
                    state.depth += 1;
                    state.index = next2;
                } else if star_slash {
                    state.depth -= 1;
                    state.index = next2;
                } else {
                    state.index = next;
                }
            } else if slash_slash {
                state.index = $find(bytes, index);
            } else if slash_star {
                state.depth = 1;
                state.open_line = state.line;
                state.index = next2;
            } else if triple_quote {
                let segment_end = $triple(bytes, index);
                state.line += $count(bytes, index, segment_end);
                state.index = segment_end;
            } else if b0 == b'"' || b0 == b'\'' {
                state.index = $cursor(bytes, index, b0) + 1;
            } else {
                state.index = next;
            }
            state
        }
    };
}

nested_step_impl!(
    pub(crate) nested_step_real,
    find_newline_real, triple_end_real, count_newlines_real,
    nested_string_cursor_real, usize, i64
);

nested_step_impl!(
    pub(crate) nested_step_narrow_real,
    find_newline_narrow_real, triple_end_narrow_real, count_newlines_narrow_real,
    nested_string_cursor_narrow_real, u16, i16
);

#[cfg(kani)]
nested_step_impl!(
    pub(crate) nested_step_abstract_narrow,
    find_newline_abstract_narrow, triple_end_abstract_narrow, count_newlines_abstract_narrow,
    nested_string_cursor_abstract_narrow, u16, i16
);

/// 扫描 = 初始状态（index 0、line 1、depth 0、open_line 0、
/// reports 0）反复单步到 index>=len，终态转回 i64/usize。
macro_rules! nested_comment_scan_impl {
    ($vis:vis $name:ident, $step:ident, $idx:ty, $depth:ty) => {
        $vis fn $name(bytes: &[u8]) -> NestedCommentScan {
            let len = bytes.len() as $idx;
            let mut state = NestedStepState::<$idx, $depth> {
                index: 0,
                line: 1,
                depth: 0,
                open_line: 0,
                nested_reports: 0,
            };
            while state.index < len {
                state = $step(bytes, state);
            }
            NestedCommentScan {
                depth: state.depth as i64,
                line: state.line as usize,
                open_line: state.open_line as usize,
                nested_reports: state.nested_reports as usize,
            }
        }
    };
}

nested_comment_scan_impl!(
    pub nested_comment_scan_model,
    nested_step_real, usize, i64
);

/// 收窄真实版：差分 fuzz 与真实版逐例对照钉 u16/i16 等价
/// （界内 len<=96，见 README「nested 方案2」上界论证）。
nested_comment_scan_impl!(
    pub(crate) nested_comment_scan_narrow_real,
    nested_step_narrow_real, u16, i16
);

#[cfg(kani)]
nested_comment_scan_impl!(
    pub(crate) nested_comment_scan_abstract_narrow,
    nested_step_abstract_narrow, u16, i16
);

/// nested 抽象外层入口：assume 钉抽象域 bytes.len()<=96
/// （主 harness 界本就是 96，证明声明是界内结论），收窄
/// 状态与契约返回的 u16 转换在此域内不截断、不溢出。
/// 方案3后主 harness 改单步归纳直接调
/// nested_step_abstract_narrow，本入口保留作全展开组合
/// 参照（归纳组合论证的对象就是它展开的循环）。
#[cfg(kani)]
pub(crate) fn nested_comment_scan_abstract(bytes: &[u8]) -> NestedCommentScan {
    kani::assume(bytes.len() <= 96);
    nested_comment_scan_abstract_narrow(bytes)
}

// ---------------------------------------------------------------------------
// 内层函数单测：期望值手推 + 差分 fuzz 钉抽函数等价
// ---------------------------------------------------------------------------

#[cfg(test)]
mod inner_tests {
    use super::*;

    #[test]
    fn inner_functions_hand_derived() {
        let mut out = [0u8; 5];
        copy_out_real(b"ab\ncd", &mut out);
        assert_eq!(&out, b"ab\ncd");
        blank_real(&mut out, 1, 99);
        assert_eq!(&out, b"a \n  ");
        blank_real(&mut out, 4, 2);
        assert_eq!(&out, b"a \n  ");

        assert_eq!(find_newline_real(b"ab\ncd", 0), 2);
        assert_eq!(find_newline_real(b"abcd", 1), 4);
        assert_eq!(find_newline_real(b"ab\n", 3), 3);

        assert_eq!(block_comment_end_real(b"/* x */ y", 0), 7);
        assert_eq!(block_comment_end_real(b"/* /* */ */", 0), 11);
        assert_eq!(block_comment_end_real(b"/* x", 0), 4);
        assert_eq!(block_comment_end_real(b"/*/", 0), 3);

        assert_eq!(triple_end_real(b"\"\"\"ab\"\"\"c", 0), 8);
        assert_eq!(triple_end_real(b"\"\"\"ab", 0), 5);
        assert_eq!(triple_end_real(b"\"\"\"\"\"\"", 0), 6);

        assert_eq!(quoted_end_real(b"\"a\\\"b\" c", 0, b'"'), 6);
        assert_eq!(quoted_end_real(b"\"abc\ndef", 0, b'"'), 4);
        assert_eq!(quoted_end_real(b"'\\'' x", 0, b'\''), 4);
        assert_eq!(quoted_end_real(b"\"\\", 0, b'"'), 3);

        assert_eq!(count_newlines_real(b"a\nb\nc", 0, 5), 2);
        assert_eq!(count_newlines_real(b"a\nb", 2, 2), 0);

        assert_eq!(nested_string_cursor_real(b"\"ab\" x", 0, b'"'), 3);
        assert_eq!(nested_string_cursor_real(b"\"a\\\"b\"", 0, b'"'), 5);
        assert_eq!(nested_string_cursor_real(b"\"ab\ncd", 0, b'"'), 3);
        // 尾部转义：cursor 跳到 n 后再 +1，越过尾部一格（契约上界 n + 1）
        assert_eq!(nested_string_cursor_real(b"\"\\", 0, b'"'), 3);
    }

    struct Lcg(u64);

    impl Lcg {
        fn next(&mut self) -> u64 {
            self.0 = self
                .0
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            self.0 >> 33
        }
    }

    /// 差分 fuzz：内层函数与朴素参照实现逐例对照，钉抽函数不改语义；
    /// 同时断言弱契约的 ensures 在任意畸形输入上成立（经验证据，非证明）。
    #[test]
    fn inner_functions_differential_fuzz() {
        const ALPHABET: &[u8] = b"/*\"'\\ab \n";
        let mut rng = Lcg(0x243f6a8885a308d3);
        for _ in 0..4000 {
            let len = (rng.next() % 65) as usize;
            let input: Vec<u8> = (0..len)
                .map(|_| ALPHABET[(rng.next() as usize) % ALPHABET.len()])
                .collect();
            let n = input.len();

            let mut out = vec![0u8; n];
            copy_out_real(&input, &mut out);
            assert_eq!(out, input);
            let from = (rng.next() as usize) % (n + 2);
            let to = (rng.next() as usize) % (n + 2);
            let mut blanked = input.clone();
            blank_real(&mut blanked, from, to);
            for k in 0..n {
                let want = match (k >= from && k < to, input[k]) {
                    (true, b'\n') => b'\n',
                    (true, _) => b' ',
                    (false, b) => b,
                };
                assert_eq!(blanked[k], want);
            }

            let start = (rng.next() as usize) % (n + 1);
            let stop = find_newline_real(&input, start);
            assert!(start <= stop && stop <= n);
            assert!(stop == n || input[stop] == b'\n');
            assert!(input[start..stop].iter().all(|&b| b != b'\n'));

            let c = count_newlines_real(&input, start, n);
            assert_eq!(
                c,
                input[start..n].iter().filter(|&&b| b == b'\n').count()
            );
            assert!(c <= n - start);
        }
        // 定界符前缀输入：block/triple/quoted/cursor 的 requires 由构造满足
        for _ in 0..4000 {
            let tail_len = (rng.next() % 61) as usize;
            let tail: Vec<u8> = (0..tail_len)
                .map(|_| ALPHABET[(rng.next() as usize) % ALPHABET.len()])
                .collect();
            let mut block = b"/*".to_vec();
            block.extend_from_slice(&tail);
            let j = block_comment_end_real(&block, 0);
            assert!(2 <= j && j <= block.len() + 1);

            let mut triple = b"\"\"\"".to_vec();
            triple.extend_from_slice(&tail);
            let stop = triple_end_real(&triple, 0);
            assert!(3 <= stop && stop <= triple.len());

            for quote in [b'"', b'\''] {
                let mut quoted = vec![quote];
                quoted.extend_from_slice(&tail);
                let j = quoted_end_real(&quoted, 0, quote);
                assert!(1 <= j && j <= quoted.len() + 1);
                let cursor = nested_string_cursor_real(&quoted, 0, quote);
                assert!(1 <= cursor && cursor <= quoted.len() + 1);
            }
        }
    }

    /// 差分 fuzz：收窄版（u16/i16 状态 + 收窄真实内层）与
    /// 真实版（usize/i64）在界内 len<=96 逐例全等，钉方案2
    /// 收窄算术等价（可测部分；抽象 nondet 版靠契约组合
    /// 论证，见 README）。同时断言上界论证的数值界。
    #[test]
    fn nested_narrow_differential_fuzz() {
        const ALPHABET: &[u8] = b"/*\"'\\ab \n";
        let mut rng = Lcg(0x9e3779b97f4a7c15);
        for _ in 0..8000 {
            let len = (rng.next() % 97) as usize;
            let input: Vec<u8> = (0..len)
                .map(|_| ALPHABET[(rng.next() as usize) % ALPHABET.len()])
                .collect();
            let want = nested_comment_scan_model(&input);
            let got = nested_comment_scan_narrow_real(&input);
            assert_eq!(got, want);
            assert!(want.depth >= 0 && want.depth <= 48);
            assert!(want.line >= 1 && want.line <= 97);
            assert!(want.open_line <= want.line);
            assert!(want.nested_reports <= 48);
        }
        // 极端嵌套：48 层 /* 恰占满 96 字节，depth 上界取等
        let deep = b"/*".repeat(48);
        assert_eq!(nested_comment_scan_narrow_real(&deep).depth, 48);
        assert_eq!(
            nested_comment_scan_narrow_real(&deep),
            nested_comment_scan_model(&deep)
        );
        // 极端报告：深度内反复 /* 触发 nested_reports
        let mut reports = b"/*".to_vec();
        reports.extend_from_slice(&b"/*".repeat(47));
        assert_eq!(
            nested_comment_scan_narrow_real(&reports),
            nested_comment_scan_model(&reports)
        );
    }

    /// 差分 fuzz：单步抽取等价（方案3）。收窄单步从初始
    /// 状态反复迭代到 index>=len，终态与扫描模型逐例全等；
    /// 每步断言归纳不变式（proofs.rs nested_invariant
    /// 同口径）与 index 严格推进——可测部分的经验证据，
    /// 抽象 nondet 单步靠契约 + 归纳组合论证传递。
    #[test]
    fn nested_step_differential_fuzz() {
        const ALPHABET: &[u8] = b"/*\"'\\ab \n";
        let mut rng = Lcg(0x51ab3c9d77e1f204);
        for _ in 0..8000 {
            let len = (rng.next() % 97) as usize;
            let input: Vec<u8> = (0..len)
                .map(|_| ALPHABET[(rng.next() as usize) % ALPHABET.len()])
                .collect();
            let mut state = NestedStepState::<u16, i16> {
                index: 0,
                line: 1,
                depth: 0,
                open_line: 0,
                nested_reports: 0,
            };
            let n = len as i32;
            let invariant = |st: NestedStepState<u16, i16>| {
                (st.index as i32) <= n + 2
                    && st.line >= 1
                    && (st.line as i32) <= n + 1
                    && (st.line as i32) <= (st.index as i32) + 1
                    && st.depth >= 0
                    && 2 * (st.depth as i32) <= (st.index as i32)
                    && st.open_line <= st.line
                    && (st.depth == 0 || st.open_line >= 1)
                    && 2 * (st.nested_reports as i32) <= (st.index as i32)
                    && (st.nested_reports as i32) <= n
            };
            assert!(invariant(state));
            while (state.index as usize) < len {
                let next = nested_step_narrow_real(&input, state);
                assert!(next.index > state.index);
                assert!(invariant(next));
                state = next;
            }
            let want = nested_comment_scan_model(&input);
            assert_eq!(state.depth as i64, want.depth);
            assert_eq!(state.line as usize, want.line);
            assert_eq!(state.open_line as usize, want.open_line);
            assert_eq!(state.nested_reports as usize, want.nested_reports);
        }
    }
}
