#!/usr/bin/env node
/*
 * 升频内核的设计验证器（纯 JS，不需要编译器）。
 *
 * 把 dsp/hires.h 的多相 sinc 算法在 JS 里等价实现，用 1kHz 正弦跑一遍，
 * 数过零率：正确实现下 1 秒 1kHz 正弦应约 2000 次过零。
 * 如果这里也是 8 万多次，说明算法（相位/窗/归一化）本身有问题，不是 C++ 抄错。
 */
const TAPS = 48;


function buildKernel(L) {
  // sinc 峰值必须落在窗中心：h[j] = sinc(j + frac - D) × Blackman(j)
  // 之前写成 sinc(j + frac)（单边半截核），某些相位的直流增益约等于 0，
  // 归一化时被放大两万倍 → 输出直接爆掉（CI 里那条"过零 85212"就是这么来的）。
  const D = (TAPS - 1) / 2;
  const kernel = new Float32Array(L * TAPS);
  for (let phase = 0; phase < L; phase++) {
    const frac = phase / L;
    let sum = 0;
    const tmp = new Float64Array(TAPS);
    for (let j = 0; j < TAPS; j++) {
      const t = j + frac - D;
      const sinc = Math.abs(t) < 1e-9 ? 1 : Math.sin(Math.PI * t) / (Math.PI * t);
      const w0 = (2 * Math.PI * j) / (TAPS - 1);
      const window = 0.42 - 0.5 * Math.cos(w0) + 0.08 * Math.cos(2 * w0);
      tmp[j] = sinc * window;
      sum += tmp[j];
    }
    const inv = Math.abs(sum) > 0.2 ? 1 / sum : 1;
    for (let j = 0; j < TAPS; j++) kernel[phase * TAPS + j] = tmp[j] * inv;
  }
  return kernel;
}


function resample(inRate, outRate, input) {
  let a = inRate, b = outRate;
  while (b) { const t = a % b; a = b; b = t; }
  const g = a || 1;
  const L = outRate / g, M = inRate / g;
  const step = M / L;
  const kernel = buildKernel(L);
  const histSize = TAPS + 8;
  const hist = new Float64Array(histSize);
  let write = 0, total = 0, nextPos = TAPS;
  const out = [];
  for (let i = 0; i < input.length; i++) {
    hist[write] = input[i];
    write = (write + 1) % histSize;
    total++;
    while (nextPos + TAPS <= total) {
      const n0 = Math.floor(nextPos);
      const frac = nextPos - n0;
      let phase = Math.round(frac * L);
      if (phase >= L) phase = L - 1;
      let acc = 0;
      let slot = ((n0 % histSize) + histSize) % histSize;
      for (let j = 0; j < TAPS; j++) {
        acc += hist[slot] * kernel[phase * TAPS + j];
        slot = slot === 0 ? histSize - 1 : slot - 1;
      }
      out.push(acc);
      nextPos += step;
    }
  }
  return { out, L, M };
}

const inRate = 44100, outRate = 96000, seconds = 1;
const input = new Float64Array(inRate * seconds);
for (let i = 0; i < input.length; i++) input[i] = Math.sin(2 * Math.PI * 1000 * i / inRate) * 0.37;

const { out, L, M } = resample(inRate, outRate, input);
let crossings = 0, prev = 0, peak = 0;
for (const v of out) {
  if ((v > 0 && prev <= 0) || (v < 0 && prev >= 0)) crossings++;
  prev = v;
  peak = Math.max(peak, Math.abs(v));
}
console.log(`L/M = ${L}/${M}  输出样本 ${out.length}（期望 ≈ ${(input.length * outRate / inRate) | 0}）`);
console.log(`过零 ${crossings}（1kHz/1s 期望 ≈ 2000）  峰值 ${peak.toFixed(3)}`);
console.log(crossings > 1000 && crossings < 4000 ? '✅ 频率保住' : '❌ 频率没保住：算法有问题');
