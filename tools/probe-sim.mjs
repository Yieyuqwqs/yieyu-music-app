#!/usr/bin/env node
// 假无损判决的本地等价验证（3 秒跑完，不用等 5 分钟模拟器）
//
// 这个脚本用 JS 复刻 `core/native/src/main/cpp/dsp/lossless_probe.h` 的**同一套判决**：
//   峰值保持 1/12 倍频程带谱 → 平台电平 → 边缘 → 跌落深度 → 分段一致性 → 0~100 分
// 阈值常量与 C++ 一一对应，selfcheck 规则 37 会盯着两边别漂。
//
// 它替代不了仪器测试（C++/JNI 那层仍要真机跑），它的职责是：
// 改判决逻辑或阈值时，先在本地把四类样本跑一遍，别拿 CI 当调试器。
//
//   用法：node tools/probe-sim.mjs
//
// 合成信号两条铁律（CI #451 / #452 的教训）：
// ① 幅度按正弦根数分摊，否则叠加超过 Int16 上限会削顶；
// ② 在 double 里累加、最后只四舍五入一次，逐根截断会造出落在 21k 的三次谐波。

const SR = 44100;
const FFT = 4096;
const BINS = FFT / 2 + 1;
const BIN_HZ = SR / FFT;
const FRAMES_TOTAL = 1 << 19; // 2^19 帧（≈11.9 秒）：整段 FFT 需要 2 的幂

// ---- 与 C++ 一一对应的判决常量（改动必须两边一起改） ----
const PER_OCTAVE = 12;
const BAND_LO_HZ = 8000.0;
const BAND_HI_HZ = 21000.0;
const PLATEAU_LO_HZ = 1000.0;
const PLATEAU_HI_HZ = 6000.0;
const DROP_REF_DB = 25.0;
const HARD_DROP_DB = 60.0;
const EDGE_TRUE_HZ = 19500.0;
const EDGE_320_HZ = 15800.0;
const EDGE_MID_HZ = 13000.0;
const EDGE_SD_FULL_HZ = 800.0;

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

const prng = (seed) => {
  let s = seed >>> 0;
  return () => ((s = (s * 1664525 + 1013904223) >>> 0) / 4294967296);
};

/** 宽带"音乐"：120 个随机分音（1/f 幅度）+ 慢包络，内容铺到 20k */
function fullBandMusic(n, seed) {
  const rand = prng(seed);
  const out = new Float64Array(n);
  const partials = [];
  for (let k = 0; k < 120; k++) {
    const f = 100 * Math.pow(20000 / 100, rand());
    partials.push([f, 0.9 / Math.pow(f / 100, 0.85), rand() * 2 * Math.PI]);
  }
  for (let i = 0; i < n; i++) {
    const t = i / SR;
    let v = 0;
    for (const [f, a, ph] of partials) v += Math.sin(2 * Math.PI * f * t + ph) * a;
    out[i] = v * (0.65 + 0.35 * Math.sin(2 * Math.PI * 0.6 * t)) * 0.35;
  }
  return out;
}

/** FFT 域整形：硬墙或软滚降 */
function shape(sig, gainFn) {
  const n = sig.length;
  const re = new Float64Array(n);
  const im = new Float64Array(n);
  for (let i = 0; i < n; i++) re[i] = sig[i];
  fft(re, im);
  for (let b = 0; b < n / 2; b++) {
    const g = gainFn((b * SR) / n);
    re[b] *= g;
    im[b] *= g;
    re[n - b] *= g;
    im[n - b] *= g;
  }
  for (let i = 0; i < n; i++) im[i] = -im[i];
  fft(re, im);
  const out = new Float64Array(n);
  for (let i = 0; i < n; i++) out[i] = re[(n - i) % n] / n;
  return out;
}

function toPcm(sig, seed, dither) {
  const rand = prng(seed);
  return Int16Array.from(sig, (v) => {
    const value = v * 12000 + (dither ? rand() - rand() : 0);
    return Math.max(-32768, Math.min(32767, Math.round(value)));
  });
}

/** 每帧功率谱，外加 4 段分段谱（对应 C++ 的 chunk_power_） */
function spectraOf(pcm) {
  const power = new Float64Array(BINS);
  const chunks = Array.from({ length: 4 }, () => new Float64Array(BINS));
  const chunkFrames = [0, 0, 0, 0];
  let frames = 0;
  for (let off = 0; off + FFT <= pcm.length; off += FFT) {
    const re = new Float64Array(FFT);
    const im = new Float64Array(FFT);
    for (let i = 0; i < FFT; i++) re[i] = (pcm[off + i] / 32768) * window[i];
    fft(re, im);
    const c = frames % 4;
    for (let b = 0; b < BINS; b++) {
      const p = re[b] * re[b] + im[b] * im[b];
      power[b] += p;
      chunks[c][b] += p;
    }
    chunkFrames[c]++;
    frames++;
  }
  return { power, chunks, chunkFrames, frames };
}

const binOf = (hz) => Math.max(0, Math.min(BINS - 1, Math.round(hz / BIN_HZ)));

function bandsOf(power, loHz, hiHz) {
  const ratio = Math.pow(2, 1 / PER_OCTAVE);
  const bands = [];
  for (let f = loHz; f < hiHz; f *= ratio) {
    const lo = binOf(f);
    const hi = binOf(f * ratio);
    let peak = 0;
    for (let b = lo; b <= hi && b < BINS; b++) peak = Math.max(peak, power[b]);
    bands.push({ lo: f, power: peak });
  }
  return bands;
}

/** 与 C++ profile_of 等价 */
function profileOf(power) {
  let peak = 0;
  for (let b = binOf(200); b < BINS; b++) peak = Math.max(peak, power[b]);
  if (peak <= 0) return { edgeHz: 0, dropDb: 0, valid: false };
  const db = (p) => 10 * Math.log10((p + 1e-30) / (peak + 1e-30));

  const reference = bandsOf(power, PLATEAU_LO_HZ, PLATEAU_HI_HZ);
  const plateau = Math.max(...reference.map((x) => db(x.power)));
  const level = plateau - DROP_REF_DB;

  const scan = bandsOf(power, BAND_LO_HZ, Math.min(BAND_HI_HZ, (SR / 2) * 0.98));
  let edgeHz = 0;
  for (let i = scan.length - 1; i >= 0; i--) {
    if (db(scan[i].power) < level) {
      edgeHz = scan[i].lo;
      continue;
    }
    break;
  }
  const top = scan.slice(-3).map((x) => db(x.power)).sort((a, b) => a - b);
  const floorDb = top.length ? top[Math.floor(top.length / 2)] : -200;
  return { edgeHz: Math.round(edgeHz), dropDb: plateau - floorDb, valid: edgeHz > 0 };
}

function chunkConsistency(chunks, chunkFrames) {
  const edges = [];
  for (let c = 0; c < 4; c++) {
    if (chunkFrames[c] < 4) continue;
    const p = profileOf(chunks[c]);
    if (p.valid) edges.push(p.edgeHz);
  }
  if (edges.length < 2) return 1;
  const mean = edges.reduce((a, b) => a + b, 0) / edges.length;
  const sd = Math.sqrt(edges.reduce((a, b) => a + (b - mean) ** 2, 0) / edges.length);
  return Math.max(0, Math.min(1, 1 - sd / EDGE_SD_FULL_HZ));
}

/** 与 C++ report() 等价：返回 { verdict, score, edgeHz, dropDb } */
function judge({ power, chunks, chunkFrames, frames }) {
  if (frames < 4) return { verdict: 'UNKNOWN', score: 0, edgeHz: 0, dropDb: 0 };
  const prof = profileOf(power);
  if (!prof.valid) return { verdict: 'UNKNOWN', score: 0, edgeHz: 0, dropDb: 0 };

  const consistency = chunkConsistency(chunks, chunkFrames);
  const dataFactor = Math.min(1, 1); // 12 秒样本，取满
  const dropFactor = Math.max(0, Math.min(1, (prof.dropDb - 20) / 60));
  const scoreOf = (v) => Math.max(0, Math.min(100, Math.round(v * 100)));
  const hard = prof.dropDb >= HARD_DROP_DB;

  let verdict;
  let score;
  if (prof.edgeHz >= EDGE_TRUE_HZ) {
    verdict = 'TRUE';
    score = scoreOf(0.45 + 0.35 * consistency + 0.2 * dataFactor);
  } else if (!hard) {
    verdict = 'SOFT';
    score = scoreOf(0.2 + 0.3 * consistency + 0.1 * dataFactor);
  } else {
    verdict = prof.edgeHz >= EDGE_320_HZ ? '320' : prof.edgeHz >= EDGE_MID_HZ ? 'MID' : 'LOW';
    score = scoreOf(0.45 * dropFactor + 0.35 * consistency + 0.2 * dataFactor);
  }
  return { verdict, score, edgeHz: prof.edgeHz, dropDb: prof.dropDb, hard };
}

/* ---------------- 样本：四类 ---------------- */
const music = fullBandMusic(FRAMES_TOTAL, 999);
const samples = {
  真无损: toPcm(music, 7, true),
  '320k 风': toPcm(shape(music, (hz) => (hz <= 16000 ? 1 : 0)), 11, false),
  '128k 风': toPcm(shape(music, (hz) => (hz <= 11500 ? 1 : 0)), 13, false),
  软滚降母带: toPcm(shape(music, (hz) => 1 / Math.sqrt(1 + Math.pow(hz / 15000, 4))), 17, true),
};

const cases = [
  { name: '真无损', want: 'TRUE' },
  { name: '320k 风', want: '320' },
  { name: '128k 风', want: 'LOW' },
  { name: '软滚降母带', want: 'SOFT' },
];

let failed = 0;
for (const c of cases) {
  const r = judge(spectraOf(samples[c.name]));
  const ok = r.verdict === c.want;
  if (!ok) failed++;
  console.log(
    `${ok ? '✅' : '❌'} ${c.name.padEnd(10)} 边缘 ${String(r.edgeHz).padStart(5)}Hz 跌落 ${r.dropDb.toFixed(1).padStart(5)}dB → ${r.verdict} · ${r.score} 分（期望 ${c.want}）`,
  );
}

/* ---------------- 合成信号纯度：墙以上 600Hz 起必须 < -60dB ---------------- */
function purityDb(limitHz) {
  const pcm = toPcm(shape(music, (hz) => (hz <= limitHz ? 1 : 0)), 5, false);
  const { power } = spectraOf(pcm);
  let peak = 0;
  for (let b = 1; b < BINS; b++) peak = Math.max(peak, power[b]);
  let worst = 0;
  for (let b = binOf(limitHz + 600); b < BINS; b++) worst = Math.max(worst, power[b]);
  return peak > 0 ? 10 * Math.log10(worst / peak) : -200;
}

for (const limit of [16000, 11500]) {
  const db = purityDb(limit);
  const ok = db < -60;
  if (!ok) failed++;
  console.log(`${ok ? '✅' : '❌'} 墙 ${limit}Hz 信号纯度 ${db.toFixed(1)}dB（要求 < -60dB）`);
}

console.log(failed === 0 ? 'PROBE-SIM PASS' : `PROBE-SIM FAIL（${failed} 条不符）`);
process.exit(failed === 0 ? 0 : 1);
