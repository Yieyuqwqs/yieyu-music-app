//! Kani proof harness（仅 `cargo kani` 时编译，普通 cargo test 不碰这里）。
//!
//! 每个 harness 把输入做成符号字节数组 + 符号长度（长度界定见各 harness），
//! 证明模型在该长度界内对**任意字节内容**（含未闭合字符串/注释、文件尾转义、
//! 任意嵌套等畸形源码）不 panic、不越界、不算术溢出，并满足写明的输出不变量。
//! Kani 默认检查 panic/越界/溢出/未定义行为，`kani::assert` 是额外性质。
//!
//! mask / nested 两 harness 的符号字节走等价类代表字母表（见
//! `any_class_byte` 与 README「等价类结构化输入」）：两被测函数只用
//! 相等谓词区分字节，谓词集之外的字节行为完全相同，代表元覆盖全部
//! 等价类即覆盖全部字节内容，长度界/unwind/断言一条不降。body
//! harness 已云端绿，保持全字节符号输入不动。
//!
//! 长度界是证明结论的一部分：界外长度不在结论内（靠同一循环结构 + 单测/fuzz 兜底，
//! 见 README）。界取 64~128：mask 模型嵌套循环 + blank 最重，取 64；
//! body 区间是单层扫描，取 128；嵌套注释扫描居中，取 96。
//! `#[kani::unwind(N)]` 给每个循环的展开上界，N = 长度界 + 余量
//! （转义 `j += 2` 越过尾部一格、断言循环等），展开不够时 Kani 会报
//! unwinding assertion 而不是误报通过，所以宁可给足。

use crate::{body_range_model, mask_source_model, nested_comment_scan_model};

/// 等价类代表字节：mask / nested 两模型区分字节的相等谓词只有
/// `/`、`*`、`"`、`'`、`\`、换行六个（逐处核对见 README），
/// 其余 250 个字节值在两函数里行为完全相同，归为「普通字节」
/// 一类，代表元取 `a`（不在谓词集内、不是空格也不是换行）。
/// 三个符号布尔编码 8 种组合覆盖 7 个等价类，最后一组重复
/// 普通类——每类都可达、不引入新类；每字节自由变量从 8 bit
/// 降到 3 bit，长度界与断言不变。
fn any_class_byte() -> u8 {
    match (
        kani::any::<bool>(),
        kani::any::<bool>(),
        kani::any::<bool>(),
    ) {
        (false, false, false) => b'a',
        (false, false, true) => b'/',
        (false, true, false) => b'*',
        (false, true, true) => b'"',
        (true, false, false) => b'\'',
        (true, false, true) => b'\\',
        (true, true, false) => b'\n',
        (true, true, true) => b'a',
    }
}

/// 等价类符号输入数组：逐字节独立取类，任意等价类序列可达。
fn any_class_input<const N: usize>() -> [u8; N] {
    let mut input = [b'a'; N];
    let mut k = 0;
    while k < N {
        input[k] = any_class_byte();
        k += 1;
    }
    input
}

/// maskSource 模型：任意 ≤64 字节输入不 panic/不越界/不溢出；
/// 且输出逐字节要么与输入相同、要么是空格（只屏蔽不改写），换行永不被屏蔽
/// （行列号不变是 maskSource 的核心契约）。
#[kani::proof]
#[kani::unwind(72)]
fn mask_source_no_panic_and_preserves_newlines() {
    let input: [u8; 64] = any_class_input();
    let len: usize = kani::any();
    kani::assume(len <= 64);
    let mut out = [0u8; 64];
    mask_source_model(&input[..len], &mut out[..len]);
    let mut k = 0;
    while k < len {
        kani::assert(
            out[k] == input[k] || out[k] == b' ',
            "masked byte is either original or space"
        );
        if input[k] == b'\n' {
            kani::assert(out[k] == b'\n', "newline is never masked");
        }
        k += 1;
    }
}

/// bodyOf 模型：在调用方契约 `brace_at <= len` 下，任意 ≤128 字节输入与任意
/// 合法 brace_at 不 panic/不溢出，返回区间满足 start == brace_at ≤ end ≤ len，
/// 且提前闭合时 end 前一字节必是 `}`（否则 end == len，即没数到归零扫到尾）。
#[kani::proof]
#[kani::unwind(136)]
fn body_range_no_panic_and_in_bounds() {
    let input: [u8; 128] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 128);
    let brace_at: usize = kani::any();
    kani::assume(brace_at <= len);
    let (start, end) = body_range_model(&input[..len], brace_at);
    kani::assert(start == brace_at, "start is brace_at");
    kani::assert(start <= end && end <= len, "range within input");
    kani::assert(
        end == len || (end > 0 && input[end - 1] == b'}'),
        "early end lands just past a closing brace"
    );
}

/// checkKotlinNestedComment 扫描模型：任意 ≤96 字节输入不 panic/不越界/不溢出
/// （含三引号切片 index+3、字符串 cursor 越尾等下标点）；
/// 且深度永不为负、行号在 [1, len+1]、嵌套报告数 ≤ len、
/// 未闭合时 open_line 是真实行号（≥1 且 ≤ 当前行号）。
#[kani::proof]
#[kani::unwind(104)]
fn nested_comment_scan_no_panic_and_invariants() {
    let input: [u8; 96] = any_class_input();
    let len: usize = kani::any();
    kani::assume(len <= 96);
    let scan = nested_comment_scan_model(&input[..len]);
    kani::assert(scan.depth >= 0, "comment depth never negative");
    kani::assert(scan.line >= 1 && scan.line <= len + 1, "line within input");
    kani::assert(scan.nested_reports <= len, "reports bounded by input");
    kani::assert(scan.open_line <= scan.line, "open_line not in the future");
    if scan.depth > 0 {
        kani::assert(scan.open_line >= 1, "unclosed comment has an open line");
    }
}
