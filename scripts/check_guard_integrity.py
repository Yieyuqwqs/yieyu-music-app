#!/usr/bin/env python3
"""防改卷检查（2026-12-13 夜雨拍板）。

守卫测试住在仓库里，防手滑不防改卷：谁为了绿灯删断言、删测试，
这里先红。口径是只许涨不许跌——scripts/guard_floor.json 钉住
当前测试数与断言数下限，低于下限 CI 直接失败；正当新增测试后
把下限同步上调，下调下限本身会在 diff 里一眼可见，需夜雨拍板。

覆盖面：Python 守卫（scripts/test_logic.py 的 test 方法数与
self.assert 数）+ Kotlin 单测（全部 src/test 下 @Test 数与
assert 数）。形式化证明的界与断言由 formal 门禁自身守卫，
不在此重复计数。
"""

import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FLOOR_PATH = ROOT / "scripts/guard_floor.json"


def count_python_guard():
    src = (ROOT / "scripts/test_logic.py").read_text(encoding="utf-8")
    return {
        "python_tests": src.count("def test_"),
        "python_asserts": src.count("self.assert"),
    }


def count_kotlin_tests():
    tests = 0
    asserts = 0
    for path in sorted(ROOT.glob("**/src/test/**/*.kt")):
        src = path.read_text(encoding="utf-8")
        tests += src.count("@Test")
        asserts += src.count("assert")
    return {"kotlin_tests": tests, "kotlin_asserts": asserts}


def count_settings_search_entries():
    """设置搜索注册表条目数：地板只涨，删条目先在这里红。"""
    index = ROOT / "app/src/main/java/com/yieyu/music/SettingsSearchIndex.kt"
    if not index.exists():
        return {"settings_search_entries": 0}
    src = index.read_text(encoding="utf-8")
    # 无正则扫描：SettingsSearchEntry( 后（可隔空白）id = " 才算一条
    count, pos = 0, 0
    while True:
        at = src.find("SettingsSearchEntry(", pos)
        if at < 0:
            break
        i = at + len("SettingsSearchEntry(")
        while i < len(src) and src[i] in " \t\r\n":
            i += 1
        if src.startswith('id = "', i):
            count += 1
        pos = at + len("SettingsSearchEntry(")
    return {"settings_search_entries": count}


def main():
    floor = json.loads(FLOOR_PATH.read_text(encoding="utf-8"))
    actual = {**count_python_guard(), **count_kotlin_tests(),
              **count_settings_search_entries()}
    failures = [
        f"{key}: 实际 {actual[key]} < 下限 {floor[key]}（断言/测试被删减？）"
        for key in sorted(floor)
        if actual.get(key, 0) < floor[key]
    ]
    for key in sorted(actual):
        print(f"guard-integrity {key}={actual[key]} floor={floor.get(key)}")
    if failures:
        print("防改卷检查失败：守卫强度只许涨不许跌", file=sys.stderr)
        for failure in failures:
            print(f"  {failure}", file=sys.stderr)
        return 1
    print("防改卷检查通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
