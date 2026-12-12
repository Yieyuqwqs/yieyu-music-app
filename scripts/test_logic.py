#!/usr/bin/env python3
"""Python 逻辑测试（入库版）：解析计划单路语义 + 歌词落点复查。

分工：Python 做测试、Rust 做安全审计（scripts/selfcheck-rs）。
本脚本不冒充真机结果：它从 Kotlin 源码里实读平台能力标记，
再用与 ResolvePlan.of / lyricLanding* 同口径的镜像逻辑跑断言，
外加源码接线断言——源码改了口径而镜像没跟上，这里先红，
免得白等一轮 CI 才发现。Kotlin 单测仍是权威口径，本脚本是
云端快速闸门（compile 作业 preflight 后、Gradle 前跑）。

跑法：python3 scripts/test_logic.py（仓库根目录或任意目录均可）
"""

import re
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

PLATFORMS_KT = ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/repository/MusicSourceSettings.kt"
RESOLVE_KT = ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/repository/ResolvePriority.kt"
LYRIC_KT = ROOT / "core/ui/src/main/java/com/yieyu/core/ui/LyricCenter.kt"
APP_MODULE_KT = ROOT / "app/src/main/java/com/yieyu/music/AppModule.kt"

CHANNELS = ("DIRECT", "GATEWAY", "CUSTOM")
DEFAULT_ORDER = list(CHANNELS)  # ResolveChannel.entries 顺序


def read_platforms():
    """从 MusicSourceSettings.kt 实读每个平台的能力标记。

    只认枚举条目里显式写的 `flag = true`，没写的按 Kotlin 默认 false。
    """
    src = PLATFORMS_KT.read_text(encoding="utf-8")
    body = src[src.index("enum class MusicPlatform"):]
    body = body[: body.index("\n    ;")]
    platforms = {}
    # 条目形态：NAME( ... ), 或 NAME("...", "..."),
    for match in re.finditer(r"\n    ([A-Z][A-Z0-9_]*)\((.*?)\)(?:,|\n)", body, re.S):
        name, args = match.group(1), match.group(2)
        if name in ("PlatformSearchLevel",):
            continue
        platforms[name] = {
            flag: bool(re.search(rf"\b{flag}\s*=\s*true\b", args))
            for flag in ("resolvable", "directPlay", "scriptResolvable")
        }
    return platforms


PLATFORMS = read_platforms()


def supports(platform, channel):
    flags = PLATFORMS[platform]
    return {
        "DIRECT": flags["directPlay"],
        "GATEWAY": flags["resolvable"],
        "CUSTOM": flags["scriptResolvable"],
    }[channel]


def resolve_plan(order, disabled, platform):
    """ResolvePlan.of 的镜像：默认序只走旧单路，用户序尊重排序。"""
    enabled = []
    for channel in order:
        if channel not in enabled and channel not in disabled and supports(platform, channel):
            enabled.append(channel)
    if supports(platform, "GATEWAY") and platform != "QISHUI":
        default_lane = "GATEWAY"
    elif PLATFORMS[platform]["directPlay"]:
        default_lane = "DIRECT"
    else:
        default_lane = None
    if list(order) == DEFAULT_ORDER and default_lane is not None and default_lane in enabled:
        return [default_lane]
    return enabled


def landing_delta(item_offset_px, item_size_px, desired_center_px):
    """lyricLandingDeltaPx 镜像：正=偏下，负=偏上。"""
    return item_offset_px + item_size_px / 2.0 - desired_center_px


def landing_needs_recheck(measured_delta_px, tolerance_px=2.0):
    """lyricLandingNeedsRecheck 镜像：不可见（None）必复查。"""
    return measured_delta_px is None or abs(measured_delta_px) > tolerance_px


class ResolvePlanTest(unittest.TestCase):
    def test_eight_platforms_read_from_source(self):
        self.assertEqual(
            set(PLATFORMS),
            {"NETEASE", "QQ", "KUGOU", "KUWO", "JOOX", "FANQIE", "QISHUI", "BILIBILI"},
        )

    def test_default_single_lane(self):
        # 能听的旧链不动：网关有映射的只走网关，其余走原本能用的直连单路
        expected = {
            "NETEASE": ["GATEWAY"],
            "QQ": ["GATEWAY"],
            "KUGOU": ["GATEWAY"],
            "KUWO": ["GATEWAY"],
            "QISHUI": ["DIRECT"],   # 网关链加密，不走网关
            "BILIBILI": ["DIRECT"],  # 网关无映射
            "JOOX": ["DIRECT"],
            "FANQIE": [],            # 全无实现，空计划如实报未接入
        }
        for platform, plan in expected.items():
            with self.subTest(platform=platform):
                self.assertEqual(resolve_plan(DEFAULT_ORDER, set(), platform), plan)

    def test_default_lane_disabled_falls_to_enabled(self):
        # 用户明确关掉默认单路，其余能用且启用的才串行顶上
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY"}, "QQ"),
            ["DIRECT", "CUSTOM"],
        )
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY", "DIRECT", "CUSTOM"}, "QQ"),
            [],
        )

    def test_user_order_respected(self):
        # 用户排过序（网关排第 3 那种存量序）不擅自改
        order = ["CUSTOM", "DIRECT", "GATEWAY"]
        self.assertEqual(resolve_plan(order, set(), "KUGOU"), order)
        self.assertEqual(
            resolve_plan(order, {"CUSTOM"}, "KUGOU"),
            ["DIRECT", "GATEWAY"],
        )

    def test_unsupported_channel_never_in_plan(self):
        order = ["GATEWAY", "CUSTOM", "DIRECT"]
        self.assertEqual(resolve_plan(order, set(), "BILIBILI"), ["DIRECT"])
        self.assertEqual(resolve_plan(order, set(), "FANQIE"), [])


class LyricLandingTest(unittest.TestCase):
    def test_delta(self):
        self.assertEqual(landing_delta(900, 96, 948.0), 0.0)
        self.assertGreater(landing_delta(1000, 96, 948.0), 0)   # 偏下
        self.assertLess(landing_delta(800, 96, 948.0), 0)       # 偏上

    def test_recheck_tolerance(self):
        self.assertFalse(landing_needs_recheck(0.0))
        self.assertFalse(landing_needs_recheck(2.0))
        self.assertFalse(landing_needs_recheck(-2.0))
        self.assertTrue(landing_needs_recheck(2.1))
        self.assertTrue(landing_needs_recheck(-120.0))
        self.assertTrue(landing_needs_recheck(None))  # 不可见必复查

    def test_recheck_loop_converges_and_is_bounded(self):
        # 模拟 center() 复查：偏出容差就吸附纠偏，最多 3 次防死循环
        for start_delta in (300.0, -300.0, 50.0, None):
            delta, attempts = start_delta, 0
            while landing_needs_recheck(delta) and attempts < 3:
                attempts += 1
                delta = 0.0 if delta is None else delta * 0.1  # 吸附后残差
            self.assertLessEqual(attempts, 3)
            self.assertFalse(landing_needs_recheck(delta))


class SourceWiringTest(unittest.TestCase):
    """源码接线断言：镜像逻辑的口径必须与 Kotlin 源码一致。"""

    def test_resolve_plan_source_semantics(self):
        src = RESOLVE_KT.read_text(encoding="utf-8")
        self.assertIn("order == ResolveChannel.DEFAULT_ORDER", src)
        self.assertIn("platform != MusicPlatform.QISHUI", src)
        self.assertIn("ResolvePlan(listOf(defaultLane))", src)

    def test_app_module_uses_resolve_plan(self):
        src = APP_MODULE_KT.read_text(encoding="utf-8")
        self.assertIn("ResolvePlan.of(order, disabled, song.source)", src)

    def test_lyric_landing_source_semantics(self):
        src = LYRIC_KT.read_text(encoding="utf-8")
        self.assertIn("itemOffsetPx + itemSizePx / 2f - desiredCenterPx", src)
        self.assertIn("measuredDeltaPx == null || abs(measuredDeltaPx) > tolerancePx", src)
        self.assertIn("LANDING_TOLERANCE_PX = 2f", src)
        # 复查真接在 center() 里，不是只定义不用
        self.assertGreaterEqual(src.count("lyricLandingNeedsRecheck("), 2)


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromModule(sys.modules[__name__])
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    print(f"python logic tests: {result.testsRun} run, "
          f"{len(result.failures) + len(result.errors)} failures")
    sys.exit(0 if result.wasSuccessful() else 1)
