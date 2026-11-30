#!/usr/bin/env node
/*
 * 卷积内核的"设计验证器"（纯 JS，不需要编译器）。
 *
 * 手机上没有 C++ 编译器，卷积又最容易在索引上出错。
 * 这个脚本把 convolver.h 的**同一套算法**（分区块 FFT + 重叠相加）在 JS 里重实现，
 * 然后与朴素时域卷积逐点比较：
 *   · 一致 → 设计与索引没问题，C++ 里的问题只可能在状态/接线
 *   · 不一致 → 直接指出差在第几个样本、差多少，能反推是哪一步的索引错了
 *
 * 用法：node tools/conv-check.mjs
 */
const BLOCK = 256;
const FFT = 1024;

function fftInit(n) {
  const cos = new Float64Array(n / 2);
  const sin = new Float64Array(n / 2);
  for (let i = 0; i < n / 2; i++) {
    const a = (-2 * Math.PI * i) / n;
    cos[i] = Math.cos(a);
    sin[i] = Math.sin(a);
  }
  const bits = Math.log2(n);
  const rev = new Int32Array(n);
  for (let i = 0; i < n; i++) {
    let r = 0;
    for (let b = 0; b < bits; b++) if (i & (1 << b)) r |= 1 << (bits - 1 - b);
    rev[i] = r;
  }
  return { n, cos, sin, rev };
}

function transform(f, re, im, invert) {
  const { n, cos, sin, rev } = f;
  for (let i = 0; i < n; i++) {
    const j = rev[i];
    if (j > i) {
      [re[i], re[j]] = [re[j], re[i]];
      [im[i], im[j]] = [im[j], im[i]];
    }
  }
  for (let len = 2; len <= n; len <<= 1) {
    const half = len / 2;
    const step = n / len;
    for (let i = 0; i < n; i += len) {
      for (let k = 0; k < half; k++) {
        const wr = cos[k * step];
        const wi = invert ? -sin[k * step] : sin[k * step];
        const a = i + k;
        const b = a + half;
        const xr = re[b] * wr - im[b] * wi;
        const xi = re[b] * wi + im[b] * wr;
        re[b] = re[a] - xr;
        im[b] = im[a] - xi;
        re[a] += xr;
        im[a] += xi;
      }
    }
  }
  if (invert) {
    for (let i = 0; i < n; i++) {
      re[i] /= n;
      im[i] /= n;
    }
  }
}

function convolvePartitioned(ir, input) {
  const f = fftInit(FFT);
  const partitions = Math.ceil(ir.length / BLOCK);

  // IR 分块 → 频域
  const hRe = [], hIm = [];
  for (let p = 0; p < partitions; p++) {
    const re = new Float64Array(FFT);
    const im = new Float64Array(FFT);
    for (let i = 0; i < BLOCK; i++) {
      const idx = p * BLOCK + i;
      re[i] = idx < ir.length ? ir[idx] : 0;
    }
    transform(f, re, im, false);
    hRe.push(re);
    hIm.push(im);
  }

  const xRe = Array.from({ length: partitions }, () => new Float64Array(FFT));
  const xIm = Array.from({ length: partitions }, () => new Float64Array(FFT));
  const accRe = new Float64Array(FFT);
  const accIm = new Float64Array(FFT);
  const tail = new Float64Array(BLOCK);
  const out = new Float64Array(input.length);
  let histPos = 0;

  for (let blockStart = 0; blockStart + BLOCK <= input.length; blockStart += BLOCK) {
    // 输入块 → 频域 → 存入历史环
    const re = new Float64Array(FFT);
    const im = new Float64Array(FFT);
    for (let i = 0; i < BLOCK; i++) re[i] = input[blockStart + i];
    transform(f, re, im, false);
    const slot = histPos % partitions;
    xRe[slot].set(re);
    xIm[slot].set(im);

    // 频域累加
    accRe.fill(0);
    accIm.fill(0);
    for (let p = 0; p < partitions; p++) {
      let idx = histPos - p;
      while (idx < 0) idx += partitions;
      const xr = xRe[idx], xi = xIm[idx], hr = hRe[p], hi = hIm[p];
      for (let k = 0; k < FFT; k++) {
        accRe[k] += hr[k] * xr[k] - hi[k] * xi[k];
        accIm[k] += hr[k] * xi[k] + hi[k] * xr[k];
      }
    }

    transform(f, accRe, accIm, true);
    for (let i = 0; i < BLOCK; i++) {
      out[blockStart + i] = accRe[i] + tail[i];
      tail[i] = accRe[i + BLOCK];
    }
    histPos = (histPos + 1) % partitions;
  }
  return out;
}

function convolveNaive(ir, input) {
  const out = new Float64Array(input.length);
  for (let n = 0; n < input.length; n++) {
    let sum = 0;
    for (let k = 0; k < ir.length && k <= n; k++) sum += ir[k] * input[n - k];
    out[n] = sum;
  }
  return out;
}

// ---- 跑三个用例 ----
let failed = 0;
function compare(name, ir, input) {
  const fast = convolvePartitioned(ir, input);
  const slow = convolveNaive(ir, input);
  let maxDiff = 0;
  let at = -1;
  for (let i = 0; i < input.length; i++) {
    const d = Math.abs(fast[i] - slow[i]);
    if (d > maxDiff) { maxDiff = d; at = i; }
  }
  const ok = maxDiff < 1e-3;
  if (!ok) failed++;
  console.log(`${ok ? '✅' : '❌'} ${name}  最大误差 ${maxDiff.toExponential(2)}${ok ? '' : `（第 ${at} 个样本）`}`);
  return ok;
}

// 1) 单点脉冲 = 恒等
compare('单点脉冲（应等于输入）', Float64Array.from([1]), Float64Array.from({ length: 1024 }, (_, i) => Math.sin(i / 20)));

// 2) 短 IR
const ir1 = Float64Array.from({ length: 300 }, (_, i) => Math.exp(-i / 80));
compare('300 点指数衰减 IR', ir1, Float64Array.from({ length: 2048 }, (_, i) => Math.sin(i / 10) * 0.5));

// 3) 跨多个分区的长 IR（这条最像真实房间）
const ir2 = Float64Array.from({ length: 4000 }, (_, i) => (Math.random() - 0.5) * Math.exp(-i / 900));
compare('4000 点随机衰减 IR（16 个分区）', ir2, Float64Array.from({ length: 8192 }, (_, i) => Math.sin(i / 7) * 0.4));

console.log(failed === 0 ? '\n分区卷积的设计与索引正确' : '\n设计有问题，先修算法再查 C++');
process.exit(failed === 0 ? 0 : 1);
