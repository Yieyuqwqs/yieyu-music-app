//! Kani proof harness（仅 `cargo kani` 时编译，普通 cargo test 不碰这里）；
//! 模块化证明；归纳引理。

use crate::{
    blank_real, block_comment_end_real, body_range_model, copy_out_real,
    count_newlines_real, find_newline_real, mask_source_abstract,
    nested_step_abstract_narrow, nested_string_cursor_real, quoted_end_real,
    triple_end_real, NestedStepState,
};

/// 等价类代表字节：mask / nested 两模型区分字节的相等谓词只有`/`、`*`、`"`、`'`、`\`、
/// 换行六个（逐处核对见 README），其余 250 个字节值在两函数里行为完全相同。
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

/// maskSource 模型（抽象版外层）：任意 ≤64 字节输入不 panic/不越界/不溢出；且输出逐字节要么与输入相同、
/// 要么是空格（只屏蔽不改写），换行永不被屏蔽（行列号不变是 maskSource 的核心契约）；归纳引理。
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

/// bodyOf 模型：在调用方契约 `brace_at <= len` 下，
/// 任意 ≤128 字节输入与任意合法 brace_at 不 panic/不溢出。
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

/// nested 单步归纳不变式（方案3）：任意满足不变式且 index<len 的状态，
/// 单步后仍满足不变式且 index 严格推进；初始状态满足不变式、终态断言由不变式推出。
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

/// checkKotlinNestedComment 扫描模型（单步归纳，方案3）：任意 ≤96 字节等价类输入、
/// 任意满足不变式且 index<len 的符号状态；81 万变量。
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

// 独立契约 harness：真实版内层函数，全字节符号输入，单层循环。全称后置用顺序断言循环表达（与内层循环串行，
// 不产生乘积）。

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

/// block_comment_end 契约：requires i + 2 ≤ n；
/// ensures i + 2 ≤ j ≤ n + 1。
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
