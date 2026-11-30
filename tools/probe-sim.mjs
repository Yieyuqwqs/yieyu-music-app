#!/usr/bin/env node
// 假无损鉴别器的本地等价验证（两秒出结论，不用等 5 分钟模拟器）
//
// 为什么有这个文件（2026-12-01，CI #451 三条仪器测试全红之后）：
// 判墙算法是纯数值逻辑，改一个阈值就要等一轮模拟器才能知道对错，
// 一轮 5~10 分钟。这个脚本用 JS 复刻 dsp/lossless_probe.h 的**同一套算法**
// （同一窗、同一 FFT 长度、同一起扫区间、同一阈值），本地立刻看到截止点。
//
// 它不能替代仪器测试（C++/JNI 那层还是要真机跑），它的职责是：
// 算法改了之后，先在本地把四种典型频谱跑一遍，别拿 CI 当调试器。
//
//   用法：node tools/probe-sim.mjs        # 期望全部 ✅，退出码 0
//
// 注意：合成信号**必须按正弦根数分摊幅度**。41 根 1800 的正弦加起来能到 7 万，
// 超过 Int16 的 32767 就削顶；削顶是宽带失真，会把频谱涂到奈奎斯特，
// 于是"17k 截断"被自己的削顶判成"真无损"——CI #451 的真正原因就是这个。

const SR = 44100;
const FFT = 4096;
const BINS = FFT / 2 + 1;
const BIN_HZ = SR / FFT;

// ---- 与 C++ 保持一致的参数（改了这里也要改 lossless_probe.h） ----
const THRESHOLD_DB = -55.0;   // 比峰值低 55dB 以上就不算"有内容"
const SCAN_LO_HZ = 8000.0;
const SCAN_HI_HZ = 21000.0;
const VERDICT_TRUE_HZ = 19500.0;
const VERDICT_320_HZ = 16000.0;
const VERDICT_MID_HZ = 14500.0;

function fft(re, im) {
  const n = re.length;
  for (let i = 1, j = 0; i < n; i++) {
    let bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) {
      [re[i], re[j]] = [re[j], re[i]];
      [im[i], im[j]] = [im[j], im[i]];
    }
  }
  for (let len = 2; len <= n; len <<= 1) {
    const angle = (-2 * Math.PI) / len;
    const wr = Math.cos(angle);
    const wi = Math.sin(angle);
    for (let i = 0; i < n; i += len) {
      let cr = 1;
      let ci = 0;
      for (let k = 0; k < len / 2; k++) {
        const a = i + k;
        const b = a + len / 2;
        const vr = re[b] * cr - im[b] * ci;
        const vi = re[b] * ci + im[b] * cr;
        const ur = re[a];
        const ui = im[a];
        re[a] = ur + vr;
        im[a] = ui + vi;
        re[b] = ur - vr;
        im[b] = ui - vi;
        const nr = cr * wr - ci * wi;
        ci = cr * wi + ci * wr;
        cr = nr;
      }
    }
  }
}

const window = new Float64Array(FFT);
for (let i = 0; i < FFT; i++) window[i] = 0.5 - 0.5 * Math.cos((2 * Math.PI * i) / (FFT - 1));

/**
 * 合成带限信号：1k~limitHz 每 400Hz 一条正弦，幅度按根数分摊，首尾 50ms 淡入淡出。
 *
 * 两个必须遵守的细节（都是 CI 教我的，见 AUDIO-CORE.md 第八节）：
 * ① 幅度按根数分摊，否则叠加超过 Int16 上限就削顶；
 * ② 在 double 里累加、最后只四舍五入一次。逐根 Math.trunc 再相加，
 *    每根都带一个 ≤1LSB 的截断误差，41 根叠起来就是几十 LSB 的谐波——
 *    7kHz 的三次谐波正好落在 21kHz，扫描上界因此"有内容"，墙被判没。
 */
function bandLimited(seconds, limitHz) {
  const frames = Math.floor(SR * seconds);
  const signal = new Float64Array(frames);
  const freqs = [];
  for (let f = 1000; f <= limitHz; f += 400) freqs.push(f);
  const amplitude = Math.min(1800, 12000 / Math.max(1, freqs.length));
  for (const f of freqs) {
    const step = (2 * Math.PI * f) / SR;
    for (let i = 0; i < frames; i++) signal[i] += Math.sin(step * i) * amplitude;
  }
  const fade = Math.min(Math.floor(frames / 4), Math.floor(SR / 20));
  for (let i = 0; i < fade; i++) {
    const gain = i / fade;
    signal[i] *= gain;
    signal[frames - 1 - i] *= gain;
  }
  return Int16Array.from(signal, (v) => Math.max(-32768, Math.min(32767, Math.round(v))));
}

const binOf = (hz) => Math.max(0, Math.min(BINS - 1, Math.round(hz / BIN_HZ)));

/** 等价于 LosslessProbe：累加功率谱 → 峰值基准判墙 → 分档 */
function analyze(limitHz, seconds = 12) {
  const pcm = bandLimited(seconds, limitHz);
  const power = new Float64Array(BINS);
  let frames = 0;
  for (let off = 0; off + FFT <= pcm.length; off += FFT) {
    const re = new Float64Array(FFT);
    const im = new Float64Array(FFT);
    for (let i = 0; i < FFT; i++) re[i] = (pcm[off + i] / 32768) * window[i];
    fft(re, im);
    for (let b = 0; b < BINS; b++) power[b] += re[b] * re[b] + im[b] * im[b];
    frames++;
  }

  const smooth = (bin) => {
    const lo = Math.max(0, bin - 1);
    const hi = Math.min(BINS - 1, bin + 1);
    let sum = 0;
    for (let b = lo; b <= hi; b++) sum += power[b];
    return sum / (hi - lo + 1);
  };

  let peak = 0;
  for (let b = binOf(200); b < BINS; b++) peak = Math.max(peak, smooth(b));
  if (peak <= 0) return { cutoff: 0, verdict: 'UNKNOWN', frames };

  const scanLo = binOf(SCAN_LO_HZ);
  const scanHi = binOf(Math.min((SR / 2) * 0.98, SCAN_HI_HZ));
  let cutoff = 0;
  for (let b = scanHi; b >= scanLo; b--) {
    const db = 10 * Math.log10((smooth(b) + 1e-30) / (peak + 1e-30));
    if (db > THRESHOLD_DB) {
      cutoff = b * BIN_HZ;
      break;
    }
  }
  let verdict = 'UNKNOWN';
  if (cutoff >= VERDICT_TRUE_HZ) verdict = 'TRUE';
  else if (cutoff >= VERDICT_320_HZ) verdict = '320';
  else if (cutoff >= VERDICT_MID_HZ) verdict = 'MID';
  else if (cutoff > 0) verdict = 'LOW';
  return { cutoff: Math.round(cutoff), verdict, frames };
}

/**
 * 合成信号纯度检查：墙以上不该有任何东西。
 *
 * 为什么单独要这条：CI #451（削顶）和 #452（逐根截断）都是**信号自己带脏**
 * 导致"判不出墙"，算法其实没错。所以除了验证算法，还要验证测试信号：
 * 拿 limitHz 以上 600Hz 起的最高 bin，相对全曲峰值必须低于 -60dB。
 * 逐根截断那种写法在这里会掉到 -55dB 附近，一跑就露馅。
 */
function generatorPurity(limitHz) {
  const pcm = bandLimited(12, limitHz);
  const power = new Float64Array(BINS);
  for (let off = 0; off + FFT <= pcm.length; off += FFT) {
    const re = new Float64Array(FFT);
    const im = new Float64Array(FFT);
    for (let i = 0; i < FFT; i++) re[i] = (pcm[off + i] / 32768) * window[i];
    fft(re, im);
    for (let b = 0; b < BINS; b++) power[b] += re[b] * re[b] + im[b] * im[b];
  }
  let peak = 0;
  for (let b = 1; b < BINS; b++) peak = Math.max(peak, power[b]);
  const from = binOf(limitHz + 600);
  let worst = 0;
  for (let b = from; b < BINS; b++) worst = Math.max(worst, power[b]);
  return peak > 0 ? 10 * Math.log10(worst / peak) : -200;
}

const cases = [
  { name: '满频段 20k', limit: 20000, want: 'TRUE' },
  { name: '17k 截断', limit: 17000, want: '320' },
  { name: '14.8k 截断', limit: 14800, want: 'MID' },
  { name: '11.5k 截断', limit: 11500, want: 'LOW' },
];

let failed = 0;
for (const c of cases) {
  const r = analyze(c.limit);
  const ok = r.verdict === c.want;
  if (!ok) failed++;
  console.log(
    `${ok ? '✅' : '❌'} ${c.name.padEnd(12)} 截止 ${String(r.cutoff).padStart(5)}Hz 判 ${r.verdict}（期望 ${c.want}，用了 ${r.frames} 帧）`,
  );
}
for (const c of cases) {
  const db = generatorPurity(c.limit);
  const ok = db < -60;
  if (!ok) failed++;
  console.log(
    `${ok ? '✅' : '❌'} ${(c.name + ' 信号纯度').padEnd(16)} 墙以上最高 ${db.toFixed(1)}dB（要求 < -60dB）`,
  );
}
console.log(failed === 0 ? 'PROBE-SIM PASS' : `PROBE-SIM FAIL（${failed} 条不符）`);
process.exit(failed === 0 ? 0 : 1);
