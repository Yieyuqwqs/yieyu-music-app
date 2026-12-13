//! 普通 cargo test 单测：期望值按 main.rs 原函数语义逐例手推（不是拿模型输出回填），
//! 钉住模型与原函数的等价性；末尾的确定性伪随机 fuzz 在 debug 溢出检查下
//! 对任意畸形字节串断言与 Kani harness 相同的不变量（长度可超 Kani 界，
//! 补的是「同一循环结构在更长输入上也不崩」的经验证据，不是证明）。

use selfcheck_formal_kani::{body_range_model, mask_source_model, nested_comment_scan_model};

fn mask(input: &[u8]) -> Vec<u8> {
    let mut out = vec![0u8; input.len()];
    mask_source_model(input, &mut out);
    out
}

fn mask_str(input: &str) -> String {
    String::from_utf8(mask(input.as_bytes())).unwrap()
}

// ---- maskSource 模型 -------------------------------------------------------

#[test]
fn mask_string_and_line_comment() {
    // "{x}" 与 // hi 各 5 字符被屏蔽，中间空格保留
    assert_eq!(
        mask_str("val a = \"{x}\" // hi"),
        format!("val a = {}{}", " ".repeat(5), " ".repeat(6))
    );
}

#[test]
fn mask_nested_block_comment() {
    // Kotlin 块注释可嵌套：/* x /* y */ z */ 共 17 字符整体屏蔽
    assert_eq!(
        mask_str("a /* x /* y */ z */ b"),
        format!("a {} b", " ".repeat(17))
    );
}

#[test]
fn mask_unterminated_block_comment_to_eof() {
    assert_eq!(mask_str("a /* x"), format!("a {}", " ".repeat(4)));
}

#[test]
fn mask_string_with_escaped_quote() {
    // "a\"b" 共 6 字符，转义引号不结束字符串
    assert_eq!(
        mask_str("s = \"a\\\"b\" + c"),
        format!("s = {} + c", " ".repeat(6))
    );
}

#[test]
fn mask_unterminated_string_stops_at_newline() {
    // 未闭合字符串只屏蔽到换行前，不吞整份文件
    assert_eq!(mask_str("\"abc\ndef"), "    \ndef");
}

#[test]
fn mask_triple_quoted_string_keeps_newline() {
    assert_eq!(
        mask_str("x = \"\"\"a\"b\nc\"\"\" + y"),
        format!("x = {}\n{} + y", " ".repeat(6), " ".repeat(4))
    );
}

#[test]
fn mask_char_literal() {
    assert_eq!(mask_str("c = '{' + d"), format!("c = {} + d", " ".repeat(3)));
}

#[test]
fn mask_line_comment_keeps_newline_and_next_line() {
    assert_eq!(mask_str("// a\nb"), "    \nb");
}

#[test]
fn mask_malformed_tails_do_not_panic() {
    // 文件尾转义：j += 2 越过 n，靠 blank 的 k < n 守卫
    assert_eq!(mask(b"\"\\"), b"  ");
    assert_eq!(mask(b"'\\"), b"  ");
    // 孤零零的定界符
    assert_eq!(mask(b"/"), b"/");
    assert_eq!(mask(b"/*"), b"  ");
    assert_eq!(mask(b"\"\""), b"  ");
    assert_eq!(mask(b"'"), b" ");
    assert_eq!(mask(b""), b"");
    // 三引号未闭合：屏蔽到尾
    assert_eq!(mask(b"\"\"\"ab"), b"     ");
}

#[test]
fn mask_non_ascii_inside_string_is_bytewise() {
    // 字节模型语义（与原版 char 模型的已知差异，见 lib.rs 等价性边界）：
    // "{不是}" 共 10 字节（引号+{+6+}+引号）逐字节屏蔽
    assert_eq!(mask("\"{不是}\"".as_bytes()), vec![b' '; 10]);
}

// ---- bodyOf 模型 -----------------------------------------------------------

#[test]
fn body_range_closed_nested() {
    assert_eq!(body_range_model(b"{a{b}c}d", 0), (0, 7));
    assert_eq!(body_range_model(b"x{a}", 1), (1, 4));
    assert_eq!(body_range_model(b"{}", 0), (0, 2));
}

#[test]
fn body_range_unclosed_scans_to_end() {
    assert_eq!(body_range_model(b"{a{", 0), (0, 3));
    assert_eq!(body_range_model(b"{", 0), (0, 1));
}

#[test]
fn body_range_at_end_is_empty() {
    assert_eq!(body_range_model(b"abc", 3), (3, 3));
    assert_eq!(body_range_model(b"", 0), (0, 0));
}

#[test]
fn body_range_not_starting_at_brace_quirk() {
    // 原版怪癖逐行保留：深度从 0 起、只在 } 分支查归零，
    // brace_at 指向 } 时深度先 -1，之后 { 回到 0 也不返回，扫到尾
    assert_eq!(body_range_model(b"}a{", 0), (0, 3));
}

// ---- checkKotlinNestedComment 扫描模型 -------------------------------------

#[test]
fn nested_comment_reported_and_closed() {
    let scan = nested_comment_scan_model(b"/* a /* b */ c */");
    assert_eq!(scan.depth, 0);
    assert_eq!(scan.nested_reports, 1);
    assert_eq!(scan.line, 1);
    assert_eq!(scan.open_line, 1);
}

#[test]
fn nested_comment_unclosed() {
    let scan = nested_comment_scan_model(b"/* x");
    assert_eq!(scan.depth, 1);
    assert_eq!(scan.open_line, 1);
    assert_eq!(scan.nested_reports, 0);
}

#[test]
fn nested_comment_ignores_string_and_line_comment() {
    // 字符串里的 /* 不算注释开始
    assert_eq!(nested_comment_scan_model(b"\"/*\"").depth, 0);
    // 行注释里的 /* 不算；下一行真正的 /* 在第 2 行打开
    let scan = nested_comment_scan_model(b"// /*\n/*");
    assert_eq!(scan.depth, 1);
    assert_eq!(scan.open_line, 2);
    assert_eq!(scan.line, 2);
}

#[test]
fn nested_comment_lines_and_partial_close() {
    let scan = nested_comment_scan_model(b"/*\n/*\n*/");
    assert_eq!(scan.depth, 1);
    assert_eq!(scan.nested_reports, 1);
    assert_eq!(scan.line, 3);
    assert_eq!(scan.open_line, 1);
}

#[test]
fn nested_comment_triple_quote_counts_newlines() {
    // 三引号段内的 /* 被跳过、换行计入行号，之后 /* 在第 2 行打开
    let scan = nested_comment_scan_model(b"\"\"\"/*\n\"\"\" /*");
    assert_eq!(scan.depth, 1);
    assert_eq!(scan.open_line, 2);
    assert_eq!(scan.line, 2);
    assert_eq!(scan.nested_reports, 0);
}

#[test]
fn nested_comment_escaped_quote_and_char_literal() {
    // "a\"/*" 是完整字符串，其后 /* 未闭合
    assert_eq!(nested_comment_scan_model(b"\"a\\\"/*\" /*").depth, 1);
    // '/' 字符字面量里的斜杠不开启注释，其后 /* 未闭合
    assert_eq!(nested_comment_scan_model(b"'/' /*").depth, 1);
}

#[test]
fn nested_comment_malformed_tails_do_not_panic() {
    // 字符串尾转义：cursor 越过 len，index = cursor + 1 更越，靠循环条件退出
    let scan = nested_comment_scan_model(b"\"\\");
    assert_eq!(scan.depth, 0);
    assert_eq!(scan.line, 1);
    // 孤零零的 */ 与定界符
    assert_eq!(nested_comment_scan_model(b"*/").depth, 0);
    assert_eq!(nested_comment_scan_model(b"").depth, 0);
    assert_eq!(nested_comment_scan_model(b"\"\"\"").depth, 0);
    assert_eq!(nested_comment_scan_model(b"/*").depth, 1);
}

// ---- 确定性伪随机 fuzz：与 Kani harness 相同的不变量 ------------------------

struct Lcg(u64);

impl Lcg {
    fn next(&mut self) -> u64 {
        // Knuth MMIX LCG 常量；固定种子保证可复现，无外部依赖
        self.0 = self
            .0
            .wrapping_mul(6364136223846793005)
            .wrapping_add(1442695040888963407);
        self.0 >> 33
    }
}

fn check_invariants(input: &[u8], brace_at: usize) {
    let out = mask(input);
    assert_eq!(out.len(), input.len());
    for k in 0..input.len() {
        assert!(out[k] == input[k] || out[k] == b' ', "mask rewrote byte {k}");
        if input[k] == b'\n' {
            assert_eq!(out[k], b'\n', "mask ate newline at {k}");
        }
    }

    let (start, end) = body_range_model(input, brace_at);
    assert_eq!(start, brace_at);
    assert!(start <= end && end <= input.len());
    assert!(end == input.len() || (end > 0 && input[end - 1] == b'}'));

    let scan = nested_comment_scan_model(input);
    assert!(scan.depth >= 0);
    assert!(scan.line >= 1 && scan.line <= input.len() + 1);
    assert!(scan.nested_reports <= input.len());
    assert!(scan.open_line <= scan.line);
    if scan.depth > 0 {
        assert!(scan.open_line >= 1);
    }
}

#[test]
fn fuzz_invariants_within_kani_bounds() {
    // 定界符密集字母表：专打下标守卫，而不是均匀随机字节
    const ALPHABET: &[u8] = b"/*\"'\\{}ab \n\t$";
    let mut rng = Lcg(0x9e3779b97f4a7c15);
    for _ in 0..4000 {
        let len = (rng.next() % 129) as usize;
        let input: Vec<u8> = (0..len)
            .map(|_| ALPHABET[(rng.next() as usize) % ALPHABET.len()])
            .collect();
        let brace_at = if len == 0 {
            0
        } else {
            (rng.next() as usize) % (len + 1)
        };
        check_invariants(&input, brace_at);
    }
}

#[test]
fn fuzz_invariants_beyond_kani_bounds() {
    // 超出 Kani 长度界的经验证据（512 字节、任意字节值含非 ASCII）
    let mut rng = Lcg(0x2545f4914f6cdd1d);
    for _ in 0..500 {
        let len = (rng.next() % 513) as usize;
        let input: Vec<u8> = (0..len).map(|_| (rng.next() & 0xff) as u8).collect();
        let brace_at = if len == 0 {
            0
        } else {
            (rng.next() as usize) % (len + 1)
        };
        check_invariants(&input, brace_at);
    }
}
