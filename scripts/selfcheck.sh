#!/bin/sh
# Rust 静态自检入口：按源码哈希缓存二进制，首次编译慢、之后直接跑缓存。
# 缓存目录可用 SELFCHECK_CACHE_DIR 指定（CI 可把该目录接 actions/cache）。
set -u
cd "$(dirname "$0")/.." || exit 1
SRC=scripts/selfcheck-rs
CACHE=${SELFCHECK_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/yieyu-selfcheck}
if command -v sha256sum >/dev/null 2>&1; then
  HASH=$(cat "$SRC/Cargo.toml" "$SRC/Cargo.lock" "$SRC/src/main.rs" | sha256sum | cut -c1-16)
else
  HASH=$(cat "$SRC/Cargo.toml" "$SRC/Cargo.lock" "$SRC/src/main.rs" | cksum | cut -d' ' -f1)
fi
BIN="$CACHE/$HASH/selfcheck"
if [ -x "$BIN" ]; then
  exec "$BIN" "$@"
fi
if ! command -v cargo >/dev/null 2>&1; then
  echo "selfcheck: 没有 cargo 且无缓存二进制，无法运行 Rust 审计" >&2
  exit 127
fi
echo "selfcheck: 首次编译 Rust 审计（之后走缓存二进制）…" >&2
mkdir -p "$CACHE/$HASH"
if ! cargo build --release --locked --manifest-path "$SRC/Cargo.toml" --target-dir "$CACHE/target"; then
  echo "selfcheck: Rust 审计编译失败" >&2
  exit 1
fi
cp "$CACHE/target/release/selfcheck" "$BIN.tmp" && mv "$BIN.tmp" "$BIN"
exec "$BIN" "$@"
