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

#[cfg(kani)]
mod proofs;

// ---------------------------------------------------------------------------
// 模型 1：maskSource（main.rs:92-205）
// ---------------------------------------------------------------------------

/// 等价移植 `maskSource(text: &str) -> String`：把字符串/字符字面量/行注释/块注释
/// （含 Kotlin 嵌套块注释、三引号原始字符串）的内容替换成空格，保留换行与长度。
///
/// 与原版的对应：`chars` → `input`，`out = chars.clone()` → 调用方给的 `out`
/// （先整段拷贝再 blank，与原版 clone 后 blank 一致）；`char` 比较 → `u8` 比较。
///
/// 前置条件：`out.len() == input.len()`（原版由 clone 保证）。不满足时拷贝会 panic，
/// 这是调用方契约，不是被证性质的一部分；harness 与单测都按等长构造。
///
/// 下标密集点（Kani 要覆盖的）：块注释 `j += 2`、转义 `j += 2` 都可越过 `n` 一格，
/// 靠循环条件 `j < n` 与 `blank` 内部的 `k < n` 守卫兜底；三引号搜索 `k + 2 < n`。
pub fn mask_source_model(input: &[u8], out: &mut [u8]) {
    // 原版 out = chars.clone()；展开成逐字节拷贝，避免符号长度 memcpy
    let mut copy_at = 0usize;
    while copy_at < input.len() {
        out[copy_at] = input[copy_at];
        copy_at += 1;
    }
    let chars = input;
    let n = chars.len();
    let mut i = 0usize;
    fn blank(out: &mut [u8], from: usize, to: usize) {
        let n = out.len();
        let mut k = from;
        while k < to && k < n {
            if out[k] != b'\n' {
                out[k] = b' ';
            }
            k += 1;
        }
    }
    while i < n {
        let c = chars[i];
        let next = if i + 1 < n { Some(chars[i + 1]) } else { None };
        // 行注释
        if c == b'/' && next == Some(b'/') {
            // 原版：chars[i..].iter().position(|&ch| ch == '\n').map(|p| i + p)
            let mut end: Option<usize> = None;
            let mut p = i;
            while p < n {
                if chars[p] == b'\n' {
                    end = Some(p);
                    break;
                }
                p += 1;
            }
            let stop = end.unwrap_or(n);
            blank(out, i, stop);
            i = stop;
            continue;
        }
        // 块注释（Kotlin 支持嵌套）。depth 用 i32 与原版一致：
        // 嵌套层数 ≤ n/2，长度有界时不可能溢出；无界长度下理论上 >2^31 层嵌套会溢出，
        // 那需要 >4GB 的 "/*/*/*…" 输入，属已知边界，见 README。
        if c == b'/' && next == Some(b'*') {
            let mut depth = 1i32;
            let mut j = i + 2;
            while j < n && depth > 0 {
                if chars[j] == b'/' && j + 1 < n && chars[j + 1] == b'*' {
                    depth += 1;
                    j += 2;
                } else if chars[j] == b'*' && j + 1 < n && chars[j + 1] == b'/' {
                    depth -= 1;
                    j += 2;
                } else {
                    j += 1;
                }
            }
            blank(out, i, j);
            i = j;
            continue;
        }
        // 三引号原始字符串
        if c == b'"' && i + 2 < n && chars[i + 1] == b'"' && chars[i + 2] == b'"' {
            let mut end: Option<usize> = None;
            let mut k = i + 3;
            while k + 2 < n {
                if chars[k] == b'"' && chars[k + 1] == b'"' && chars[k + 2] == b'"' {
                    end = Some(k);
                    break;
                }
                k += 1;
            }
            let stop = match end {
                Some(e) => e + 3,
                None => n,
            };
            blank(out, i, stop);
            i = stop;
            continue;
        }
        // 普通字符串（整体屏蔽，含 ${...}）
        if c == b'"' {
            let mut j = i + 1;
            while j < n {
                if chars[j] == b'\\' {
                    j += 2;
                    continue;
                }
                if chars[j] == b'"' {
                    j += 1;
                    break;
                }
                if chars[j] == b'\n' {
                    break; // 未闭合，别把整份文件吞掉
                }
                j += 1;
            }
            blank(out, i, j);
            i = j;
            continue;
        }
        // 字符字面量
        if c == b'\'' {
            let mut j = i + 1;
            while j < n {
                if chars[j] == b'\\' {
                    j += 2;
                    continue;
                }
                if chars[j] == b'\'' {
                    j += 1;
                    break;
                }
                if chars[j] == b'\n' {
                    break;
                }
                j += 1;
            }
            blank(out, i, j);
            i = j;
            continue;
        }
        i += 1;
    }
}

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
// 模型 3：checkKotlinNestedComment 扫描核心（main.rs:3015-3111）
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
/// 显式逐字节比较（starts2/starts3，语义与固定模式前缀比较全等）；
/// 三引号分支切 `bytes[index + 3..]` 靠三引号匹配保证 `index + 3 <= len`；
/// 字符串分支 `index = cursor + 1` 可越过 `len` 一至两格（转义在文件尾时 cursor 先
/// 跳到 len 再 +1），靠下一轮循环条件退出、不再切片兜底。逐行保留，不「修」。
/// 固定 2 字节模式前缀比较的显式展开（原版切片 starts_with，见文件头说明）。
fn starts2(bytes: &[u8], index: usize, first: u8, second: u8) -> bool {
    index + 1 < bytes.len() && bytes[index] == first && bytes[index + 1] == second
}

/// 固定 3 字节模式前缀比较的显式展开（原版切片 starts_with，见文件头说明）。
fn starts3(bytes: &[u8], index: usize, byte: u8) -> bool {
    index + 2 < bytes.len()
        && bytes[index] == byte
        && bytes[index + 1] == byte
        && bytes[index + 2] == byte
}

pub fn nested_comment_scan_model(bytes: &[u8]) -> NestedCommentScan {
    let mut index = 0usize;
    let mut line = 1usize;
    let mut depth = 0i64;
    let mut open_line = 0usize;
    let mut nested_reports = 0usize;
    while index < bytes.len() {
        let ch = bytes[index];
        if ch == b'\n' {
            line += 1;
            index += 1;
            continue;
        }
        if depth > 0 {
            if starts2(bytes, index, b'/', b'*') {
                nested_reports += 1;
                depth += 1;
                index += 2;
                continue;
            }
            if starts2(bytes, index, b'*', b'/') {
                depth -= 1;
                index += 2;
                continue;
            }
            index += 1;
            continue;
        }
        if starts2(bytes, index, b'/', b'/') {
            // 原版：bytes[index..].iter().position(|b| *b == b'\n').map(|o| index + o)
            let mut end: Option<usize> = None;
            let mut p = index;
            while p < bytes.len() {
                if bytes[p] == b'\n' {
                    end = Some(p);
                    break;
                }
                p += 1;
            }
            index = match end {
                Some(end) => end,
                None => bytes.len(),
            };
            continue;
        }
        if starts2(bytes, index, b'/', b'*') {
            depth = 1;
            open_line = line;
            index += 2;
            continue;
        }
        if starts3(bytes, index, b'"') {
            // 原版：bytes[index + 3..].windows(3).position(|w| w == b"\"\"\"")
            //       .map(|offset| index + 3 + offset)
            // 展开成显式循环；注意原版 windows 要求剩余 ≥3 才有窗口，
            // 即闭合三引号必须完整落在界内，循环条件 k + 2 < len 与之等价。
            let mut end: Option<usize> = None;
            let mut k = index + 3;
            while k + 2 < bytes.len() {
                if bytes[k] == b'"' && bytes[k + 1] == b'"' && bytes[k + 2] == b'"' {
                    end = Some(k);
                    break;
                }
                k += 1;
            }
            let segment_end = match end {
                Some(end) => end + 3,
                None => bytes.len(),
            };
            // 原版：line += bytes[index..segment_end].iter().filter(|b| **b == b'\n').count()
            let mut p = index;
            while p < segment_end {
                if bytes[p] == b'\n' {
                    line += 1;
                }
                p += 1;
            }
            index = segment_end;
            continue;
        }
        if ch == b'"' || ch == b'\'' {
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
            index = cursor + 1;
            continue;
        }
        index += 1;
    }
    NestedCommentScan {
        depth,
        line,
        open_line,
        nested_reports,
    }
}
