#!/usr/bin/env python3
"""出包反编译审计门禁（2026-12-15 夜雨拍板）。

直接解析 APK 内 dex 字符串表（jadx 搜到的就是这张表）+ R8 mapping：
敏感串明文、类名漂移/repackage 是否生效、两包对比漂移率。
不达标退出码非零，CI 不发包。逻辑骨架可读性由 jadx 抽样报告如实呈现，
本脚本不夸大：它只证明命名与接口串不可复用。
用法：check <apk> <mapping> / compare <apkA> <mapA> <apkB> <mapB>
"""

import json
import struct
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))
from gen_jni_register import bridge_classes  # noqa: E402
from obfuscation import load_inventory  # noqa: E402


def dex_strings(data):
    """解析 dex string_ids 表 → 全部字符串（MUTF-8 近似解码足够审计）。"""
    if len(data) < 0x70 or not data.startswith(b"dex\n"):
        return set()
    size, offset = struct.unpack_from("<II", data, 0x38)
    strings = set()
    for i in range(size):
        (at,) = struct.unpack_from("<I", data, offset + i * 4)
        pos = at
        while data[pos] & 0x80:
            pos += 1
        pos += 1
        end = data.index(b"\x00", pos)
        strings.add(data[pos:end].decode("utf-8", "replace"))
    return strings


def build_test_dex(strings):
    """构造最小 dex（仅字符串表）供守卫测试真跑解析器。"""
    header = bytearray(0x70)
    header[:8] = b"dex\n035\x00"
    ids_offset = 0x70
    data_offset = ids_offset + len(strings) * 4
    blob = bytearray()
    offsets = []
    for text in strings:
        offsets.append(data_offset + len(blob))
        raw = text.encode()
        blob.append(len(raw))
        blob += raw + b"\x00"
    struct.pack_into("<II", header, 0x38, len(strings), ids_offset)
    ids = b"".join(struct.pack("<I", o) for o in offsets)
    return bytes(header) + ids + bytes(blob)


def baseline_prof_present(apk_path):
    """Baseline Profile 真进包：assets/dexopt/baseline.prof 存在且非空。

    只加 profileinstaller 依赖或只留 baseline-prof.txt 都不算数——
    AGP 没编进 APK 就没有首启 AOT，审计直接红、不发包。
    """
    with zipfile.ZipFile(apk_path) as zf:
        return any(
            info.filename == "assets/dexopt/baseline.prof"
            and info.file_size > 0
            for info in zf.infolist()
        )


def apk_strings(apk_path):
    strings = set()
    with zipfile.ZipFile(apk_path) as zf:
        for name in zf.namelist():
            if name.startswith("classes") and name.endswith(".dex"):
                strings |= dex_strings(zf.read(name))
    return strings


def plaintext_hits(strings, values):
    """敏感串明文命中：长串子串匹配，短字段名精确匹配防误报（monkey⊃ekey）。"""
    hits = []
    for value in values:
        found = value in strings or (
            len(value) >= 8 and any(value in s for s in strings)
        )
        if found:
            hits.append(value)
    return hits


def class_descriptors(strings):
    return {
        s for s in strings
        if len(s) > 2 and s.startswith("L") and s.endswith(";") and "/" in s
    }


def parse_mapping(path):
    pairs = {}
    for line in Path(path).read_text(encoding="utf-8", errors="replace").splitlines():
        if line and not line[0].isspace() and " -> " in line and line.endswith(":"):
            orig, obf = line[:-1].split(" -> ")
            pairs[orig] = obf
    return pairs


def compare_string_sets(a, b):
    union = a | b
    drift = 1 - len(a & b) / len(union) if union else 0.0
    return {"a": len(a), "b": len(b), "common": len(a & b), "drift_rate": drift}


def cipher_candidates(strings, entries):
    """密文候选：长度与清单条目密文长度吻合的纯 hex 串。"""
    lengths = {2 * (8 + len(e["value"].encode())) for e in entries}
    hex_chars = set("0123456789abcdef")
    return {
        s for s in strings
        if len(s) in lengths and set(s) <= hex_chars
    }


def elf_load_align(data):
    """ELF PT_LOAD 段最大 p_align：16KB 页设备要求段对齐 >=16384。"""
    if len(data) < 64 or not data.startswith(b"\x7fELF"):
        return 0
    is64 = data[4] == 2
    little = data[5] != 2
    fmt = "<" if little else ">"
    aligns = []
    if is64:
        (phoff,) = struct.unpack_from(fmt + "Q", data, 0x20)
        phentsize, phnum = struct.unpack_from(fmt + "HH", data, 0x36)
        for i in range(phnum):
            at = phoff + i * phentsize
            (ptype,) = struct.unpack_from(fmt + "I", data, at)
            (align,) = struct.unpack_from(fmt + "Q", data, at + 48)
            aligns += [align] if ptype == 1 else []
    else:
        (phoff,) = struct.unpack_from(fmt + "I", data, 0x1C)
        phentsize, phnum = struct.unpack_from(fmt + "HH", data, 0x2A)
        for i in range(phnum):
            at = phoff + i * phentsize
            (ptype,) = struct.unpack_from(fmt + "I", data, at)
            (align,) = struct.unpack_from(fmt + "I", data, at + 28)
            aligns += [align] if ptype == 1 else []
    return max(aligns) if aligns else 0


def so_audit(apk, values):
    """native 审计：.so strings 零敏感明文、自有 .so 无 symtab（已 strip）。"""
    report = {
        "so_files": [], "so_plaintext_hits": [], "own_so_has_symtab": False,
        "own_so_align_16k": True, "third_party_so_below_16k": [],
    }
    with zipfile.ZipFile(apk) as zf:
        for name in zf.namelist():
            if not name.endswith(".so"):
                continue
            data = zf.read(name)
            report["so_files"].append(name)
            text = data.decode("utf-8", "ignore")
            report["so_plaintext_hits"] += [
                f"{name}:{v}" for v in values if len(v) >= 8 and v in text
            ]
            if name.endswith("libyieyu_native.so") and b".symtab" in data:
                report["own_so_has_symtab"] = True
            # 16KB 页对齐：自有库不达标阻断发包，第三方先报名单不阻断
            align = elf_load_align(data)
            if name.endswith("libyieyu_native.so"):
                report["own_so_align_16k"] = (
                    report["own_so_align_16k"] and align >= 16384
                )
            elif align < 16384:
                report["third_party_so_below_16k"].append(
                    f"{name}:{align}"
                )
            if name.endswith("libyieyu_native.so"):
                report.setdefault("so_banned_markers", [])
                report["so_banned_markers"] += [
                    f"{name}:{marker}" for marker in BANNED_MARKERS
                    if marker in text
                ]
                report.setdefault("so_jni_symbol_leaks", [])
                for marker in ("Java_com_yieyu_core_nativebridge_Native",
                               "Java_com_yieyu_core_nativebridge_Lyric"):
                    at = text.find(marker)
                    while at >= 0:
                        symbol = text[at:at + 80].split("\x00")[0]
                        if "NativeBind_nativeBind" not in symbol:
                            report["so_jni_symbol_leaks"].append(symbol)
                        at = text.find(marker, at + 1)
    return report


# 误杀/启动门禁阈值（1000 绿口径）：密文总量与壳特征钉死，超了不发包。
MAX_CIPHER_TOTAL_CHARS = 16384
MAX_STATIC_CIPHER_CANDIDATES = 16
MAX_KEPT_CLASSES = 300
# 原始 com/yieyu 描述符白名单：manifest 入口 + JNI 绑定入口，其余必须漂移
ALLOWED_ORIGINAL_DESCRIPTORS = {
    "Lcom/yieyu/music/MusicApp;",
    "Lcom/yieyu/music/MainActivity;",
    "Lcom/yieyu/music/CrashActivity;",
    "Lcom/yieyu/music/MusicAlarmActivity;",
    "Lcom/yieyu/music/DesktopLyricService;",
    "Lcom/yieyu/music/MusicAlarmService;",
    "Lcom/yieyu/music/MusicAlarmReceiver;",
    "Lcom/yieyu/music/MusicAlarmBootReceiver;",
    "Lcom/yieyu/music/TimeCapsuleReceiver;",
    "Lcom/yieyu/music/TimeCapsuleBootReceiver;",
    "Lcom/yieyu/music/widget/NowPlayingWidgetProvider;",
    "Lcom/yieyu/core/nativebridge/NativeBind;",
    # core:player 库 manifest 入口（服务/广播，系统按类名拉起）
    "Lcom/yieyu/core/player/DualEarActionReceiver;",
    "Lcom/yieyu/core/player/DualEarService;",
    "Lcom/yieyu/core/player/service/NotificationActionReceiver;",
    "Lcom/yieyu/core/player/service/PlaybackService;",
}
SHELL_MARKERS = ("InMemoryDexClassLoader", "DexClassLoader")
# 红队 #672 泄漏出口名：dex/.so 出现任一即密钥或算法又回到了可静态拼齐的位置。
# SHA-256/MessageDigest 在 dex 有合法用途（签名校验/备份校验和），不全局禁，
# 敏感路径无算法由守卫测试钉生成源码；这里禁的是出口与半边命名痕迹。
BANNED_MARKERS = (
    "nativeShare", "keyShare", "NativeKeyShare", "dexHalf", "nativeHalf",
    "yieyu.keyshare",
)


def banned_marker_hits(strings):
    """dex 字符串表禁出口名：子串命中即报（方法名原样保留，躲不过改名）。"""
    return sorted(
        marker for marker in BANNED_MARKERS
        if any(marker in text for text in strings)
    )


def native_methods_missing(strings):
    """RegisterNatives 按原名匹配：dex 里缺任一 native 方法名 = 注册失败闪退
    （#665 allowobfuscation 改名实证），审计必须拦下不发包。"""
    expected = {m for _, methods in bridge_classes() for m, _ in methods}
    return sorted(expected - strings)


def check(apk, mapping):
    entries = load_inventory()
    strings = apk_strings(apk)
    hits = plaintext_hits(strings, [e["value"] for e in entries])
    pairs = parse_mapping(mapping)
    renamed = {o: b for o, b in pairs.items() if o != b}
    kept = {o for o, b in pairs.items() if o == b}
    repackaged = [
        b for b in renamed.values() if b.count(".") == 1
    ]
    descriptors = class_descriptors(strings)
    original_names = sorted(
        d for d in descriptors if d.startswith("Lcom/yieyu/")
    )
    so = so_audit(apk, [e["value"] for e in entries])
    cipher_total = sum(2 * (8 + len(e["value"].encode())) for e in entries)
    shell_hits = [m for m in SHELL_MARKERS if any(m in s for s in strings)]
    report = {
        "dex_strings": len(strings),
        "baseline_prof_present": baseline_prof_present(apk),
        "so_files": so["so_files"],
        "so_plaintext_hits": so["so_plaintext_hits"],
        "own_so_has_symtab": so["own_so_has_symtab"],
        "own_so_align_16k": so["own_so_align_16k"],
        "third_party_so_below_16k": so["third_party_so_below_16k"],
        "cipher_total_chars": cipher_total,
        "static_cipher_candidates": len(cipher_candidates(strings, entries)),
        "shell_markers": shell_hits,
        "decoy_present": any(s.endswith(".invalid") or ".invalid/" in s for s in strings),
        "decoy_label_leaks": [
            s for s in strings
            if ".example." in s or "decoy" in s.lower()
        ][:8],
        "decoy_realism": {
            marker: any(marker in s for s in strings)
            for marker in ("/cn/v", "song_id", "timestamp", "sign", "play_url", "region")
        },
        "sensitive_plaintext_hits": hits,
        "mapping_classes": len(pairs),
        "renamed_classes": len(renamed),
        "kept_classes": len(kept),
        "repackage_ratio": len(repackaged) / len(renamed) if renamed else 0.0,
        "original_yieyu_descriptors_in_dex": len(original_names),
        "original_yieyu_sample": original_names[:20],
        "unexpected_original_descriptors": sorted(
            set(original_names) - ALLOWED_ORIGINAL_DESCRIPTORS)[:20],
        "so_jni_symbol_leaks": so.get("so_jni_symbol_leaks", []),
        "dex_banned_markers": banned_marker_hits(strings),
        "so_banned_markers": so.get("so_banned_markers", []),
        "native_methods_missing": native_methods_missing(strings),
        "decoy_class_renamed": pairs.get(
            "com.yieyu.core.domain.util.LegacyApiEndpoints",
            "com.yieyu.core.domain.util.LegacyApiEndpoints")
            != "com.yieyu.core.domain.util.LegacyApiEndpoints",
    }
    print(json.dumps(report, ensure_ascii=False, indent=1))
    ok = (
        report["baseline_prof_present"]
        and not hits
        and not so["so_plaintext_hits"]
        and not so["own_so_has_symtab"]
        and so["own_so_align_16k"]
        and cipher_total <= MAX_CIPHER_TOTAL_CHARS
        and report["static_cipher_candidates"] <= MAX_STATIC_CIPHER_CANDIDATES
        and "InMemoryDexClassLoader" not in shell_hits
        and report["decoy_present"]
        and all(report["decoy_realism"].values())
        and not report["decoy_label_leaks"]
        and len(kept) <= MAX_KEPT_CLASSES
        and not report["unexpected_original_descriptors"]
        and not report["so_jni_symbol_leaks"]
        and not report["dex_banned_markers"]
        and not report["so_banned_markers"]
        and not report["native_methods_missing"]
        and report["decoy_class_renamed"]
        and len(renamed) >= 1000
        and report["repackage_ratio"] >= 0.8
    )
    print("AUDIT PASS" if ok else "AUDIT FAIL：敏感串明文/漂移未生效/baseline.prof 缺失，不发包")
    return 0 if ok else 1


def compare(apk_a, map_a, apk_b, map_b):
    entries = load_inventory()
    strings_a, strings_b = apk_strings(apk_a), apk_strings(apk_b)
    # mapping 只解析一次：逐类重解析 MB 级文件是 O(n^2)，CI 漂移步会挂死
    pairs_a = parse_mapping(map_a)
    kept = {
        "L" + name.replace(".", "/") + ";"
        for name, obf in pairs_a.items() if obf == name
    }
    classes_a = class_descriptors(strings_a) - kept
    classes_b = class_descriptors(strings_b) - kept
    class_report = compare_string_sets(classes_a, classes_b)
    cipher_a = cipher_candidates(strings_a, entries)
    cipher_b = cipher_candidates(strings_b, entries)
    targets_a = set(pairs_a.values())
    targets_b = set(parse_mapping(map_b).values())
    target_report = compare_string_sets(targets_a, targets_b)
    report = {
        "nonkept_class_descriptors": class_report,
        "mapping_target_names": target_report,
        # 多态生成：静态密文串应接近零（只剩第三方库的 hex 哈希）
        "static_cipher_candidates": {"a": len(cipher_a), "b": len(cipher_b)},
    }
    print(json.dumps(report, ensure_ascii=False, indent=1))
    ok = (
        class_report["drift_rate"] >= 0.9
        and target_report["drift_rate"] >= 0.9
        and len(cipher_a) <= MAX_STATIC_CIPHER_CANDIDATES
        and len(cipher_b) <= MAX_STATIC_CIPHER_CANDIDATES
    )
    print("DRIFT PASS" if ok else "DRIFT FAIL：两包未全漂移，不发包")
    return 0 if ok else 1


def main(argv):
    if argv[1] == "check":
        return check(argv[2], argv[3])
    return compare(argv[2], argv[3], argv[4], argv[5])


if __name__ == "__main__":
    sys.exit(main(sys.argv))
