#!/usr/bin/env python3
"""Spleeter 2-stem POC 复现：尖峰检查 + 限幅后 SDR（fp16 vs fp32）+ 分窗内存。
前置：pip install sherpa-onnx soundfile；同目录放 sherpa-onnx 官方
spleeter-2stems-fp16 / spleeter-2stems 模型目录、qi-feng-le-zh.wav、
MUSDB18-7-STEMS.zip（改名 musdb7.zip，仅内部测量）。结论见 STEM-SEPARATION.md。"""
import json, resource, subprocess, time, zipfile
from pathlib import Path
import numpy as np
import soundfile as sf
import sherpa_onnx

ROOT = Path(__file__).parent

def make_sep(model_dir, suffix, threads=1):
    cfg = sherpa_onnx.OfflineSourceSeparationConfig(
        model=sherpa_onnx.OfflineSourceSeparationModelConfig(
            spleeter=sherpa_onnx.OfflineSourceSeparationSpleeterModelConfig(
                vocals=str(ROOT / model_dir / f"vocals{suffix}.onnx"),
                accompaniment=str(ROOT / model_dir / f"accompaniment{suffix}.onnx"),
            ), num_threads=threads, debug=False, provider="cpu"))
    return sherpa_onnx.OfflineSourceSeparation(cfg)

def separate(sep, data, sr=44100):
    t0 = time.perf_counter()
    out = sep.process(sample_rate=sr, samples=np.ascontiguousarray(data.T))
    dt = time.perf_counter() - t0
    return [np.asarray(s.data, dtype=np.float32).T for s in out.stems], dt

def sdr(ref, est):
    n = min(len(ref), len(est))
    ref, est = ref[:n].astype(np.float64), est[:n].astype(np.float64)
    alpha = np.sum(est * ref) / max(np.sum(ref * ref), 1e-20)
    t = alpha * ref
    return float(10 * np.log10(np.sum(t**2) / max(np.sum((est - t)**2), 1e-20)))

def spikes(a):
    return {"peak": round(float(np.abs(a).max()), 2),
            "over_1": int(np.sum(np.abs(a) > 1.0)),
            "over_4": int(np.sum(np.abs(a) > 4.0)),
            "samples": int(a.size)}

res = {}
clip, sr = sf.read(str(ROOT / "qi-feng-le-zh.wav"), dtype="float32", always_2d=True)
for label, md, suf in [("fp16", "sherpa-onnx-spleeter-2stems-fp16", ".fp16"),
                       ("fp32", "sherpa-onnx-spleeter-2stems", "")]:
    sep = make_sep(md, suf)
    (voc, acc), dt = separate(sep, clip)
    resid_raw = clip[:len(voc)] - (voc + acc)
    voc_c, acc_c = np.clip(voc, -1, 1), np.clip(acc, -1, 1)
    resid_clip = clip[:len(voc)] - (voc_c + acc_c)
    res[label] = {
        "wall_s_26s_clip_1thread": round(dt, 2),
        "vocals_spikes": spikes(voc), "accomp_spikes": spikes(acc),
        "residual_db_raw": round(float(10*np.log10(np.mean(resid_raw.astype(np.float64)**2))), 1),
        "residual_db_clipped": round(float(10*np.log10(np.mean(resid_clip.astype(np.float64)**2))), 1),
    }
    del sep

# SDR both precisions, clipped estimates (pipeline limiter is part of design)
z = zipfile.ZipFile(ROOT / "musdb7.zip")
tracks = sorted(n for n in z.namelist() if n.startswith("test/") and n.endswith(".stem.mp4"))
pick = tracks[:: max(1, len(tracks) // 20)][:20]
work = ROOT / "musdb_work"; work.mkdir(exist_ok=True)
seps = {"fp16": make_sep("sherpa-onnx-spleeter-2stems-fp16", ".fp16"),
        "fp32": make_sep("sherpa-onnx-spleeter-2stems", "")}
rows = {k: [] for k in seps}
for name in pick:
    src = work / "track.stem.mp4"; src.write_bytes(z.read(name))
    wavs = {}
    for label, idx in (("mix", 0), ("voc", 4)):
        out = work / f"{label}.wav"
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", str(src),
                        "-map", f"0:{idx}", "-ar", "44100", str(out)], check=True)
        wavs[label] = sf.read(str(out), dtype="float32", always_2d=True)[0]
    out = work / "acc.wav"
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", str(src),
                    "-filter_complex", "[0:1][0:2][0:3]amix=inputs=3:normalize=0[a]",
                    "-map", "[a]", "-ar", "44100", str(out)], check=True)
    wavs["acc"] = sf.read(str(out), dtype="float32", always_2d=True)[0]
    for k, sep in seps.items():
        (voc, acc), _ = separate(sep, wavs["mix"])
        rows[k].append({
            "track": Path(name).stem,
            "vocals_sdr_db": round(sdr(wavs["voc"], np.clip(voc, -1, 1)), 2),
            "accomp_sdr_db": round(sdr(wavs["acc"], np.clip(acc, -1, 1)), 2),
            "vocals_over_1": int(np.sum(np.abs(voc) > 1.0)),
        })
for k in seps:
    res[f"sdr_{k}_clipped"] = {
        "tracks": len(rows[k]),
        "vocals_median_db": round(float(np.median([r["vocals_sdr_db"] for r in rows[k]])), 2),
        "accomp_median_db": round(float(np.median([r["accomp_sdr_db"] for r in rows[k]])), 2),
        "vocals_min_db": min(r["vocals_sdr_db"] for r in rows[k]),
        "vocals_max_db": max(r["vocals_sdr_db"] for r in rows[k]),
        "rows": rows[k],
    }

# Chunked processing memory: 240s in 30s windows vs whole-file (v1: 2.2-2.4GB)
long_data = np.tile(clip, (10, 1))[:240 * sr]
sep = seps["fp16"]
t0 = time.perf_counter()
win = 30 * sr
for start in range(0, len(long_data), win):
    separate(sep, long_data[start:start + win])
res["chunked30s_240s_fp16_1thread"] = {
    "wall_s": round(time.perf_counter() - t0, 1),
    "peak_rss_mb": round(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024),
}
print(json.dumps(res, ensure_ascii=False, indent=1))
(ROOT / "poc_results_v2.json").write_text(json.dumps(res, ensure_ascii=False, indent=1))
