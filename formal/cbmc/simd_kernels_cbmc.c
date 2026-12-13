/* simd_kernels_cbmc.c — CBMC bounded verification of the scalar-isomorphic
 * paths of core/native/src/main/cpp/dsp/simd_kernels.h
 * (complex_mac / dot2), transcribed to pure C.
 *
 * WHAT THIS PROVES (bounded, for n in [-8, MAX_N], any base offsets):
 *   - no out-of-bounds read/write on any of the arrays
 *     (CBMC --bounds-check / --pointer-check);
 *   - no write outside [off, off+n) of the accumulator arrays
 *     (canary assertions in the harnesses — stronger than bounds);
 *   - n == 0 (and n < 0) touches nothing;
 *   - the block/tail loop structure (4-wide + tail for complex_mac,
 *     8-wide + 4-wide + tail for dot2) never overruns at any residue
 *     n mod 4 / n mod 8 — the classic SIMD tail bug class.
 *
 * WHAT THIS DOES NOT PROVE:
 *   - The NEON intrinsics themselves (vld1q_f32/vst1q_f32/vfmaq_f32/...).
 *     CBMC has no model of arm_neon.h. The vector loops below are
 *     scalarised lane-by-lane with identical index arithmetic
 *     (k+4<=n step 4; k+8<=n step 8, then k+4<=n step 4, then tail),
 *     so the *indexing* proof carries over, but lane semantics, FMA
 *     rounding and load/store width do not. Those are covered by the
 *     host differential test + disassembly evidence chain (README.md).
 *   - Floating-point value correctness in the default mode (see below).
 *   - Unbounded n: this is a bounded proof up to MAX_N. The loop bodies
 *     have no data-dependent branches, so larger n adds no new control
 *     -flow shapes, but formally the guarantee stops at MAX_N.
 *
 * ARITHMETIC ABSTRACTION (default):
 *   Both kernels' control flow is independent of the float values
 *   (no branch reads a computed value). Bit-blasting IEEE-754 mul/add
 *   for every element makes CBMC orders of magnitude slower while
 *   contributing nothing to the bounds properties. So by default
 *   FMUL/FADD/FSUB return a nondeterministic float under CBMC
 *   (exact arithmetic under gcc for the local self-test). This is a
 *   sound abstraction for memory-safety properties only.
 *   Define FULL_FLOAT to keep real IEEE arithmetic; then keep MAX_N
 *   small (<=16) or expect very long solver times.
 *
 * The __restrict non-overlap contract of the original is discharged by
 * construction: each array is a distinct static object, so no two
 * pointers can alias. Callers passing overlapping buffers violate the
 * documented contract and are out of scope.
 */

#ifndef MAX_N
#define MAX_N 64
#endif
/* Base-offset headroom: dot2 is called on ring-buffer segments and
 * complex_mac on partition slices, so pointers are base+off, not base. */
#define PAD 8
#define SIZE (MAX_N + PAD)

#ifdef __CPROVER__
int nondet_int(void);
float nondet_float(void);
#  ifdef FULL_FLOAT
#    define FMUL(a, b) ((a) * (b))
#    define FADD(a, b) ((a) + (b))
#    define FSUB(a, b) ((a) - (b))
#  else
/* Arguments MUST be evaluated (comma form): a plain nondet_float()
 * would discard the operand loads, and --bounds-check would never
 * see the input-array reads — exactly the tail-overread class this
 * proof exists to catch. Each argument is evaluated exactly once. */
#    define FMUL(a, b) ((void)(a), (void)(b), nondet_float())
#    define FADD(a, b) ((void)(a), (void)(b), nondet_float())
#    define FSUB(a, b) ((void)(a), (void)(b), nondet_float())
#  endif
#else
#  define FMUL(a, b) ((a) * (b))
#  define FADD(a, b) ((a) + (b))
#  define FSUB(a, b) ((a) - (b))
#endif

/* ------------------------------------------------------------------ */
/* Scalar-isomorphic transcription of complex_mac (simd_kernels.h).    */
/* NEON loop `for (; k+4<=n; k+=4) vld1q...vst1q` becomes 4 unrolled  */
/* scalar lanes with the same index expressions; tail identical.      */
/* ------------------------------------------------------------------ */
static void complex_mac_scalar(float *acc_re, float *acc_im,
                               const float *hr, const float *hi,
                               const float *xr, const float *xi, int n) {
    int k = 0;
    for (; k + 4 <= n; k += 4) {
        int j;
        for (j = 0; j < 4; ++j) {
            acc_re[k + j] = FADD(acc_re[k + j],
                                 FSUB(FMUL(hr[k + j], xr[k + j]),
                                      FMUL(hi[k + j], xi[k + j])));
            acc_im[k + j] = FADD(acc_im[k + j],
                                 FADD(FMUL(hr[k + j], xi[k + j]),
                                      FMUL(hi[k + j], xr[k + j])));
        }
    }
    for (; k < n; ++k) {
        acc_re[k] = FADD(acc_re[k],
                         FSUB(FMUL(hr[k], xr[k]), FMUL(hi[k], xi[k])));
        acc_im[k] = FADD(acc_im[k],
                         FADD(FMUL(hr[k], xi[k]), FMUL(hi[k], xr[k])));
    }
}

/* ------------------------------------------------------------------ */
/* Scalar-isomorphic transcription of dot2 (simd_kernels.h).           */
/* The two interleaved vector accumulators become lane arrays          */
/* sa0/sa1/sb0/sb1[4]; hsum(vaddq(s0,s1)) becomes the same pairwise   */
/* order written out. Index arithmetic identical to the NEON path.    */
/* ------------------------------------------------------------------ */
static void dot2_scalar(const float *a, const float *b,
                        const float *coeff, int n,
                        float *acc_a, float *acc_b) {
    int k = 0;
    float sa0[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    float sa1[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    float sb0[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    float sb1[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    for (; k + 8 <= n; k += 8) {
        int j;
        for (j = 0; j < 4; ++j) {
            sa0[j] = FADD(sa0[j], FMUL(a[k + j], coeff[k + j]));
            sa1[j] = FADD(sa1[j], FMUL(a[k + 4 + j], coeff[k + 4 + j]));
            sb0[j] = FADD(sb0[j], FMUL(b[k + j], coeff[k + j]));
            sb1[j] = FADD(sb1[j], FMUL(b[k + 4 + j], coeff[k + 4 + j]));
        }
    }
    for (; k + 4 <= n; k += 4) {
        int j;
        for (j = 0; j < 4; ++j) {
            sa0[j] = FADD(sa0[j], FMUL(a[k + j], coeff[k + j]));
            sb0[j] = FADD(sb0[j], FMUL(b[k + j], coeff[k + j]));
        }
    }
    /* hsum(s0+s1): lane sums then horizontal add (order as in NEON). */
    *acc_a = FADD(*acc_a,
                  FADD(FADD(FADD(sa0[0], sa1[0]), FADD(sa0[1], sa1[1])),
                       FADD(FADD(sa0[2], sa1[2]), FADD(sa0[3], sa1[3]))));
    *acc_b = FADD(*acc_b,
                  FADD(FADD(FADD(sb0[0], sb1[0]), FADD(sb0[1], sb1[1])),
                       FADD(FADD(sb0[2], sb1[2]), FADD(sb0[3], sb1[3]))));
    for (; k < n; ++k) {
        *acc_a = FADD(*acc_a, FMUL(a[k], coeff[k]));
        *acc_b = FADD(*acc_b, FMUL(b[k], coeff[k]));
    }
}

#ifdef __CPROVER__
/* ------------------------------------------------------------------ */
/* CBMC harnesses. Distinct statics => non-overlap by construction.    */
/* ------------------------------------------------------------------ */
static float h_acc_re[SIZE], h_acc_im[SIZE];
static float h_hr[SIZE], h_hi[SIZE], h_xr[SIZE], h_xi[SIZE];
static float h_a[SIZE], h_b[SIZE], h_coeff[SIZE];

static int any_off(int n) {
    int off = nondet_int();
    __CPROVER_assume(off >= 0 && off <= PAD);
    __CPROVER_assume(off + (n > 0 ? n : 0) <= SIZE);
    return off;
}

void harness_complex_mac(void) {
    int n = nondet_int();
    __CPROVER_assume(n >= -8 && n <= MAX_N);
    int o_re = any_off(n), o_im = any_off(n);
    int o_hr = any_off(n), o_hi = any_off(n);
    int o_xr = any_off(n), o_xi = any_off(n);
    int i;
    for (i = 0; i < SIZE; ++i) {
        h_acc_re[i] = 1000.0f + (float)i; /* canary pattern */
        h_acc_im[i] = 2000.0f + (float)i;
        h_hr[i] = nondet_float(); h_hi[i] = nondet_float();
        h_xr[i] = nondet_float(); h_xi[i] = nondet_float();
    }
    complex_mac_scalar(h_acc_re + o_re, h_acc_im + o_im,
                       h_hr + o_hr, h_hi + o_hi,
                       h_xr + o_xr, h_xi + o_xi, n);
    /* Canary: nothing outside [off, off+n) may change. This also
     * covers n<=0 (whole array must be untouched). Note: with
     * abstract arithmetic a write inside the range may coincidentally
     * reproduce the canary value — that only weakens detection of
     * in-range writes, never creates a false pass for out-of-range. */
    for (i = 0; i < SIZE; ++i) {
        if (i < o_re || i >= o_re + n)
            __CPROVER_assert(h_acc_re[i] == 1000.0f + (float)i,
                             "complex_mac wrote outside [off,off+n) acc_re");
        if (i < o_im || i >= o_im + n)
            __CPROVER_assert(h_acc_im[i] == 2000.0f + (float)i,
                             "complex_mac wrote outside [off,off+n) acc_im");
    }
}

void harness_dot2(void) {
    int n = nondet_int();
    __CPROVER_assume(n >= -8 && n <= MAX_N);
    int o_a = any_off(n), o_b = any_off(n), o_c = any_off(n);
    float acc_a = 111.0f, acc_b = 222.0f;
    int i;
    for (i = 0; i < SIZE; ++i) {
        h_a[i] = nondet_float();
        h_b[i] = nondet_float();
        h_coeff[i] = nondet_float();
    }
    dot2_scalar(h_a + o_a, h_b + o_b, h_coeff + o_c, n, &acc_a, &acc_b);
    if (n <= 0) {
        /* Vector partial sums are zero and the tail does not run:
         * accumulators must be bit-identical. In abstract mode the
         * hsum FADDs return nondet, so this is only asserted in
         * FULL_FLOAT mode; bounds/canary value is unaffected. */
#  ifdef FULL_FLOAT
        __CPROVER_assert(acc_a == 111.0f, "dot2 n<=0 modified acc_a");
        __CPROVER_assert(acc_b == 222.0f, "dot2 n<=0 modified acc_b");
#  endif
    }
}
#endif /* __CPROVER__ */

/* ------------------------------------------------------------------ */
/* Local gcc self-test (NOT a proof): concrete n sweep incl. every     */
/* residue class, offsets, canaries, reference comparison, ASan/UBSan  */
/* friendly. Used when cbmc is unavailable locally; CI runs CBMC.     */
/* ------------------------------------------------------------------ */
#ifdef LOCAL_MAIN
#include <stdio.h>
#include <stdlib.h>
#include <math.h>

static float frand(unsigned *s) { /* deterministic LCG in [-1,1) */
    *s = *s * 1664525u + 1013904223u;
    return (float)((*s >> 8) & 0xFFFF) / 32768.0f - 1.0f;
}

int main(void) {
    static float acc_re[SIZE], acc_im[SIZE], ref_re[SIZE], ref_im[SIZE];
    static float hr[SIZE], hi[SIZE], xr[SIZE], xi[SIZE];
    static float a[SIZE], b[SIZE], coeff[SIZE];
    const int ns[] = {-3, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 15, 16, 17,
                      31, 32, 33, 47, 48, 49, 63, 64};
    int fails = 0;
    unsigned seed = 12345u;
    for (unsigned t = 0; t < sizeof(ns) / sizeof(ns[0]); ++t) {
        int n = ns[t];
        for (int off = 0; off <= PAD; off += 3) {
            if (off + (n > 0 ? n : 0) > SIZE) continue;
            for (int i = 0; i < SIZE; ++i) {
                acc_re[i] = ref_re[i] = 1000.0f + (float)i;
                acc_im[i] = ref_im[i] = 2000.0f + (float)i;
                hr[i] = frand(&seed); hi[i] = frand(&seed);
                xr[i] = frand(&seed); xi[i] = frand(&seed);
                a[i] = frand(&seed); b[i] = frand(&seed);
                coeff[i] = frand(&seed);
            }
            complex_mac_scalar(acc_re + off, acc_im + off,
                               hr + off, hi + off, xr + off, xi + off, n);
            double ra = 111.0, rb = 222.0;
            for (int k = 0; k < n; ++k) {
                ref_re[off + k] += hr[off + k] * xr[off + k]
                                 - hi[off + k] * xi[off + k];
                ref_im[off + k] += hr[off + k] * xi[off + k]
                                 + hi[off + k] * xr[off + k];
                ra += (double)a[off + k] * coeff[off + k];
                rb += (double)b[off + k] * coeff[off + k];
            }
            for (int i = 0; i < SIZE; ++i) {
                if (fabsf(acc_re[i] - ref_re[i]) > 1e-3f ||
                    fabsf(acc_im[i] - ref_im[i]) > 1e-3f) {
                    printf("FAIL complex_mac n=%d off=%d i=%d\n", n, off, i);
                    ++fails;
                }
            }
            float acc_a = 111.0f, acc_b = 222.0f;
            dot2_scalar(a + off, b + off, coeff + off, n, &acc_a, &acc_b);
            if (fabs((double)acc_a - ra) > 1e-3 ||
                fabs((double)acc_b - rb) > 1e-3) {
                printf("FAIL dot2 n=%d off=%d acc_a=%f ref=%f acc_b=%f ref=%f\n",
                       n, off, acc_a, ra, acc_b, rb);
                ++fails;
            }
        }
    }
    printf(fails ? "SELFTEST FAILED (%d)\n" : "SELFTEST OK\n", fails);
    return fails ? 1 : 0;
}
#endif /* LOCAL_MAIN */
