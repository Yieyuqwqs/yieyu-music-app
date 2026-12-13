#!/bin/sh
# CBMC bounded verification for simd_kernels scalar-isomorphic paths.
# Usage:
#   ./run.sh                 # MAX_N=64, abstract arithmetic (CI default)
#   MAX_N=128 ./run.sh       # deeper bound, slower
#   FULL_FLOAT=1 MAX_N=16 ./run.sh   # real IEEE arithmetic, small n only
#   REQUIRE_CBMC=1 ./run.sh  # fail instead of gcc fallback if cbmc absent
set -eu
cd "$(dirname "$0")"

MAX_N="${MAX_N:-64}"
# Unwind must exceed the longest loop trip count: harness fill/canary
# loops run SIZE=MAX_N+8 iterations; kernel loops run <= MAX_N.
# +16 gives margin; --unwinding-assertions makes an insufficient
# unwind a verification FAILURE, never a silent pass.
UNWIND=$((MAX_N + 16))

DEFS="-DMAX_N=$MAX_N"
if [ "${FULL_FLOAT:-0}" = "1" ]; then DEFS="$DEFS -DFULL_FLOAT"; fi

if ! command -v cbmc >/dev/null 2>&1; then
    echo "WARNING: cbmc not found — CBMC proof NOT run here." >&2
    if [ "${REQUIRE_CBMC:-0}" = "1" ]; then
        echo "REQUIRE_CBMC=1: failing. Install cbmc (apt: cbmc / brew: cbmc)." >&2
        exit 1
    fi
    echo "Falling back to gcc concrete self-test (syntax + residues + canaries;" >&2
    echo "this is a test, not a proof). CI must run with REQUIRE_CBMC=1." >&2
    TMP="$(mktemp -d)"
    trap 'rm -rf "$TMP"' EXIT
    gcc -std=c11 -O1 -Wall -Wextra -Werror \
        -fsanitize=address,undefined -DLOCAL_MAIN -DMAX_N="$MAX_N" \
        simd_kernels_cbmc.c -lm -o "$TMP/selftest"
    "$TMP/selftest"
    exit 0
fi

echo "cbmc: $(cbmc --version)  MAX_N=$MAX_N  UNWIND=$UNWIND  DEFS=$DEFS"
for harness in harness_complex_mac harness_dot2; do
    echo "=== $harness ==="
    # shellcheck disable=SC2086
    cbmc simd_kernels_cbmc.c \
        --function "$harness" \
        $DEFS \
        --bounds-check \
        --pointer-check \
        --unwind "$UNWIND" \
        --unwinding-assertions
done
echo "CBMC: all harnesses verified (MAX_N=$MAX_N)."
