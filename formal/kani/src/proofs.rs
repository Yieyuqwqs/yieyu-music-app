//! Kani proof harness（仅 `cargo kani` 时编译，普通 cargo test 不碰这里）。
//!
//! 每个 harness 把输入做成符号字节数组 + 符号长度（长度界定见各 harness），
//! 证明模型在该长度界内对**任意字节内容**（含未闭合字符串/注释、文件尾转义、
//! 任意嵌套等畸形源码）不 panic、不越界、不算术溢出，并满足写明的输出不变量。
//! Kani 默认检查 panic/越界/溢出/未定义行为，`kani::assert` 是额外性质。
//!
//! mask / nested 两主 harness 的符号字节走等价类代表字母表（见
//! `any_class_byte` 与 README「等价类结构化输入」）：两被测函数只用
//! 相等谓词区分字节，谓词集之外的字节行为完全相同，代表元覆盖全部
//! 等价类即覆盖全部字节内容，长度界/unwind/断言一条不降。body
//! harness 已云端绿，保持全字节符号输入不动。
//!
//! 模块化证明：主 harness 调抽象版外层（内层 nondet + assume 弱契约），
//! 8 个 `*_contract` 独立 harness 对真实版内层函数证弱契约（全字节
//! 符号输入，单层循环）。组合论证见 README「模块化证明」：真实执行
//! 的每次内层返回都满足契约 ensures，故真实执行是主 harness 覆盖的
//! 抽象执行之一。mask 主 harness 从 out == input 起步，blank/copy
//! 抽象 no-op 靠归纳引理 P(k) 组合，不许只报主 harness 绿。
//!
//! 长度界是证明结论的一部分：界外长度不在结论内（靠同一循环结构 + 单测/fuzz 兜底，
//! 见 README）。界取 64~128：mask 模型嵌套循环 + blank 最重，取 64；
//! body 区间是单层扫描，取 128；嵌套注释扫描居中，取 96。独立契约
//! harness 界与调用方模型一致（mask 侧 64、nested 侧 96、共用 96 覆盖 64）。
//! `#[kani::unwind(N)]` 给每个循环的展开上界，N = 长度界 + 余量
//! （转义 `j += 2` 越过尾部一格、断言循环等），展开不够时 Kani 会报
//! unwinding assertion 而不是误报通过，所以宁可给足。

use crate::{
    blank_real, block_comment_end_real, body_range_model, copy_out_real,
    count_newlines_real, find_newline_real, mask_source_abstract,
    nested_step_abstract_narrow, nested_string_cursor_real, quoted_end_real,
    triple_end_real, NestedStepState,
};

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

/// maskSource 模型（抽象版外层）：任意 ≤64 字节输入不 panic/不越界/不溢出；
/// 且输出逐字节要么与输入相同、要么是空格（只屏蔽不改写），换行永不被屏蔽
/// （行列号不变是 maskSource 的核心契约）。out == input 起步 +
/// blank/copy 抽象 no-op，断言经归纳引理 P(k) 传递到真实版（见 README）。
#[kani::proof]
#[kani::unwind(72)]
fn mask_source_no_panic_and_preserves_newlines() {
    let input: [u8; 64] = any_class_input();
    let len: usize = kani::any();
    kani::assume(len <= 64);
    let mut out = input;
    mask_source_abstract(&input[..len], &mut out[..len]);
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

/// nested 单步归纳不变式（方案3）：任意满足不变式且
/// index<len 的状态，单步后仍满足不变式且 index 严格
/// 推进；初始状态满足不变式、终态断言由不变式推出，
/// 96 步结论靠归纳组合（README「nested 方案3」闭合表）。
/// 全部比较在 i32 域表述：符号字段取 u16/i16 极值时
/// 加法在 assume 过滤前先求值，i32 域不溢出。
fn nested_invariant(len: u16, state: NestedStepState<u16, i16>) -> bool {
    (state.index as i32) <= (len as i32) + 2
        && state.line >= 1
        && (state.line as i32) <= (len as i32) + 1
        && (state.line as i32) <= (state.index as i32) + 1
        && state.depth >= 0
        && 2 * (state.depth as i32) <= (state.index as i32)
        && state.open_line <= state.line
        && (state.depth == 0 || state.open_line >= 1)
        && 2 * (state.nested_reports as i32) <= (state.index as i32)
        && state.nested_reports <= len
}

/// checkKotlinNestedComment 扫描模型（单步归纳，方案3）：
/// 任意 ≤96 字节等价类输入、任意满足不变式且 index<len
/// 的符号状态，执行一步抽象单步（内层 nondet 契约返回）
/// 不 panic/不越界/不溢出，一步后不变式保持、index
/// 严格推进，且终态断言口径逐条成立（深度永不为负、
/// 行号 [1, len+1]、报告数 ≤ len、open_line 不在未来、
/// 未闭合时 open_line≥1）。全展开 96 轮公式方案1/2
/// 实测仍超时风险（251 万→81 万变量），归纳把公式
/// 塌到 1 轮；界 96、断言、契约一条不降，harness 名
/// 不变。unwind 97 只剩 any_class_input 构造 96 次。
#[kani::proof]
#[kani::unwind(97)]
fn nested_comment_scan_no_panic_and_invariants() {
    let input: [u8; 96] = any_class_input();
    let len: usize = kani::any();
    kani::assume(len <= 96);
    let state = NestedStepState::<u16, i16> {
        index: kani::any(),
        line: kani::any(),
        depth: kani::any(),
        open_line: kani::any(),
        nested_reports: kani::any(),
    };
    kani::assume(nested_invariant(len as u16, state) && state.index < len as u16);
    let next = nested_step_abstract_narrow(&input[..len], state);
    kani::assert(nested_invariant(len as u16, next),
        "one step preserves the invariant");
    kani::assert(next.index > state.index, "index strictly advances");
    kani::assert(next.depth >= 0, "comment depth never negative");
    kani::assert(next.line >= 1 && (next.line as usize) <= len + 1,
        "line within input");
    kani::assert((next.nested_reports as usize) <= len,
        "reports bounded by input");
    kani::assert(next.open_line <= next.line,
        "open_line not in the future");
    if next.depth > 0 {
        kani::assert(next.open_line >= 1,
            "unclosed comment has an open line");
    }
}

// ---------------------------------------------------------------------------
// 独立契约 harness：真实版内层函数，全字节符号输入，单层循环。
// 全称后置用顺序断言循环表达（与内层循环串行，不产生乘积）。
// ---------------------------------------------------------------------------

/// copy_out 契约：requires 等长；ensures ∀k out[k] == input[k]。
#[kani::proof]
#[kani::unwind(72)]
fn copy_out_contract() {
    let input: [u8; 64] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 64);
    let mut out = [0u8; 64];
    copy_out_real(&input[..len], &mut out[..len]);
    let mut k = 0;
    while k < len {
        kani::assert(out[k] == input[k], "copy preserves every byte");
        k += 1;
    }
}

/// blank 契约：requires 无（任意 from/to ≤ 65 覆盖越界截断）；
/// ensures [from, min(to, n)) 内非换行→空格、其余不变、换行永不被屏蔽。
#[kani::proof]
#[kani::unwind(72)]
fn blank_contract() {
    let input: [u8; 64] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 64);
    let from: usize = kani::any();
    kani::assume(from <= 65);
    let to: usize = kani::any();
    kani::assume(to <= 65);
    let mut out = input;
    blank_real(&mut out[..len], from, to);
    let mut k = 0;
    while k < len {
        let in_range = k >= from && k < to;
        kani::assert(
            (in_range && input[k] != b'\n' && out[k] == b' ')
                || ((!in_range || input[k] == b'\n') && out[k] == input[k]),
            "blank writes space exactly on non-newlines in range"
        );
        if input[k] == b'\n' {
            kani::assert(out[k] == b'\n', "blank never eats newline");
        }
        k += 1;
    }
}

/// find_newline 契约：requires from ≤ n；
/// ensures from ≤ stop ≤ n ∧ (stop == n ∨ bytes[stop] == '\n')。
#[kani::proof]
#[kani::unwind(104)]
fn find_newline_contract() {
    let input: [u8; 96] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 96);
    let from: usize = kani::any();
    kani::assume(from <= len);
    let stop = find_newline_real(&input[..len], from);
    kani::assert(from <= stop && stop <= len, "stop within input");
    kani::assert(
        stop == len || input[stop] == b'\n',
        "stop is end or a newline"
    );
}

/// block_comment_end 契约：requires i + 2 ≤ n；ensures i + 2 ≤ j ≤ n + 1。
/// 先 assume(i < len) 钉界再写 i + 2：符号 i 未钉界时加法在
/// assume 过滤前先求值，i 近 usize::MAX 时溢出检查本身可达
/// （run 49082388191 assertion.1），口径不变（i+2≤len 蕴含 i<len）。
#[kani::proof]
#[kani::unwind(72)]
fn block_comment_end_contract() {
    let input: [u8; 64] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 64);
    let i: usize = kani::any();
    kani::assume(i < len);
    kani::assume(i + 2 <= len);
    let j = block_comment_end_real(&input[..len], i);
    kani::assert(i + 2 <= j && j <= len + 1, "block end advances in bounds");
}

/// triple_end 契约：requires i + 3 ≤ n；ensures i + 3 ≤ stop ≤ n。
/// 钉界顺序同 block_comment_end_contract，先 i < len 再 i + 3。
#[kani::proof]
#[kani::unwind(104)]
fn triple_end_contract() {
    let input: [u8; 96] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 96);
    let i: usize = kani::any();
    kani::assume(i < len);
    kani::assume(i + 3 <= len);
    let stop = triple_end_real(&input[..len], i);
    kani::assert(i + 3 <= stop && stop <= len, "triple end advances in bounds");
}

/// quoted_end 契约：requires i < n ∧ quote ∈ {'"', '\''}；
/// ensures i + 1 ≤ j ≤ n + 1。
#[kani::proof]
#[kani::unwind(72)]
fn quoted_end_contract() {
    let input: [u8; 64] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 64);
    let i: usize = kani::any();
    kani::assume(i < len);
    let quote: u8 = kani::any();
    kani::assume(quote == b'"' || quote == b'\'');
    let j = quoted_end_real(&input[..len], i, quote);
    kani::assert(i + 1 <= j && j <= len + 1, "quoted end advances in bounds");
}

/// count_newlines 契约：requires from ≤ to ≤ n；ensures c ≤ to - from。
#[kani::proof]
#[kani::unwind(104)]
fn count_newlines_contract() {
    let input: [u8; 96] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 96);
    let from: usize = kani::any();
    let to: usize = kani::any();
    kani::assume(from <= to && to <= len);
    let c = count_newlines_real(&input[..len], from, to);
    kani::assert(c <= to - from, "newline count bounded by segment");
}

/// nested_string_cursor 契约：requires index < n ∧ ch ∈ {'"', '\''}；
/// ensures index + 1 ≤ cursor ≤ n + 1。
#[kani::proof]
#[kani::unwind(104)]
fn nested_string_cursor_contract() {
    let input: [u8; 96] = kani::any();
    let len: usize = kani::any();
    kani::assume(len <= 96);
    let index: usize = kani::any();
    kani::assume(index < len);
    let ch: u8 = kani::any();
    kani::assume(ch == b'"' || ch == b'\'');
    let cursor = nested_string_cursor_real(&input[..len], index, ch);
    kani::assert(
        index + 1 <= cursor && cursor <= len + 1,
        "cursor advances in bounds"
    );
}
