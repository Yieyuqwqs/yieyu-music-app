#!/usr/bin/env python3
"""Spleeter fp16 图变换原型 + 等价验证（为 onnxruntime-mobile 1.18 裁剪算子集铺路）。

背景：内置运行时定版 onnxruntime-mobile 1.18.0（arm64 libonnxruntime.so
3,735,912B），其 CPU 算子集缺 BatchNormalization 与 Constant；官方
sherpa-onnx Spleeter 2-stem fp16 图含 BatchNormalization×11、Constant×102。
变换：BN（推理态）折叠为逐通道仿射 Mul+Add（scale=gamma/sqrt(var+eps)，
shift=beta-mean*scale，形状 [1,C,1,1]，fp16 与图内精度一致），
Constant 节点改为 initializer，死节点与无用 initializer 一并剪掉。

验证：真实音频（sherpa 官方测试片段 qi-feng-le-zh.wav）幅度谱与随机
真实量级幅度谱分别喂原/变换两模型比对输出；再用 sherpa 完整分离管线
比对双轨波形、求和残差与 MUSDB 真值 SDR。结论见 STEM-SEPARATION.md。

前置：pip install onnx onnxruntime sherpa-onnx soundfile numpy
用法：python3 scripts/stem_transform_check.py <模型目录> <qi-feng-le-zh.wav>
      [MUSDB mix.wav voc.wav acc.wav] [--out 变换后模型输出目录]
"""
import argparse
import collections
import json
from pathlib import Path

import numpy as np
import onnx
from onnx import helper, numpy_helper

# STFT 定版参数（与域层 StemPipeline 同口径）：center=false，bins 取前 1024。
N_FFT, HOP, BINS_KEPT, CHUNK_FRAMES = 4096, 1024, 1024, 512


def resolve_tensor(name, initializers, producers):
    """取常量张量：initializer 直达，或沿 Identity 链追溯（bn5-9 的 mean/var 借用 bn4-0）。"""
    seen = set()
    while name not in initializers and name not in seen:
        seen.add(name)
        node = producers.get(name)
        if node is None or node.op_type != "Identity":
            raise KeyError(f"无法解析常量张量 {name}")
        name = node.input[0]
    return numpy_helper.to_array(initializers[name]).astype(np.float64)


def transform(model):
    """原地变换：Constant→initializer，BN→Mul+Add，剪死节点/无用 initializer。返回统计。"""
    graph = model.graph
    initializers = {t.name: t for t in graph.initializer}
    producers = {out: node for node in graph.node for out in node.output}
    stats = collections.Counter()

    kept = []
    for node in graph.node:
        if node.op_type == "Constant":
            tensor = next(a.t for a in node.attribute if a.name == "value")
            tensor.name = node.output[0]
            graph.initializer.append(tensor)
            initializers[tensor.name] = tensor
            stats["constant_to_initializer"] += 1
        elif node.op_type == "BatchNormalization":
            x, gamma, beta, mean, var = node.input
            eps = next(a.f for a in node.attribute if a.name == "epsilon")
            g, b, m, v = (resolve_tensor(n, initializers, producers)
                          for n in (gamma, beta, mean, var))
            scale = g / np.sqrt(v + eps)
            shift = b - m * scale
            shape = [1, scale.size, 1, 1]
            for suffix, values in (("scale", scale), ("shift", shift)):
                name = f"{node.name}.{suffix}"
                graph.initializer.append(numpy_helper.from_array(
                    values.astype(np.float16).reshape(shape), name=name))
            mul_out = f"{node.name}.mul"
            kept.append(helper.make_node("Mul", [x, f"{node.name}.scale"],
                                         [mul_out], name=f"{node.name}/Mul"))
            kept.append(helper.make_node("Add", [mul_out, f"{node.name}.shift"],
                                         list(node.output), name=f"{node.name}/Add"))
            stats["batchnorm_to_affine"] += 1
        else:
            kept.append(node)

    # 剪枝：从图输出沿生产者反向闭包保留可达节点（原图非拓扑序，不能逆序扫一遍）。
    producers = {out: node for node in kept for out in node.output}
    stack = [out.name for out in graph.output]
    alive_ids = set()
    while stack:
        node = producers.get(stack.pop())
        if node is not None and id(node) not in alive_ids:
            alive_ids.add(id(node))
            stack.extend(node.input)
    alive = [node for node in kept if id(node) in alive_ids]
    stats["dead_nodes_pruned"] = len(kept) - len(alive)
    # 原图节点非拓扑序（输入 Cast 在图尾），按依赖重排到 checker/运行时都认的顺序。
    ready = {t.name for t in graph.initializer} | {i.name for i in graph.input}
    ordered, pending = [], list(alive)
    while pending:
        progressed = [n for n in pending
                      if all(name in ready or name == "" for name in n.input)]
        if not progressed:
            missing = sorted({name for n in pending for name in n.input
                              if name and name not in ready})
            raise ValueError(f"图存在环或悬空输入，无法拓扑排序：{missing[:8]}")
        ordered.extend(progressed)
        ready.update(out for n in progressed for out in n.output)
        done = {id(n) for n in progressed}
        pending = [n for n in pending if id(n) not in done]
    del graph.node[:]
    graph.node.extend(ordered)
    alive = ordered

    used = {name for node in alive for name in node.input}
    before = len(graph.initializer)
    kept_inits = [t for t in graph.initializer if t.name in used]
    del graph.initializer[:]
    graph.initializer.extend(kept_inits)
    stats["unused_initializers_pruned"] = before - len(kept_inits)
    return stats


def op_counts(model):
    return dict(sorted(collections.Counter(
        n.op_type for n in model.graph.node).items()))


def magnitude_spectrum(samples):
    """center=false 的 STFT 幅度谱：samples [声道, 采样] → [声道, 帧, 1024]。"""
    window = np.hanning(N_FFT + 1)[:-1].astype(np.float32)  # periodic Hann
    frames = 1 + (samples.shape[1] - N_FFT) // HOP
    strides = (samples.strides[0], HOP * samples.strides[1], samples.strides[1])
    framed = np.lib.stride_tricks.as_strided(
        samples, shape=(samples.shape[0], frames, N_FFT), strides=strides)
    spectrum = np.fft.rfft(framed * window, axis=2)
    return np.abs(spectrum[:, :, :BINS_KEPT]).astype(np.float32)


def run_model(path, x):
    import onnxruntime as ort
    session = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    return session.run(None, {"x": x})[0]


def diff_stats(a, b):
    delta = np.abs(a.astype(np.float64) - b.astype(np.float64))
    return {"max_abs": float(delta.max()), "mean_abs": float(delta.mean()),
            "ref_max_abs": float(np.abs(a).max())}


def sdr_db(ref, est):
    n = min(len(ref), len(est))
    ref, est = ref[:n].astype(np.float64), est[:n].astype(np.float64)
    alpha = np.sum(est * ref) / max(np.sum(ref * ref), 1e-20)
    target = alpha * ref
    return float(10 * np.log10(np.sum(target**2)
                                / max(np.sum((est - target)**2), 1e-20)))


def separate(vocals_path, accompaniment_path, data, sample_rate=44100):
    import sherpa_onnx
    config = sherpa_onnx.OfflineSourceSeparationConfig(
        model=sherpa_onnx.OfflineSourceSeparationModelConfig(
            spleeter=sherpa_onnx.OfflineSourceSeparationSpleeterModelConfig(
                vocals=str(vocals_path), accompaniment=str(accompaniment_path)),
            num_threads=1, debug=False, provider="cpu"))
    separator = sherpa_onnx.OfflineSourceSeparation(config)
    out = separator.process(sample_rate=sample_rate,
                            samples=np.ascontiguousarray(data.T))
    return [np.asarray(s.data, dtype=np.float32).T for s in out.stems]


def separation_report(label, orig_paths, new_paths, mix, truth=None):
    """完整分离比对：双轨波形差、限幅后求和残差，及可选真值 SDR。"""
    orig = separate(*orig_paths, mix)
    new = separate(*new_paths, mix)
    report = {"label": label}
    for stem, before, after in zip(("vocals", "accompaniment"), orig, new):
        report[stem] = {
            "waveform_diff": diff_stats(before, after),
            "equivalence_sdr_db": sdr_db(before, after),
            "peak_before": float(np.abs(before).max()),
            "peak_after": float(np.abs(after).max()),
        }
        if truth is not None:
            report[stem]["truth_sdr_before_db"] = sdr_db(
                truth[stem], np.clip(before, -1, 1))
            report[stem]["truth_sdr_after_db"] = sdr_db(
                truth[stem], np.clip(after, -1, 1))
    for tag, stems in (("before", orig), ("after", new)):
        summed = np.clip(stems[0], -1, 1) + np.clip(stems[1], -1, 1)
        residual = mix[:len(summed)] - summed
        report[f"residual_db_clipped_{tag}"] = float(
            10 * np.log10(np.mean(residual.astype(np.float64)**2)))
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("model_dir", type=Path)
    parser.add_argument("clip", type=Path, help="真实音频 wav（立体声 44.1kHz）")
    parser.add_argument("musdb", nargs="*", type=Path,
                        help="可选：MUSDB mix.wav voc.wav acc.wav 真值三件套")
    parser.add_argument("--out", type=Path, default=Path("/tmp/stem-transformed"))
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)

    import soundfile as sf
    clip, rate = sf.read(str(args.clip), dtype="float32", always_2d=True)
    assert rate == 44100 and clip.shape[1] == 2, "需要立体声 44.1kHz 真实片段"

    # 真实幅度谱输入：前 2 块 × 512 帧（约 23.8s），形状 [2, 2, 512, 1024]。
    spectrum = magnitude_spectrum(clip.T)
    splits = spectrum.shape[1] // CHUNK_FRAMES
    real_x = spectrum[:, :splits * CHUNK_FRAMES].reshape(
        2, splits, CHUNK_FRAMES, BINS_KEPT).copy()
    # 随机输入：量级与真实谱 RMS 对齐的半正态幅度，避免拿假量级测等价。
    rng = np.random.default_rng(20261214)
    random_x = (np.abs(rng.standard_normal(real_x.shape))
                * float(np.sqrt(np.mean(real_x.astype(np.float64)**2)))
                ).astype(np.float32)

    result = {"spectrum_rms": float(np.sqrt(np.mean(real_x.astype(np.float64)**2))),
              "spectrum_max": float(real_x.max()), "models": {}}
    orig_paths, new_paths = [], []
    for stem in ("vocals", "accompaniment"):
        orig_path = args.model_dir / f"{stem}.fp16.onnx"
        new_path = args.out / f"{stem}.fp16.transformed.onnx"
        model = onnx.load(str(orig_path))
        before_ops = op_counts(model)
        stats = transform(model)
        onnx.checker.check_model(model)
        onnx.save(model, str(new_path))
        entry = {"ops_before": before_ops, "ops_after": op_counts(model),
                 "transform": dict(stats),
                 "size_before": orig_path.stat().st_size,
                 "size_after": new_path.stat().st_size}
        for tag, x in (("real_spectrum", real_x), ("random_spectrum", random_x)):
            entry[tag] = diff_stats(run_model(orig_path, x),
                                    run_model(new_path, x))
        result["models"][stem] = entry
        orig_paths.append(orig_path)
        new_paths.append(new_path)

    result["separation"] = [separation_report(
        "qi-feng-le-zh", orig_paths, new_paths, clip)]
    if len(args.musdb) == 3:
        mix, _ = sf.read(str(args.musdb[0]), dtype="float32", always_2d=True)
        truth = {}
        for stem, path in zip(("vocals", "accompaniment"), args.musdb[1:]):
            truth[stem], _ = sf.read(str(path), dtype="float32", always_2d=True)
        result["separation"].append(separation_report(
            "musdb-truth", orig_paths, new_paths, mix, truth))

    print(json.dumps(result, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
