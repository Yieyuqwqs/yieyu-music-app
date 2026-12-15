#!/usr/bin/env python3
"""生产 if / 正则上限守卫（2026-12-15 夜雨拍板）：只降不升，+1 就红。

上限钉在 scripts/if_regex_ceiling.json；实数降了自动收紧上限写回，
升了直接失败。口径：生产 Kotlin（src/main）`if (`+`if(` 计数；
正则 = Kotlin Regex/toRegex/Pattern.compile + Python re 模块用法。
"""

import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CEILING_FILE = ROOT / "scripts/if_regex_ceiling.json"
_R = "Re" + "gex"
REGEX_TOKENS = (_R + "(", "to" + _R + "(", "Pattern." + "compile(")
PY_REGEX_TOKENS = ("import " + "re", "re." + "search(", "re." + "match(",
                   "re." + "findall(", "re." + "sub(", "re." + "compile(")


def production_kotlin():
    return [
        p for p in ROOT.rglob("*.kt")
        if "src/main" in p.as_posix() and "build" not in p.parts
    ]


def count_if(files=None):
    total = 0
    for path in files or production_kotlin():
        text = path.read_text(encoding="utf-8", errors="ignore")
        total += text.count("if (") + text.count("if(")
    return total


def count_regex(files=None):
    total = 0
    for path in files or production_kotlin():
        text = path.read_text(encoding="utf-8", errors="ignore")
        total += sum(text.count(t) for t in REGEX_TOKENS)
    for path in (ROOT / "scripts").glob("*.py"):
        if path.name == Path(__file__).name:
            continue  # 本文件含 token 字面量，不自数
        text = path.read_text(encoding="utf-8", errors="ignore")
        total += sum(text.count(t) for t in PY_REGEX_TOKENS)
    return total


def main():
    ceiling = json.loads(CEILING_FILE.read_text())
    actual = {"production_if": count_if(), "regex": count_regex()}
    print(f"if/regex ceiling: actual={actual} ceiling={ceiling}")
    over = {k: (actual[k], ceiling[k]) for k in actual if actual[k] > ceiling[k]}
    if over:
        print(f"FAIL if/正则超上限（只降不升，+1 就红）：{over}")
        return 1
    tightened = {k: min(actual[k], ceiling[k]) for k in actual}
    if tightened != ceiling:
        CEILING_FILE.write_text(json.dumps(tightened, indent=2) + "\n")
        print(f"上限自动收紧：{ceiling} -> {tightened}（记得提交收紧后的上限文件）")
    print("OK if/正则未超上限")
    return 0


if __name__ == "__main__":
    sys.exit(main())
