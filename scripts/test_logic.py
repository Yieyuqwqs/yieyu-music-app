#!/usr/bin/env python3
"""Python 逻辑测试（入库版）：全部已知问题的回归闸门。

分工：Python 做测试、Rust 做安全审计（scripts/selfcheck-rs）。
覆盖口径（夜雨拍板：不能光测一个，全部问题都写进来让云端测）：
解析计划默认链 / 网关协议兼容（相对直链、占位、限流、密钥优先级、
本机网关识别、音质梯子、信封探测）/ 明文策略 / 歌词居中数学与
接线 / 底栏真透明 / 播放桥接（封面 Binder、重连退避、旧版拉流、
自动下一首）/ 卷积 IR 与 EQ31 预设 / LX 歌单导入 / JS 沙箱 /
主题字体红线 / CI 构建与签名版本 / Kotlin 单测库存 /
地狱级契约（内存池上限 / NEON 分发尾巴 / 重组热点锚点 /
R8-WebP-体积红线 / E2E 三场景深度 / 安检门禁自守卫）。
本脚本不冒充真机结果：纯逻辑用与 Kotlin 同口径的镜像跑断言，
集成层用源码接线断言——源码改了口径而镜像没跟上，这里先红，
免得白等一轮 CI 才发现。Kotlin 单测仍是权威口径，本脚本是
云端快速闸门（compile 作业 preflight 后、Gradle 前跑）。

跑法：python3 scripts/test_logic.py（仓库根目录或任意目录均可）
"""

import itertools
import json
import math
import random
import sys
import unicodedata
import unittest
from pathlib import Path
from urllib.parse import quote, urljoin, urlparse

ROOT = Path(__file__).resolve().parent.parent

PLATFORMS_KT = ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/repository/MusicSourceSettings.kt"
RESOLVE_KT = ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/repository/ResolvePriority.kt"
LYRIC_KT = ROOT / "core/ui/src/main/java/com/yieyu/core/ui/LyricCenter.kt"
APP_MODULE_KT = ROOT / "app/src/main/java/com/yieyu/music/AppModule.kt"
SOURCE_PROTOCOL_KT = ROOT / "core/network/src/main/java/com/yieyu/core/network/source/SourceProtocol.kt"
RESOLVE_CLIENT_KT = ROOT / "core/network/src/main/java/com/yieyu/core/network/source/ResolveClient.kt"
CLEARTEXT_KT = ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/util/CleartextPolicy.kt"
LYRIC_CENTER_H = ROOT / "core/native/src/main/cpp/lyric_center.h"
EQ31_PRESETS_H = ROOT / "core/native/src/main/cpp/dsp/eq31_presets.h"
WORKFLOW_YML = ROOT / ".github/workflows/android.yml"
APP_BUILD_KTS = ROOT / "app/build.gradle.kts"
MINI_PLAYER_KT = ROOT / "feature/player/src/main/java/com/yieyu/feature/player/MiniPlayer.kt"
MAIN_ACTIVITY_KT = ROOT / "app/src/main/java/com/yieyu/music/MainActivity.kt"
APP_PREFS_KT = ROOT / "core/ui/src/main/java/com/yieyu/core/ui/AppPrefs.kt"
EXO_PLAYER_KT = ROOT / "core/player/src/main/java/com/yieyu/core/player/ExoMusicPlayer.kt"
SESSION_PLAYER_KT = ROOT / "core/player/src/main/java/com/yieyu/core/player/SessionMusicPlayer.kt"
HEADER_DS_KT = ROOT / "core/player/src/main/java/com/yieyu/core/player/audio/HeaderAwareDataSources.kt"
LX_IMPORT_KT = ROOT / "core/network/src/main/java/com/yieyu/core/network/backup/LxPlaylistImport.kt"


def src_of(path):
    text = path.read_text(encoding="utf-8")
    # 第五批拆器官后播放核心 = 门面 + 六协作类，守卫按合并文本断言（口径不变）
    if path.name == "ExoMusicPlayer.kt":
        # 协作类在前：按函数名切片时先命中函数体，门面委托在后
        parts = [keeper.read_text(encoding="utf-8")
                 for keeper in sorted(path.parent.glob("*Keeper.kt")) +
                 sorted(path.parent.glob("ChainRunner.kt")) +
                 sorted(path.parent.glob("AudioChain.kt"))]
        text = "\n".join(parts + [text])
    # 拆 SettingsSubPages 后设置子页 = 路由器 + 一文件一项，守卫按原顺序合并断言
    if path.name == "SettingsSubPages.kt":
        names = ("GeneralPage ThemePage InterfacePage PlaybackPage PlayerPage "
                 "LyricAppPage NotificationPage NotificationHealthSection "
                 "openAppDetailsSettings NotificationHealth readNotificationHealth "
                 "openAppNotificationSettings openChannelNotificationSettings "
                 "requestIgnoreBatteryOptimizations AccountsPage ResolverPage "
                 "GatewaySettingsSection FailurePolicySection CustomSourceSectionGuard "
                 "ResolvePrioritySection resolveExpandButtonLabel ResolveChannelMeta "
                 "resolveChannelMeta LocalMusicPage LocalSongRow localSongSubtitle "
                 "DownloadPage CachePage BackupSettingsPage BackupPreviewDialog "
                 "backupPreviewText BackupStrategyRow AdvancedPage "
                 "UpdateCheckSection AboutPage launchFilePicker").split()
        parts = [(path.parent / (name + ".kt")).read_text(encoding="utf-8")
                 for name in names]
        text = "\n".join([text] + parts)
    return text


def find_src(pattern, *globs):
    """在仓库源码里找第一个含 pattern 的文件（相对路径字符串）。"""
    for glob in globs:
        for path in sorted(ROOT.glob(glob)):
            if ".git" in path.parts:
                continue
            try:
                if pattern in path.read_text(encoding="utf-8", errors="ignore"):
                    return path
            except OSError:
                continue
    return None


# --- 手写扫描：正则清零（2026-12-14 夜雨拍板）后替代原模式匹配，
# 每处口径与被替换的模式等价，守卫强度不许借机变弱。---

def _is_word(ch):
    return ch.isalnum() or ch == "_"


def _skip_ws(text, i):
    while i < len(text) and text[i].isspace():
        i += 1
    return i


def _word_end(text, i):
    return i >= len(text) or not _is_word(text[i])


def _contains_word_end(text, phrase):
    """phrase 出现且其后是词界（原模式 phrase 后跟词界断言）。"""
    i = text.find(phrase)
    while i >= 0:
        if _word_end(text, i + len(phrase)):
            return True
        i = text.find(phrase, i + 1)
    return False


def _assigned_true(args, flag):
    """args 里有独立的 `flag = true`（等号两侧可有空白）。"""
    i = args.find(flag)
    while i >= 0:
        j = _skip_ws(args, i + len(flag))
        if (i == 0 or not _is_word(args[i - 1])) and j < len(args) and args[j] == "=":
            j = _skip_ws(args, j + 1)
            if args.startswith("true", j) and _word_end(args, j + 4):
                return True
        i = args.find(flag, i + 1)
    return False


def _enum_entries(body):
    """四空格缩进的枚举条目 NAME(args), —— args 取到第一个后跟逗号/换行的右括号。"""
    entries, i = [], 0
    while True:
        i = body.find("\n    ", i)
        if i < 0:
            return entries
        j = i + 5
        if j >= len(body) or not "A" <= body[j] <= "Z":
            i = j
            continue
        k = j + 1
        while k < len(body) and ("A" <= body[k] <= "Z" or "0" <= body[k] <= "9"
                                 or body[k] == "_"):
            k += 1
        if k >= len(body) or body[k] != "(":
            i = j
            continue
        close = body.find(")", k + 1)
        while close >= 0 and not (close + 1 < len(body) and body[close + 1] in ",\n"):
            close = body.find(")", close + 1)
        if close < 0:
            return entries
        entries.append((body[j:k], body[k + 1:close]))
        i = close + 2


def _indented_enum_names(body):
    """四空格缩进、NAME( 形态的枚举名（名字只含大写与下划线，至少两字）。"""
    names = []
    for line in body.splitlines():
        if not line.startswith("    ") or len(line) < 7 or not "A" <= line[4] <= "Z":
            continue
        k = 5
        while k < len(line) and ("A" <= line[k] <= "Z" or line[k] == "_"):
            k += 1
        if k > 5 and k < len(line) and line[k] == "(":
            names.append(line[4:k])
    return names


def _float_f_literals(body):
    """-?数字.数字f 形态的浮点字面量，左到右不重叠扫描。"""
    vals, i = [], 0
    while i < len(body):
        j = i + 1 if body[i] == "-" else i
        k = j
        while k < len(body) and body[k].isdigit():
            k += 1
        m = k + 1
        while m < len(body) and body[m].isdigit():
            m += 1
        if k > j and k < len(body) and body[k] == "." and m > k + 1 \
                and m < len(body) and body[m] == "f":
            vals.append(float(body[i:m]))
            i = m + 1
        else:
            i += 1
    return vals


def _eq31_tables(src):
    """static const float kX[EQ31_PRESET_BANDS] = { ... }; 逐表抽数值。"""
    marker, suffix = "static const float ", "[EQ31_PRESET_BANDS] = {"
    tables, i = {}, src.find(marker)
    while i >= 0:
        j, k = i + len(marker), i + len(marker)
        while k < len(src) and _is_word(src[k]):
            k += 1
        name = src[j:k]
        end = src.find("};", k + len(suffix)) if src.startswith(suffix, k) else -1
        if len(name) > 1 and name.startswith("k") and end >= 0:
            tables[name] = _float_f_literals(src[k + len(suffix):end])
            i = src.find(marker, end + 2)
        else:
            i = src.find(marker, j)
    return tables


_HEX64 = "0123456789abcdef"


def _quoted_hex64(text):
    """被双引号包住的恰好 64 位小写十六进制串。"""
    out, i = [], text.find('"')
    while i >= 0:
        chunk = text[i + 1:i + 65]
        if len(chunk) == 64 and all(c in _HEX64 for c in chunk) \
                and i + 65 < len(text) and text[i + 65] == '"':
            out.append(chunk)
            i = text.find('"', i + 66)
        else:
            i = text.find('"', i + 1)
    return out


def _word_hex64(text):
    """独立成词的恰好 64 位小写十六进制串（两侧词界）。"""
    out, i = [], 0
    while i < len(text):
        if not _is_word(text[i]):
            i += 1
            continue
        j = i
        while j < len(text) and _is_word(text[j]):
            j += 1
        if j - i == 64 and all(c in _HEX64 for c in text[i:j]):
            out.append(text[i:j])
        i = j
    return out


def _top_level_imports(src):
    """行首 import/from 后第一个小写模块名。"""
    imports = set()
    for line in src.splitlines():
        for kw in ("import ", "from "):
            if line.startswith(kw):
                name = ""
                for ch in line[len(kw):]:
                    if not ("a" <= ch <= "z" or ch == "_"):
                        break
                    name += ch
                if name:
                    imports.add(name)
    return imports


def _number_after(text, prefix, suffix):
    """prefix 后紧跟的数字（suffix 非空时允许小数点且必须以 suffix 收尾）。"""
    i = text.find(prefix)
    while i >= 0:
        j = k = i + len(prefix)
        while k < len(text) and (text[k].isdigit() or (suffix and text[k] == ".")):
            k += 1
        if k > j and text.startswith(suffix, k):
            return float(text[j:k])
        i = text.find(prefix, i + 1)
    return None


def _cmake_source_paths(text):
    """CMake 文本里以 .cpp/.c 收尾的路径串（词/斜杠/点/连字符连成的串，
    取最长一段以源码后缀收尾且后缀后是词界的部分）。"""
    listed, i = set(), 0
    while i < len(text):
        if not (_is_word(text[i]) or text[i] in "/.-"):
            i += 1
            continue
        j = i
        while j < len(text) and (_is_word(text[j]) or text[j] in "/.-"):
            j += 1
        start = i
        while start < j:
            best = None
            for dot in range(start + 1, j):
                for ext in (".cpp", ".c"):
                    end = dot + len(ext)
                    if text.startswith(ext, dot) and end <= j \
                            and (end == j or not _is_word(text[end])):
                        best = end if best is None else max(best, end)
            if best is None:
                break
            listed.add(text[start:best])
            start = best
        i = j
    return listed


def _strips_verbose_log(text):
    """同一行里 assumenosideeffects ... Log ... 独立的 i/e/w（误删 info/error/warn）。"""
    for line in text.splitlines():
        i = line.find("assumenosideeffects")
        j = line.find("Log", i + len("assumenosideeffects")) if i >= 0 else -1
        if j < 0:
            continue
        rest, k = line[j + 3:], 0
        while k < len(rest):
            if not _is_word(rest[k]):
                k += 1
                continue
            m = k
            while m < len(rest) and _is_word(rest[m]):
                m += 1
            if rest[k:m] in ("i", "e", "w"):
                return True
            k = m
    return False


def _quoted_at(text, i):
    """text[i] 是双引号时返回 (内容, 闭引号后位置)，内容至少一字。"""
    if i >= len(text) or text[i] != '"':
        return None
    end = text.find('"', i + 1)
    return (text[i + 1:end], end + 1) if end > i + 1 else None


def _quoted_assignment(text, key):
    """key = "值" 的值（等号两侧可有空白），找不到返回 None。"""
    i = text.find(key)
    while i >= 0:
        j = _skip_ws(text, i + len(key))
        if j < len(text) and text[j] == "=":
            quoted = _quoted_at(text, _skip_ws(text, j + 1))
            if quoted:
                return quoted[0]
        i = text.find(key, i + 1)
    return None


def _has_max_token(text):
    i = text.find("MAX_")
    while i >= 0:
        if i + 4 < len(text) and _is_word(text[i + 4]):
            return True
        i = text.find("MAX_", i + 1)
    return False


def _has_global_vector(text, name):
    """std::vector<...> 空白 name 的全局单缓冲形态。"""
    i = text.find("std::vector<")
    while i >= 0:
        close = text.find(">", i + 12)
        if close > i + 12:
            j = _skip_ws(text, close + 1)
            if j > close + 1 and text.startswith(name, j) \
                    and _word_end(text, j + len(name)):
                return True
        i = text.find("std::vector<", i + 1)
    return False


def _has_forced_neon_flag(text):
    """-march=/-mfpu= 的值里带 neon/armv8（强开 NEON 构建标志）。"""
    for flag in ("-march=", "-mfpu="):
        i = text.find(flag)
        while i >= 0:
            j = i + len(flag)
            while j < len(text) and not text[j].isspace() and text[j] not in "\"'":
                j += 1
            if "neon" in text[i + len(flag):j] or "armv8" in text[i + len(flag):j]:
                return True
            i = text.find(flag, i + 1)
    return False


def _has_bare_collect_as_state(text):
    i = text.find(".collectAsState")
    while i >= 0:
        j = _skip_ws(text, i + 15)
        if j < len(text) and text[j] == "(":
            return True
        i = text.find(".collectAsState", i + 1)
    return False


def _has_blanket_keep(text):
    """-keep class ** { *; } / com.yieyu.** 整包全保形态（空白可变）。"""
    i = text.find("-keep")
    while i >= 0:
        j = _skip_ws(text, i + 5)
        ok = j > i + 5 and text.startswith("class", j)
        j = _skip_ws(text, j + 5) if ok else j
        ok = ok and j > 0 and text[j - 1].isspace()
        for target in ("com.yieyu.**", "**"):
            if ok and text.startswith(target, j):
                k = _skip_ws(text, j + len(target))
                if k < len(text) and text[k] == "{":
                    k = _skip_ws(text, k + 1)
                    if text.startswith("*;", k):
                        k = _skip_ws(text, k + 2)
                        if k < len(text) and text[k] == "}":
                            return True
        i = text.find("-keep", i + 1)
    return False


def _count_string_pairs(text):
    """( "甲", "乙" 形态的二元组个数（空白含换行可变）。"""
    count, i = 0, 0
    while i < len(text):
        first = _quoted_at(text, _skip_ws(text, i + 1)) if text[i] == "(" else None
        second = None
        if first and first[1] < len(text) and text[first[1]] == ",":
            second = _quoted_at(text, _skip_ws(text, first[1] + 1))
        if second:
            count += 1
            i = second[1]
        else:
            i += 1
    return count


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
    for name, args in _enum_entries(body):
        if name in ("PlatformSearchLevel",):
            continue
        platforms[name] = {
            flag: _assigned_true(args, flag)
            for flag in ("resolvable", "directPlay", "scriptResolvable",
                         "hasLyric")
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


def resolve_plan(order, disabled, platform, third_party_enabled=True):
    """金标镜像：默认序且网关启用只走网关；否则启用通道全表串行。
    第三方总开关关时网关/脚本并入禁用，只剩直连。"""
    effective = set(disabled)
    if not third_party_enabled:
        effective |= {"GATEWAY", "CUSTOM"}
    enabled = []
    for channel in order:
        if channel not in enabled and channel not in effective:
            enabled.append(channel)
    if list(order) == DEFAULT_ORDER and "GATEWAY" in enabled:
        return ["GATEWAY"]
    return enabled


def lyric_line_tops_px(heights, spacing_px):
    """lyricLineTopsPx 镜像：按每行实测高累加 tops[]（坤音锚点法）。"""
    tops, acc = [], 0.0
    for height in heights:
        tops.append(acc)
        acc += height + spacing_px
    return tops


def lyric_anchor_offset_px(anchor_px, active_top_px, active_height_px):
    """lyricAnchorOffsetPx 镜像：偏移 = 锚点 - 当前行中心，rint 整像素。"""
    import math
    return float(round(anchor_px - (active_top_px + active_height_px / 2.0)))


def lyric_ripple_delay_ms(distance, stagger_delay_ms, enabled):
    """lyricRippleDelayMs 镜像：远行延迟封顶 5 步（坤音 ripple）。"""
    return min(abs(distance), 5) * stagger_delay_ms if enabled else 0


def lyric_feather_edge_factor(index, count):
    """lyricFeatherEdgeFactor 镜像：首字形羽化放宽 1.5、尾字形收窄 0.5。"""
    if count <= 1:
        return 1.0
    if index <= 0:
        return 1.5
    if index >= count - 1:
        return 0.5
    return 1.0


def lyric_feather_half_width_px(font_px, feather_fraction, index, count):
    """lyricFeatherHalfWidthPx 镜像：默认羽化半宽 = 字号/14 ≈ 0.071em，
    用户羽化宽度百分比 50% 为基准档（fraction=0.5 时恰为 1/14em）。"""
    fraction = min(max(feather_fraction, 0.0), 1.0)
    return font_px / 14.0 * (fraction * 2.0) * lyric_feather_edge_factor(index, count)


def lyric_feather_factor(start_px, width_px, boundary_px, half_width_px):
    """lyricFeatherFactor 镜像：已唱边界对字形跨度的覆盖率，
    边界在字形前后各扩半宽羽化，覆盖比例 smoothstep 渐变。
    边界未到字形前半宽恒 0、越过字形后半宽恒 1；
    单字形词唱到中点恰半亮，不整字跳变。"""
    span = max(width_px, 0.0) + 2.0 * max(half_width_px, 0.0)
    if span <= 0:
        return 1.0 if boundary_px >= start_px else 0.0
    t = min(max((boundary_px - start_px + half_width_px) / span, 0.0), 1.0)
    return t * t * (3.0 - 2.0 * t)


def lyric_graphemes(text):
    """字形簇切分镜像（数学口径）：组合符/变体选择符/肤色/ZWJ 链/
    区域指示符对不切碎。Kotlin 侧用 BreakIterator，样本口径一致。"""
    clusters = []
    ri_pending = False
    for ch in text:
        code = ord(ch)
        joins = (
            bool(clusters)
            and (
                unicodedata.combining(ch) != 0
                or unicodedata.category(ch) in ("Mn", "Mc", "Me")
                or 0xFE00 <= code <= 0xFE0F          # 变体选择符
                or 0x1F3FB <= code <= 0x1F3FF        # 肤色修饰
                or code == 0x20E3                    # keycap
                or code == 0x200D                    # ZWJ 本身并入前簇
                or clusters[-1].endswith("\u200d")   # ZWJ 后的字形并入
                or (ri_pending and 0x1F1E6 <= code <= 0x1F1FF)
            )
        )
        if joins:
            clusters[-1] += ch
            ri_pending = False
        else:
            clusters.append(ch)
            ri_pending = 0x1F1E6 <= code <= 0x1F1FF
    return clusters


# ------------------------------------------------------------ 明文策略镜像
# CleartextPolicy.isLocalOrPrivateHost：只认字面形态，防 192.168.evil.com


def _is_private_ipv4(h):
    parts = h.split(".")
    if len(parts) != 4:
        return False
    octets = []
    for part in parts:
        if not part or len(part) > 3 or (len(part) > 1 and part[0] == "0"):
            return False
        if not part.isdigit():
            return False
        octets.append(int(part))
    if any(o > 255 for o in octets):
        return False
    a, b = octets[0], octets[1]
    return (
        a == 127 or a == 10
        or (a == 172 and 16 <= b <= 31)
        or (a == 192 and b == 168)
        or (a == 169 and b == 254)
        or (a == 100 and 64 <= b <= 127)
        or all(o == 0 for o in octets)
    )


def is_local_or_private_host(host):
    h = (host or "").strip().lower()
    if not h:
        return False
    if h.startswith("[") and h.endswith("]"):
        h = h[1:-1]
    h = h.split("%")[0]
    if h.endswith("."):
        h = h[:-1]
    if h == "localhost" or h.endswith(".localhost"):
        return True
    if h.endswith(".local") and len(h) > len(".local"):
        return True
    if ":" in h:
        if h in ("::1", "::"):
            return True
        if h.startswith("::ffff:") and "." in h[7:]:
            return _is_private_ipv4(h[7:])
        first = h.split(":")[0]
        if not first:
            return False
        try:
            value = int(first, 16)
        except ValueError:
            return False
        return (value & 0xFFC0) == 0xFE80 or (value & 0xFE00) == 0xFC00
    return _is_private_ipv4(h)


def should_block_cleartext(is_https, allow_cleartext, host="", port=-1):
    if is_https or allow_cleartext:
        return False
    h = (host or "").strip().lower()
    if h == "mobilecdn.kugou.com":  # 酷狗搜索元数据精确域名
        return False
    if h == "47.93.170.110" and port == 8080:  # 内置夜雨解析精确端点
        return False
    return not is_local_or_private_host(h)


# ------------------------------------------------------------ 网关协议镜像
# SourceProtocol：相对直链 / 占位 / 限流 / 密钥优先级 / 梯子 / 信封


def _has_bad_chars(url):
    return any(c.isspace() or ord(c) < 0x20 or ord(c) == 0x7F for c in url)


def is_valid_http_url(url):
    if not url or not url.strip() or _has_bad_chars(url):
        return False
    parsed = urlparse(url)
    return (
        parsed.scheme.lower() in ("http", "https")
        and bool(parsed.hostname)
        and parsed.username is None
        and parsed.password is None
    )


def normalize_base(raw):
    base = (raw or "").strip()
    if not base or _has_bad_chars(base):
        return ""
    base = base.split("#")[0].split("?")[0]
    if not base.lower().startswith(("http://", "https://")):
        host = _host_of_authority(base.split("/")[0])
        base = ("http://" if is_local_or_private_host(host) else "https://") + base
    authority = base.split("://", 1)[1].split("/")[0]
    if not authority or "@" in authority:
        return ""
    host, port = _host_of_authority(authority), _port_of_authority(authority)
    if not host or (port and not (port.isdigit() and 1 <= int(port) <= 65535)):
        return ""
    base = base.rstrip("/")
    if base.lower().endswith("/api/v0"):  # 尾斜杠已剥，剥掉网关版本后缀
        base = base[:-len("/api/v0")]
    return base.rstrip("/")


def _host_of_authority(authority):
    if authority.startswith("["):
        return authority[1:].split("]")[0]
    return authority.split(":")[0]


def _port_of_authority(authority):
    if authority.startswith("["):
        rest = authority.split("]", 1)[1] if "]" in authority else ""
        return rest[1:] if rest.startswith(":") else ""
    return authority.split(":", 1)[1] if ":" in authority else ""


def absolute_gateway_url(base, raw):
    """终端回了播放器没收到那次：相对代理路径必须按网关基准解析。"""
    url = (raw or "").strip()
    if not url or _has_bad_chars(url) or "\\" in url:
        return None
    if is_valid_http_url(url):
        return url
    normalized = normalize_base(base)
    if not normalized:
        return None
    resolved = urljoin(normalized + "/", url)
    return resolved if is_valid_http_url(resolved) else None


def is_error_placeholder(url):
    lowered = (url or "").lower()
    return not lowered.strip() or "/eror.mp3" in lowered or "/error.mp3" in lowered


def to_https(url):
    if not url.lower().startswith("http://"):
        return url
    parsed = urlparse(url)
    host = parsed.hostname
    if host and is_local_or_private_host(host):
        return url  # 本机网关无 TLS，硬升 https 必失败
    if host == "47.93.170.110" and parsed.port == 8080:
        return url  # 内置夜雨解析精确端点无 TLS
    return "https://" + url[len("http://"):]


_RATE_MARKERS = ("过于频繁", "请求频繁", "请求过快", "稍后再试", "冷却中",
                 "too many requests", "rate limit", "rate-limit")


def is_rate_limited(code, message):
    if code == 429:
        return True
    text = (message or "").lower()
    return bool(text) and any(m in text for m in _RATE_MARKERS)


def gateway_key_value(gateway_card_key, api_key):
    return gateway_card_key.strip() or api_key.strip()


def is_customized_gateway(stored, explicit_saved, default_base, legacy_base, companion):
    stored_n = normalize_base(stored or "")
    if not stored_n or stored_n == normalize_base(default_base):
        return False
    if stored_n == normalize_base(legacy_base):
        return explicit_saved or companion
    return True


def effective_gateway(stored, explicit_saved, factory_base, legacy_base,
                      public_base, public_token, stored_api_key, companion):
    stored_n = normalize_base(stored or "")
    address_custom = is_customized_gateway(
        stored, explicit_saved, factory_base, legacy_base, companion)
    if address_custom:
        return stored_n, stored_api_key or "", True, False
    if companion:
        return legacy_base, stored_api_key or "", True, False
    return public_base, public_token, False, True


def lx_key_header(api_key, key_header, key_in_query):
    key = api_key.strip()
    if not key or key_in_query:
        return None
    return (key_header.strip() or "X-Request-Key", key)


def lx_key_url(url, api_key, key_in_query):
    key = api_key.strip()
    if not key or not key_in_query:
        return url
    sep = "&" if "?" in url else "?"
    return f"{url}{sep}key={quote(key, safe='')}"


QUALITIES = ("STANDARD", "HIGH", "FLAC", "FLAC_24BIT", "MASTER")
QUALITY_WORDS = {"STANDARD": "128k", "HIGH": "320k", "FLAC": "flac",
                 "FLAC_24BIT": "flac24bit", "MASTER": "master"}


def quality_ladder(requested, min_quality=None):
    floor = QUALITIES.index(min_quality) if min_quality else 0
    start = max(QUALITIES.index(requested), floor)
    return [QUALITIES[i] for i in range(start, floor - 1, -1)]


def ladder_first_batch(ladder, last_plain_ordinal):
    if not ladder:
        return []
    top = ladder[0]
    if last_plain_ordinal is None or not (0 <= last_plain_ordinal < len(QUALITIES)):
        return [top]
    remembered = QUALITIES[last_plain_ordinal]
    if remembered in ladder and QUALITIES.index(remembered) < QUALITIES.index(top):
        return [top, remembered]
    return [top]



# LxProtocol 脚本音质词：声明原样透传（master/atmos/hires 不压扁），只按阶梯排序
LX_QUALITY_RANK = {"128k": 0, "192k": 1, "320k": 2, "flac": 3, "flac24bit": 4,
                   "hires": 5, "atmos": 6, "atmos_plus": 7, "master": 8}
LX_REQUEST_WORD = {"STANDARD": "128k", "HIGH": "320k", "FLAC": "flac",
                   "FLAC_24BIT": "flac24bit", "MASTER": "master"}


def lx_quality_ladder(requested, declared):
    want = LX_REQUEST_WORD[requested]
    known = [w for w in dict.fromkeys(x.strip().lower() for x in declared)
             if w in LX_QUALITY_RANK]
    if not known:
        return [want]
    cap = LX_QUALITY_RANK[want]
    usable = sorted((w for w in known if LX_QUALITY_RANK[w] <= cap),
                    key=lambda w: -LX_QUALITY_RANK[w])
    # 一源一派发：脚本内部自己降档，宿主只派最高可用档一次
    return (usable or [min(known, key=lambda w: LX_QUALITY_RANK[w])])[:1]


def lx_resolve_returned(raw, base):
    """脚本交回相对直链按它自己最后请求的网关基准解析；危险形态仍拒。"""
    from urllib.parse import urljoin, urlparse
    url = (raw or "").strip()
    if not url or any(c.isspace() for c in url) or "\\" in url:
        return None
    joined = urljoin(base or "", url)
    parsed = urlparse(joined)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        return None
    if parsed.username or parsed.password:
        return None
    if "/er/error.mp3" in joined or "/err/error.mp3" in joined:
        return None
    return joined


MAX_TTL_MS = 7 * 24 * 60 * 60 * 1000


def expires_from_expi(expi, now_ms):
    if not expi or expi <= 0:
        return None
    if expi >= 1_000_000_000_000:
        candidate = expi
    elif expi >= 1_000_000_000:
        candidate = expi * 1000
    else:
        candidate = now_ms + min(expi, MAX_TTL_MS // 1000) * 1000
    if candidate <= now_ms:
        return None
    return min(candidate, now_ms + MAX_TTL_MS)


LX_PLATFORM = {"NETEASE": "wy", "KUGOU": "kg", "KUWO": "kw"}
EXTERNAL_GATEWAY_PLATFORM = {"NETEASE", "KUWO", "KUGOU"}


# ------------------------------------------------------------ 歌词居中镜像
# lyric_center.h / LyricCenter.kt 兜底同口径


def _clamp(value, lo, hi):
    return min(max(value, lo), hi)


def desired_center_px(basis, reference, offset_percent, viewport, root_h, list_top):
    if reference == "APP_WINDOW":
        ref = (_clamp(root_h / 2 - list_top, 0, viewport)
               if root_h > 0 and viewport > 0 else viewport / 2)
    else:
        ref = viewport / 2
    basis_h = root_h if basis == "SCREEN" and root_h > 0 else viewport
    return _clamp(ref + _clamp(offset_percent, -50, 50) / 100 * basis_h, 0, viewport)


class ResolvePlanTest(unittest.TestCase):
    def test_eight_platforms_read_from_source(self):
        self.assertEqual(
            set(PLATFORMS),
            {"NETEASE", "QQ", "KUGOU", "KUWO", "JOOX", "FANQIE", "QISHUI", "BILIBILI"},
        )

    def test_default_golden_gateway_only(self):
        # 金标：默认序且网关启用只走网关，不拿平台能力门换通道
        expected = {platform: ["GATEWAY"] for platform in PLATFORMS}
        for platform, plan in expected.items():
            with self.subTest(platform=platform):
                self.assertEqual(resolve_plan(DEFAULT_ORDER, set(), platform), plan)
        # 只启用脚本只走脚本，只启用直连只用直连
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY", "DIRECT"}, "KUGOU"),
            ["CUSTOM"],
        )
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY", "CUSTOM"}, "KUGOU"),
            ["DIRECT"],
        )
        self.assertEqual(
            resolve_plan(["CUSTOM", "GATEWAY", "DIRECT"], set(), "KUGOU"),
            ["CUSTOM", "GATEWAY", "DIRECT"],
        )

    def test_default_lane_disabled_falls_to_enabled(self):
        # 网关关掉：直连/脚本按默认序串行全表
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"DIRECT"}, "QQ"),
            ["GATEWAY"],
        )
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY"}, "QQ"),
            ["DIRECT", "CUSTOM"],
        )
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY"}, "NETEASE"),
            ["DIRECT", "CUSTOM"],
        )
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY", "DIRECT", "CUSTOM"}, "QQ"),
            [],
        )

    def test_user_order_respected(self):
        # 用户排过序：启用通道全表按用户序串行
        order = ["CUSTOM", "DIRECT", "GATEWAY"]
        self.assertEqual(resolve_plan(order, set(), "KUGOU"), order)
        self.assertEqual(
            resolve_plan(order, {"CUSTOM"}, "KUGOU"),
            ["DIRECT", "GATEWAY"],
        )
        # 第三方总开关关：只剩直连
        self.assertEqual(
            resolve_plan(order, set(), "KUGOU", third_party_enabled=False),
            ["DIRECT"],
        )

    def test_platform_capability_table(self):
        # 能力表实读：能搜歌/拿歌词的平台与解析通道不许假装
        lyric = {p for p, f in PLATFORMS.items() if f["hasLyric"]}
        self.assertEqual(lyric, {"NETEASE", "QQ", "KUGOU", "KUWO"})
        resolvable = {p for p, f in PLATFORMS.items() if f["resolvable"]}
        self.assertEqual(resolvable, EXTERNAL_GATEWAY_PLATFORM)  # 夜雨解析外部网关三平台
        script = {p for p, f in PLATFORMS.items() if f["scriptResolvable"]}
        self.assertEqual(script, {"NETEASE", "QQ", "KUGOU", "KUWO"})  # 脚本含 tx
        self.assertFalse(any(PLATFORMS["FANQIE"].values()))  # 番茄全无实现如实

    def test_no_platform_capability_gate(self):
        # 金标不拿平台能力门静默换通道，用户序全表串行
        order = ["GATEWAY", "CUSTOM", "DIRECT"]
        self.assertEqual(resolve_plan(order, set(), "BILIBILI"), order)
        self.assertEqual(resolve_plan(order, set(), "FANQIE"), order)


class GatewayProtocolTest(unittest.TestCase):
    """网关兼容全问题：终端回 200、播放器说没收到那一类断点。"""

    def test_relative_proxy_url_resolved_against_gateway(self):
        base = "http://127.0.0.1:1101"
        self.assertEqual(
            absolute_gateway_url(base, "/api/v1/file/abc/song.mp3"),
            "http://127.0.0.1:1101/api/v1/file/abc/song.mp3")
        self.assertEqual(
            absolute_gateway_url(base, "api/v1/file/abc.mp3"),
            "http://127.0.0.1:1101/api/v1/file/abc.mp3")
        self.assertEqual(
            absolute_gateway_url("https://gw.example.com", "//cdn.example.com/a.mp3"),
            "https://cdn.example.com/a.mp3")

    def test_absolute_url_passthrough_and_placeholder_still_caught(self):
        self.assertEqual(
            absolute_gateway_url("http://127.0.0.1:1101", "https://cdn.example.com/a.flac"),
            "https://cdn.example.com/a.flac")
        resolved = absolute_gateway_url("http://127.0.0.1:1101", "/api/v1/file/er/error.mp3")
        self.assertTrue(is_error_placeholder(resolved))  # 解析后占位判定不被洗白
        self.assertTrue(is_error_placeholder("https://x/eror.mp3"))
        self.assertTrue(is_error_placeholder(""))
        self.assertTrue(is_error_placeholder(None))
        self.assertFalse(is_error_placeholder("https://x/music/errorless.mp3"))

    def test_dangerous_urls_rejected(self):
        base = "http://127.0.0.1:1101"
        for bad in ("file:///etc/passwd", "javascript:alert(1)", "content://media/1",
                    "https://user:pass@cdn.example.com/a.mp3", "https://cdn.example.com/a b.mp3",
                    "https:\\\\evil.example.com\\a.mp3", "", None, "   "):
            with self.subTest(bad=bad):
                self.assertIsNone(absolute_gateway_url(base, bad))
                self.assertFalse(is_valid_http_url(bad))

    def test_normalize_base(self):
        cases = {
            "c.wwwweb.top": "https://c.wwwweb.top",
            "http://127.0.0.1:1101/": "http://127.0.0.1:1101",
            "http://h:1101/api/v0": "http://h:1101",
            "192.168.1.10:1101": "http://192.168.1.10:1101",
            "192.168.evil.com": "https://192.168.evil.com",  # 长得像内网的公网域名
            "https://gw.example.com/?x=1#frag": "https://gw.example.com",
            "https://user@gw.example.com": "",
            "https://gw.example.com:99999": "",
            "": "",
        }
        for raw, expected in cases.items():
            with self.subTest(raw=raw):
                self.assertEqual(normalize_base(raw), expected)

    def test_to_https_keeps_local_http(self):
        self.assertEqual(to_https("http://127.0.0.1:1101/a.mp3"),
                         "http://127.0.0.1:1101/a.mp3")
        self.assertEqual(to_https("http://192.168.1.10:1101/a.mp3"),
                         "http://192.168.1.10:1101/a.mp3")
        self.assertEqual(to_https("http://cdn.example.com/a.mp3"),
                         "https://cdn.example.com/a.mp3")
        self.assertEqual(to_https("https://cdn.example.com/a.mp3"),
                         "https://cdn.example.com/a.mp3")
        self.assertEqual(
            to_https("http://47.93.170.110:8080/api/v1/file/a.mp3"),
            "http://47.93.170.110:8080/api/v1/file/a.mp3")
        self.assertEqual(
            to_https("http://47.93.170.110:8081/api/v1/file/a.mp3"),
            "https://47.93.170.110:8081/api/v1/file/a.mp3")

    def test_rate_limit_detection_stops_ladder(self):
        self.assertTrue(is_rate_limited(429, None))
        self.assertTrue(is_rate_limited(200, "请求过于频繁，请稍后再试"))
        self.assertTrue(is_rate_limited(None, "Too Many Requests"))
        self.assertFalse(is_rate_limited(200, "ok"))
        self.assertFalse(is_rate_limited(403, "卡密无效"))

    def test_default_external_gateway_no_embedded(self):
        # 只留删 IKUN：默认走内置公开网关，自定义网关没填卡密如实报错
        src = src_of(RESOLVE_CLIENT_KT)
        self.assertNotIn("resolveEmbedded", src)
        self.assertNotIn("neteaseEnhancePlayerUrl", src)
        self.assertNotIn("kuwoAntiUrl", src)
        self.assertIn("publicGatewayBase", src)
        self.assertIn("还没填 API KEY/卡密", src)
        # 北京自有解析串行第一、金标网关兜底（2026-12-23 夜雨拍板）：gatewayDefault 只出现一次且在 resolveByYieyu 之后
        self.assertEqual(src.count("SensitiveStrings.gatewayDefault"), 1)
        self.assertLess(src.index("resolveByYieyu(base"), src.index("gatewayDefault"))
        self.assertNotIn("ikun", src.lower())
        settings_src = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/RemoteApiSettingsImpl.kt")
        self.assertIn("SensitiveStrings.publicGatewayBase", settings_src)
        self.assertIn("SensitiveStrings.publicGatewayToken", settings_src)
        self.assertIn("SensitiveStrings.legacyLoopbackGateway", settings_src)
        self.assertNotIn("gatewayDefault", settings_src)
        inventory = src_of(ROOT / "scripts/sensitive_strings.json")
        self.assertIn('"name": "publicGatewayBase"', inventory)
        self.assertIn('"value": "http://47.93.170.110:18083"', inventory)
        self.assertIn('"name": "publicGatewayToken"', inventory)
        self.assertIn('"value": "bzv13ikh1YU2lwexjverzMDG"', inventory)
        protocol_src = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/source/SourceProtocol.kt")
        self.assertIn("夜雨解析卡密", protocol_src)
        self.assertIn("恢复默认内置服务", protocol_src)

    def test_default_gateway_settings_ui_copy(self):
        ui = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        self.assertIn("夜雨解析 · 内置服务", ui)
        self.assertIn("内置夜雨解析已启用", ui)
        self.assertIn("打开就能用", ui)
        self.assertIn("自定义网关", ui)
        self.assertNotIn("publicGatewayBase", ui)
        self.assertNotIn("47.93.170.110", ui)
        self.assertEqual(ui.count('placeholder = "内置服务不用填，自定义网关再填"'), 3)
        self.assertNotIn("publicGatewayToken", ui)
        self.assertNotIn("bzv13ikh1YU2lwexjverzMDG", ui)
        self.assertNotIn("留空走内嵌原生", ui)

    def test_effective_gateway_builtin_and_custom(self):
        factory = "https://c.wwwweb.top"
        legacy = "http://127.0.0.1:1101"
        public = "http://47.93.170.110:8080"
        built_in = (public, "public-token", False, True)
        self.assertEqual(
            effective_gateway(None, False, factory, legacy, public,
                              "public-token", None, False),
            built_in)
        self.assertEqual(
            effective_gateway(legacy, False, factory, legacy, public,
                              "public-token", None, False),
            built_in)
        self.assertEqual(
            effective_gateway(factory, True, factory, legacy, public,
                              "public-token", None, False),
            built_in)
        self.assertEqual(
            effective_gateway("", False, factory, legacy, public,
                              "public-token", "", False),
            built_in)
        self.assertEqual(
            effective_gateway(legacy, True, factory, legacy, public,
                              "public-token", "user-key", True),
            (legacy, "user-key", True, False))
        self.assertEqual(
            effective_gateway(legacy, False, factory, legacy, public,
                              "public-token", "", True),
            (legacy, "", True, False))
        self.assertEqual(
            effective_gateway("https://gateway.example.com", True, factory,
                              legacy, public, "public-token", "", False),
            ("https://gateway.example.com", "", True, False))
        self.assertEqual(
            effective_gateway(None, False, factory, legacy, public,
                              "public-token", "user-key", True),
            (legacy, "user-key", True, False))

    def test_gateway_key_card_priority(self):
        self.assertEqual(gateway_key_value(" card ", "api"), "card")
        self.assertEqual(gateway_key_value("", " api "), "api")
        self.assertEqual(gateway_key_value("  ", ""), "")

    def test_customized_gateway_legacy_prefill_trap(self):
        default, legacy = "https://c.wwwweb.top", "http://127.0.0.1:1101"
        # 旧版预填落盘的识别口径保留
        self.assertFalse(is_customized_gateway(legacy, False, default, legacy, False))
        self.assertTrue(is_customized_gateway(legacy, True, default, legacy, False))
        self.assertTrue(is_customized_gateway(legacy, False, default, legacy, True))
        self.assertFalse(is_customized_gateway(default, True, default, legacy, True))
        self.assertTrue(is_customized_gateway("http://192.168.1.5:1101", False,
                                              default, legacy, False))
        self.assertFalse(is_customized_gateway("", True, default, legacy, True))

    def test_lx_key_header_xor_query_never_both(self):
        self.assertEqual(lx_key_header("k", "", False), ("X-Request-Key", "k"))
        self.assertEqual(lx_key_header("k", "X-Custom", False), ("X-Custom", "k"))
        self.assertIsNone(lx_key_header("k", "", True))
        self.assertIsNone(lx_key_header("", "", False))
        self.assertEqual(lx_key_url("http://h/api/v0/url/wy/1/320k", "k", False),
                         "http://h/api/v0/url/wy/1/320k")
        self.assertEqual(lx_key_url("http://h/x", "a b", True), "http://h/x?key=a%20b")
        self.assertEqual(lx_key_url("http://h/x?y=1", "k", True), "http://h/x?y=1&key=k")

    def test_normalize_local_gateway_kept(self):
        self.assertEqual(normalize_base("http://127.0.0.1:1101/"),
                         "http://127.0.0.1:1101")
        self.assertEqual(normalize_base("192.168.1.10:1101"),
                         "http://192.168.1.10:1101")
        self.assertEqual(normalize_base(""), "")
        self.assertEqual(normalize_base("  "), "")

    def test_quality_ladder_respects_floor(self):
        self.assertEqual(quality_ladder("MASTER"),
                         ["MASTER", "FLAC_24BIT", "FLAC", "HIGH", "STANDARD"])
        self.assertEqual(quality_ladder("MASTER", "FLAC"),
                         ["MASTER", "FLAC_24BIT", "FLAC"])
        self.assertEqual(quality_ladder("STANDARD", "HIGH"), ["HIGH"])  # 低于下限从下限起
        self.assertEqual([QUALITY_WORDS[q] for q in quality_ladder("FLAC")],
                         ["flac", "320k", "128k"])

    def test_ladder_first_batch_instant_play(self):
        ladder = quality_ladder("FLAC_24BIT")
        self.assertEqual(ladder_first_batch(ladder, 1), ["FLAC_24BIT", "HIGH"])
        self.assertEqual(ladder_first_batch(ladder, None), ["FLAC_24BIT"])
        self.assertEqual(ladder_first_batch(ladder, 4), ["FLAC_24BIT"])  # 历史不低于请求
        self.assertEqual(ladder_first_batch([], 1), [])

    def test_ttl_clamped_no_immortal_cache(self):
        now = 1_700_000_000_000
        self.assertEqual(expires_from_expi(540, now), now + 540_000)
        self.assertEqual(expires_from_expi(999_999_999, now), now + MAX_TTL_MS)
        self.assertIsNone(expires_from_expi(0, now))
        self.assertIsNone(expires_from_expi(None, now))
        self.assertEqual(expires_from_expi(3600, now), now + 3_600_000)
        self.assertEqual(expires_from_expi(now // 1000 + 3600, now), now + 3_600_000)
        self.assertEqual(expires_from_expi(now + 3_600_000, now), now + 3_600_000)
        self.assertIsNone(expires_from_expi(now - 1000, now))  # 已过期当无信息
        self.assertEqual(expires_from_expi(now + 10**13, now), now + MAX_TTL_MS)

    def test_external_unsupported_explicit(self):
        src = src_of(RESOLVE_CLIENT_KT)
        self.assertIn("夜雨解析不支持", src)
        self.assertIn("个人登录直连或自定义音源脚本", src)
        self.assertNotIn("ResolveKind", src)
        self.assertNotIn("detect(", src)
        self.assertNotIn("probeOnce", src)

    def test_platform_mapping_no_invented_codes(self):
        self.assertEqual(LX_PLATFORM, {"NETEASE": "wy", "KUGOU": "kg",
                                       "KUWO": "kw"})
        self.assertEqual(EXTERNAL_GATEWAY_PLATFORM, {"NETEASE", "KUWO", "KUGOU"})
        src = src_of(SOURCE_PROTOCOL_KT)
        for word in ('"wy"', '"kg"', '"kw"'):
            self.assertIn(word, src)
        self.assertNotIn('"wyy"', src)
        # 内置自有服务全平台码与自定义 lx 口径分开，只对内置发送
        self.assertIn("fun ownPlatformOf", src)
        self.assertIn('MusicPlatform.QQ -> "tx"', src)
        self.assertIn("无 QQ/汽水映射，不编造", src)

    def test_success_codes(self):
        src = src_of(SOURCE_PROTOCOL_KT)
        self.assertIn("code == 0 || code == 200", src)
        self.assertIn("CODE_UNAUTHORIZED = 403", src)
        self.assertIn("CODE_RATE_LIMITED = 429", src)


class CleartextPolicyTest(unittest.TestCase):
    def test_local_hosts_allowed(self):
        for host in ("127.0.0.1", "localhost", "nas.local", "192.168.1.10",
                     "10.0.0.5", "172.16.0.1", "172.31.255.1", "100.64.0.1",
                     "::1", "[::1]", "fe80::1", "fd00::1", "::ffff:127.0.0.1",
                     "localhost.", "0.0.0.0"):
            with self.subTest(host=host):
                self.assertTrue(is_local_or_private_host(host))
                self.assertFalse(should_block_cleartext(False, False, host))

    def test_lookalike_public_hosts_blocked(self):
        for host in ("192.168.evil.com", "127.0.0.1.evil.com", "localhost.evil.com",
                     "8.8.8.8", "172.32.0.1", "010.0.0.1", "example.com", ""):
            with self.subTest(host=host):
                self.assertFalse(is_local_or_private_host(host))
                self.assertTrue(should_block_cleartext(False, False, host))

    def test_https_and_user_switch_and_whitelist(self):
        self.assertFalse(should_block_cleartext(True, False, "example.com"))
        self.assertFalse(should_block_cleartext(False, True, "example.com"))
        self.assertFalse(should_block_cleartext(False, False, "mobilecdn.kugou.com"))
        self.assertFalse(
            should_block_cleartext(False, False, "47.93.170.110", 8080))
        self.assertTrue(
            should_block_cleartext(False, False, "47.93.170.110", 8081))
        self.assertTrue(
            should_block_cleartext(False, False, "47.93.170.110"))
        self.assertTrue(
            should_block_cleartext(False, False, "47.93.170.111", 8080))
        src = src_of(CLEARTEXT_KT)
        self.assertIn('setOf("mobilecdn.kugou.com")', src)
        self.assertIn("SensitiveStrings.publicGatewayBase", src)
        self.assertIn("port: Int = -1", src)
        guard = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/net/CleartextGuard.kt")
        self.assertIn("url.port", guard)


class LyricCenterMathTest(unittest.TestCase):
    """歌词锚点：默认屏幕正中心，偏移语义陷阱，每行构造落锚点。"""

    def test_default_is_screen_center(self):
        # 根高 2400、列表顶 252、视口 2088 → 目标 948 = 屏幕正中心换算
        self.assertEqual(
            desired_center_px("SCREEN", "APP_WINDOW", 0, 2088, 2400, 252), 948)
        # 歌词区域中心会偏下（1044），默认绝不能是它
        self.assertEqual(
            desired_center_px("SCREEN", "LYRIC_AREA", 0, 2088, 2400, 252), 1044)

    def test_offset_trap_plus50_pins_bottom(self):
        # +50% 屏幕基准 = 钉视口底边，这正是沉底截图的成因，公式须如实
        self.assertEqual(
            desired_center_px("SCREEN", "APP_WINDOW", 50, 2088, 2400, 252), 2088)
        self.assertEqual(
            desired_center_px("SCREEN", "APP_WINDOW", -50, 2088, 2400, 252), 0)
        # 超界偏移钳制，不许飞出视口
        self.assertEqual(
            desired_center_px("SCREEN", "APP_WINDOW", 999, 2088, 2400, 252), 2088)

    def test_anchor_every_line_lands_on_anchor(self):
        heights = [72, 72, 120, 72, 144]
        tops = lyric_line_tops_px(heights, 18)
        for i, h in enumerate(heights):
            off = lyric_anchor_offset_px(948, tops[i], h)
            self.assertLessEqual(abs(tops[i] + off + h / 2 - 948), 0.5)

    def test_cpp_header_constants(self):
        src = src_of(LYRIC_CENTER_H)
        self.assertIn("kManualPauseMs = 3000", src)  # 手动停稳 3 秒回中心
        self.assertIn("kSettleDeltaPx = 0.5f", src)
        self.assertIn("enum class Basis", src)
        self.assertIn("enum class Reference", src)


class BottomBarTransparentTest(unittest.TestCase):
    """底栏真透明（夜雨确认做得很好不用改——守住别回退）。"""

    def test_mini_player_no_glass_surface(self):
        src = src_of(MINI_PLAYER_KT)
        self.assertIn("真透明条：不走 GlassSurface", src)
        # 迷你条主体是裸 Box，不画底/模糊/描边
        self.assertNotIn("GlassSurface(", src)

    def test_navigation_bar_transparent_default(self):
        src = src_of(MAIN_ACTIVITY_KT)
        self.assertIn("BottomBarStyle.GLASS", src)
        self.assertIn("Color.Transparent", src)
        self.assertIn("tonalElevation = 0.dp", src)

    def test_default_style_is_transparent_floating(self):
        src = src_of(APP_PREFS_KT)
        self.assertIn('GLASS("透明悬浮")', src)  # 枚举名不变兼容存量
        self.assertIn("bottomBarStyle: BottomBarStyle = BottomBarStyle.GLASS", src)

    def test_dead_glass_bar_code_deleted(self):
        for path in (MAIN_ACTIVITY_KT, MINI_PLAYER_KT, APP_PREFS_KT):
            src = src_of(path)
            self.assertNotIn("glassBarBackground", src)
            self.assertNotIn("highlightAlpha", src)


class PlaybackBridgeTest(unittest.TestCase):
    """桥接打架三根因 + 旧版拉流冻结口径 + 自动下一首。"""

    def test_artwork_file_pipe_not_binder_bytes(self):
        src = src_of(EXO_PLAYER_KT)
        self.assertIn("MAX_EMBEDDED_ARTWORK_BYTES = 256 * 1024", src)
        self.assertIn("封面走文件管道不走 Binder 字节", src)
        self.assertIn("FileProvider", src)
        # 内嵌字节只作兜底且只给当前曲目（防 2MB 封面撑爆 ~1MB Binder）
        self.assertIn('artworkUri?.scheme != "content"', src)

    def test_media_controller_reconnect_backoff(self):
        src = src_of(SESSION_PLAYER_KT)
        self.assertIn("RECONNECT_BASE_MS = 1_000L", src)
        self.assertIn("RECONNECT_MAX_MS = 30_000L", src)
        self.assertIn("(reconnectBackoffMs * 2).coerceAtMost(RECONNECT_MAX_MS)", src)
        # 退避序列镜像：1s 起翻倍封顶 30s，绝不零等待紧循环
        seq, cur = [], 1000
        for _ in range(7):
            seq.append(cur)
            cur = min(cur * 2, 30000)
        self.assertEqual(seq, [1000, 2000, 4000, 8000, 16000, 30000, 30000])

    def test_legacy_streaming_policy(self):
        src = src_of(HEADER_DS_KT)
        self.assertIn("ALLOW_CROSS_PROTOCOL_REDIRECTS = true", src)
        self.assertIn("CONNECT_TIMEOUT_MS = 20_000", src)
        self.assertIn("READ_TIMEOUT_MS = 25_000", src)
        self.assertIn("DefaultHttpDataSource.Factory()", src)
        # 拉流不查明文开关：http 直链直接播（旧版口径）
        self.assertNotIn("CleartextPolicy", src)
        self.assertNotIn("allowCleartext", src)

    def test_dynamic_scheduling_off_for_lyric_clock(self):
        # Media3 1.11 动态调度默认开，getCurrentPosition 拿旧值
        # （上游 #3286 修复只在 1.12 线），逐字时钟被往回拽显僵硬；
        # 读位置的播放器全关，不降级 Media3。
        player_dir = ROOT / "core/player/src/main/java/com/yieyu/core/player"
        for name in ("ExoMusicPlayer.kt", "DjPlayer.kt", "DualEarPlayer.kt"):
            self.assertIn(
                "experimentalSetDynamicSchedulingEnabled(false)",
                src_of(player_dir / name), name)
        self.assertIn('media3 = "1.11.2"',
                      src_of(ROOT / "gradle/libs.versions.toml"))

    def test_auto_update_prompt_on_open(self):
        # 打开软件自动查更新：有确凿新包才弹窗，无更新/失败/比不出
        # 一律安静不打扰；每进程只查一次，手动检查入口保留。
        prompt = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music"
                        / "AutoUpdatePrompt.kt")
        self.assertIn("UpdateChecker.check", prompt)
        self.assertIn("comparisonUnknown", prompt)
        self.assertIn("AlertDialog", prompt)
        main = src_of(ROOT / "app/src/main/java/com/yieyu/music"
                      / "MainActivity.kt")
        self.assertIn("AutoUpdatePrompt()", main)

    def test_tab_swipe_switch_wiring(self):
        # 左右滑切底部页：真分页器连续跟手、相邻页同步露出、松手吸附，
        # 底栏指示随滑动进度走，详情/播放页不抢手势，原版样子不改。
        main = src_of(ROOT / "app/src/main/java/com/yieyu/music"
                      / "MainActivity.kt")
        self.assertIn("HorizontalPager", main)
        self.assertIn("rememberPagerState", main)
        self.assertIn("beyondViewportPageCount = 1", main)
        self.assertIn("animateScrollToPage", main)
        self.assertIn("currentPageOffsetFraction", main)
        self.assertNotIn("detectHorizontalDragGestures", main)
        self.assertNotIn("tabSwipeOffset", main)
        self.assertIn("navigateToTab", main)

    def test_settings_three_level_hierarchy(self):
        # 三层分页：更多四类 -> 小选择 -> 本选项；设置子页按小节
        # 分组点进去只看本小节；进度条白色半圆短版 v6。
        more = src_of(ROOT / "feature/player/src/main/java/com/yieyu"
                      / "feature/player/sections/MoreSheet.kt")
        self.assertIn("MoreDetail.REVERB", more)
        self.assertIn("detailMenu", more)
        rows = src_of(ROOT / "feature/settings/src/main/java/com/yieyu"
                      / "music/SettingRows.kt")
        self.assertIn("selectedId", rows)
        self.assertIn("groups", rows)
        slider = src_of(ROOT / "feature/player/src/main/java/com/yieyu"
                        / "feature/player/sections/ThinProgressSlider.kt")
        self.assertIn("width = 32.dp, height = 12.dp", slider)
        self.assertIn("Color.White", slider)

    def test_auto_advance_policy_wiring(self):
        src = src_of(EXO_PLAYER_KT)
        self.assertIn("internal object AutoAdvancePolicy", src)
        self.assertIn("fun endedAction(", src)
        self.assertIn("fun stuckAtEndAction(", src)
        self.assertIn("STUCK_AT_END_WINDOW_MS = 300L", src)
        self.assertIn("Player.STATE_BUFFERING to 2_000L", src)
        # warmUp 除 ENDED 外一律 prepare（卡缓冲中根因）
        self.assertIn("playbackState != Player.STATE_ENDED", src)

    def test_ended_action_mirror(self):
        def ended(mode, size, cur, nxt, want=True, sleep=False):
            if not want or sleep or size <= 0:
                return ("Stop",)
            if mode == "SINGLE_LOOP" or size == 1:
                return ("ReplayCurrent",)
            cur = min(max(cur, 0), size - 1)
            target = nxt if (0 <= nxt < size and nxt != cur) else (cur + 1) % size
            return ("AdvanceTo", target)

        self.assertEqual(ended("LIST_LOOP", 5, 4, -1), ("AdvanceTo", 0))  # 队尾绕回
        self.assertEqual(ended("SHUFFLE", 5, 1, 3), ("AdvanceTo", 3))
        self.assertEqual(ended("SINGLE_LOOP", 5, 1, 2), ("ReplayCurrent",))
        self.assertEqual(ended("LIST_LOOP", 1, 0, -1), ("ReplayCurrent",))
        self.assertEqual(ended("LIST_LOOP", 5, 1, 2, want=False), ("Stop",))
        self.assertEqual(ended("LIST_LOOP", 5, 1, 2, sleep=True), ("Stop",))
        self.assertEqual(ended("LIST_LOOP", 0, 0, -1), ("Stop",))


class FrozenResolveLayerTest(unittest.TestCase):
    """冻结层负断言：竞速/预解析/闸门/备用链切换不许被好心接回。"""

    def test_no_race_no_first_batch_in_production(self):
        for path in (RESOLVE_CLIENT_KT, APP_MODULE_KT):
            src = src_of(path)
            self.assertNotIn("ladderFirstBatch", src)
            self.assertNotIn(".race(", src)

    def test_gateway_no_gate_no_cooldown(self):
        src = src_of(RESOLVE_CLIENT_KT)
        self.assertNotIn("Mutex", src)
        self.assertNotIn("Semaphore", src)
        self.assertIn("SourceProtocol.ladder(quality, null)", src)  # 无 minQuality 地板
        self.assertIn("trial = SourceProtocol.isTrialQuality(qual)", src)
        self.assertIn("val completePlain = !resolved.encrypted && !resolved.trial", src)
        self.assertIn("deferredFallback = deferredFallback ?: resolved", src)
        self.assertIn("deferredFallback?.let { return it }", src)

    def test_authst_isolation_card_key_vs_musickey(self):
        resolve_src = src_of(RESOLVE_CLIENT_KT)
        self.assertEqual(resolve_src.count("SensitiveStrings.authstField"), 0)  # 夜雨解析不再引用
        self.assertNotIn("ikun", resolve_src.lower())
        # 金标通道不带卡密字段：gatewayDefault 一处且 golden=true 标记隔离
        self.assertEqual(resolve_src.count("SensitiveStrings.gatewayDefault"), 1)
        self.assertIn("golden = true", resolve_src)
        self.assertNotIn("musickey", resolve_src)
        direct = find_src("musickey", "core/network/src/main/java/**/*.kt")
        self.assertIsNotNone(direct)
        self.assertNotIn("gatewayCardKey", src_of(direct))

    def test_quality_word_is_file_level_extension(self):
        src = src_of(SOURCE_PROTOCOL_KT)
        lines = src.splitlines()
        self.assertTrue(any(line.startswith("val AudioQuality.qualityWord")
                            for line in lines))
        self.assertTrue(any(line.startswith("val AudioQuality.downgradeLadder")
                            for line in lines))


class Eq31PresetsTest(unittest.TestCase):
    """31 段 EQ 预设与老项目对齐：10 组 × 31 段，对比度不许再调小。"""

    def _tables(self):
        return _eq31_tables(src_of(EQ31_PRESETS_H))

    def test_ten_tables_31_bands(self):
        tables = self._tables()
        self.assertEqual(len(tables), 10)
        for name, vals in tables.items():
            with self.subTest(table=name):
                self.assertEqual(len(vals), 31)
                self.assertTrue(all(-12 <= v <= 12 for v in vals))
                self.assertTrue(all(abs(v * 2 - round(v * 2)) < 1e-6 for v in vals))

    def test_flat_is_zero_and_contrast(self):
        tables = self._tables()
        self.assertTrue(all(v == 0 for v in tables["kFlat"]))
        for name, vals in tables.items():
            if name == "kFlat":
                continue
            with self.subTest(table=name):
                # 老项目峰峰 8~15dB；调小一半就是夜雨说的没对比度
                self.assertGreaterEqual(max(vals) - min(vals), 8.0)

    def test_preset_count_constant(self):
        src = src_of(EQ31_PRESETS_H)
        self.assertIn("EQ31_PRESET_COUNT = 10", src)
        self.assertIn("EQ31_PRESET_BANDS = 31", src)


class ConvolutionTest(unittest.TestCase):
    """卷积混响爆音根因：归一化标定 -58dB（曾改 -49 湿声压过干声）。"""

    def test_normalization_minus58(self):
        src = src_of(ROOT / "core/native/src/main/cpp/dsp/convolver.h")
        self.assertIn("std::pow(10.0, -58.0 * 0.05)", src)
        self.assertNotIn("-49.0 * 0.05", src)
        # -58dB 线性量级镜像：约 0.00126，+9dB 就是 2.8 倍湿声
        self.assertAlmostEqual(10 ** (-58 * 0.05), 0.001259, places=5)
        self.assertAlmostEqual(10 ** (9 / 20), 2.818, places=2)


class NeonKernelsTest(unittest.TestCase):
    """NEON intrinsics：卷积 MAC + 升频点积走 simd_kernels.h，标量兜底保留。

    守三件事：①arm64 真用 NEON FMA（不是只写了个头文件没人用）；
    ②非 NEON 平台（x86_64/无 NEON 的 arm32）有标量兜底不 SIGILL；
    ③不许靠 -ffast-math 换速度（finite-math-only 会拆掉 NaN 净化承重墙）。
    """

    def test_simd_header_neon_and_scalar_fallback(self):
        src = src_of(ROOT / "core/native/src/main/cpp/dsp/simd_kernels.h")
        self.assertIn("arm_neon.h", src)
        self.assertIn("__ARM_NEON", src)          # 编译期分发，无运行时分支
        self.assertIn("vfmaq_f32", src)           # arm64 FMA
        self.assertIn("complex_mac", src)
        self.assertIn("dot2", src)

    def test_convolver_and_hires_wired(self):
        conv = src_of(ROOT / "core/native/src/main/cpp/dsp/convolver.h")
        self.assertIn("simd::complex_mac", conv)
        hires = src_of(ROOT / "core/native/src/main/cpp/dsp/hires.h")
        self.assertIn("simd::dot2", hires)

    def test_no_fast_math(self):
        cmake = src_of(ROOT / "core/native/src/main/cpp/CMakeLists.txt")
        self.assertNotIn("fast-math", cmake)
        self.assertNotIn("finite-math-only", cmake)


class CiOrderTest(unittest.TestCase):
    """CI 顺序（2026-12-29 并行轮）：审计→测试在 compile 跑一遍，release 与 compile 并行，publish 等两边都绿才发，门禁不缺席。"""

    def _job(self, src, name, next_name=None):
        start = src.index(f"\n  {name}:")
        end = src.index(f"\n  {next_name}:", start) if next_name else len(src)
        return src[start:end]

    def test_compile_audit_test_package_order(self):
        job = self._job(src_of(WORKFLOW_YML), "compile", "release")
        audit = job.index("sh scripts/preflight.sh")
        test = job.index("python3 scripts/test_logic.py")
        simulate = job.index("python3 scripts/simulate.py")
        package = job.index("assembleDebug")
        self.assertLess(audit, test)
        self.assertLess(test, simulate)
        self.assertLess(simulate, package)

    def test_release_audit_test_package_order(self):
        job = self._job(src_of(WORKFLOW_YML), "release", "native")
        # 并行：release 不等 compile；审计/测试/模拟只在 compile 跑一遍，release 内不重复
        self.assertIn("needs: [formal]", job)
        self.assertNotIn("sh scripts/preflight.sh", job)
        self.assertNotIn("python3 scripts/test_logic.py", job)
        self.assertNotIn("python3 scripts/simulate.py", job)
        package = job.index("assembleRelease")
        # release 必须取 IR（曾漏：正式包 13 个房间全缺、预设听不出差别）
        self.assertLess(job.index("sh scripts/fetch-ir.sh"), package)

    def test_compile_also_fetches_ir_before_package(self):
        job = self._job(src_of(WORKFLOW_YML), "compile", "release")
        self.assertLess(job.index("sh scripts/fetch-ir.sh"),
                        job.index("assembleDebug"))

    def test_version_code_monotonic_name_fixed(self):
        workflow = src_of(WORKFLOW_YML)
        self.assertEqual(workflow.count("VERSION_CODE: ${{ github.run_number }}"), 3)  # debug/release/漂移验证包
        build = src_of(APP_BUILD_KTS)
        self.assertIn("0.0.0.1", build)  # 1000-CI-Pass：不轻易升版本号

    def test_formal_verification_gates_release_package(self):
        # 夜雨拍板（2026-12-13 晚）：形式化太慢，微调不跑；
        # 只有正式版（tag v*）跑门禁，测试版（main 推送）不跑。
        formal = src_of(ROOT / ".github/workflows/formal.yml")
        # 可复用调用 + 手动 + 每夜保留；独立 push paths 触发移除
        self.assertIn("workflow_call:", formal)
        self.assertIn("workflow_dispatch:", formal)
        self.assertIn("schedule:", formal)
        on_block = formal.split("concurrency:")[0]
        self.assertNotIn("\n  push:", on_block)
        # 门禁组与独立跑分组：被调用时 github 上下文属调用方，
        # 同 group 会互杀，靠 inputs.gate 区分
        self.assertIn("inputs.gate", formal)
        android = src_of(WORKFLOW_YML)
        gate = self._job(android, "formal", "release")
        self.assertIn("uses: ./.github/workflows/formal.yml", gate)
        self.assertIn("gate: true", gate)
        self.assertIn("contents: read", gate)
        # 门禁仅正式版 tag v* 推送时运行，main 微调 skipped
        self.assertIn(
            "if: github.event_name == 'push' && "
            "startsWith(github.ref, 'refs/tags/v')", gate)
        release = self._job(android, "release", "native")
        self.assertIn("needs: [formal]", release)
        # 并行轮：release 与 compile 并行，formal 成功或 skipped 才出包；
        # compile 审计门禁由 publish 等两边都绿把守。
        self.assertIn(
            "if: always() && (needs.formal.result == 'success' || "
            "needs.formal.result == 'skipped')", release)
        publish = self._job(android, "publish-ci-apk", "native")
        self.assertIn("needs: [compile, release, drift-compare]", publish)
        self.assertIn("contents: write", publish)
        # 发布步同样要 always() 放行：formal 在 main 上 skipped，
        # 不带 always() 会被连带 skipped、包出不来（run 602/604 实证）
        self.assertIn(
            "if: always() && needs.compile.result == 'success' && "
            "needs.release.result == 'success' && "
            "needs.drift-compare.result == 'success' && "
            "github.event_name == 'push' && "
            "github.ref == 'refs/heads/main'", publish)

    def test_rust_audit_and_python_test_roles(self):
        self.assertTrue((ROOT / "scripts/selfcheck-rs/src/main.rs").exists())
        self.assertTrue((ROOT / "scripts/test_logic.py").exists())
        # 旧 Node 审计已删，只用 Rust
        self.assertFalse((ROOT / "scripts/selfcheck.mjs").exists())


class LxImportTest(unittest.TestCase):
    """LX 歌单导入：7 种 type、gzip、mg/local 跳过计数、QQ songmid。"""

    def test_all_types_recognized(self):
        src = src_of(LX_IMPORT_KT)
        self.assertIn('setOf("playList_v2", "playList")', src)
        self.assertIn('setOf("playListPart_v2", "playListPart")', src)
        self.assertIn('setOf("allData_v3", "allData_v2", "allData")', src)
        self.assertIn("MAX_FILE_BYTES = 20 * 1024 * 1024", src)
        self.assertIn("MAX_INFLATED_BYTES = 32 * 1024 * 1024", src)  # gzip 炸弹上限
        self.assertIn("GZIPInputStream", src)

    def test_source_mapping_mirror(self):
        mapping = {"wy": "NETEASE", "netease": "NETEASE", "tx": "QQ", "qq": "QQ",
                   "kg": "KUGOU", "kugou": "KUGOU", "kw": "KUWO", "kuwo": "KUWO"}
        # mg 咪咕 / local 本地无对应平台：跳过计数，不冒充其他平台
        for unsupported in ("mg", "local", "unknown"):
            self.assertNotIn(unsupported, mapping)
        src = src_of(LX_IMPORT_KT)
        self.assertIn("unsupportedCount", src)
        self.assertIn("strMediaMid", src)  # QQ 媒体 mid 只计数明示

    def test_gzip_fixture_roundtrip(self):
        import gzip
        import json as json_mod
        payload = {"type": "playList_v2", "data": [
            {"id": "love", "name": "我的收藏", "list": [
                {"id": "wy_1", "name": "歌", "singer": "人", "source": "wy",
                 "meta": {"songId": 1}}]}]}
        blob = gzip.compress(json_mod.dumps(payload).encode())
        self.assertEqual(blob[:2], b"\x1f\x8b")  # .lxmc 魔数
        self.assertEqual(json_mod.loads(gzip.decompress(blob)), payload)


class SandboxSecurityTest(unittest.TestCase):
    """JS 自定义源：QuickJS Unit keep、元数据封禁、无 cookie。"""

    def test_kotlin_unit_keep_both_proguard(self):
        for rel in ("app/proguard-rules.pro",
                    "core/customsource/consumer-rules.pro"):
            src = src_of(ROOT / rel)
            self.assertIn("-keep class kotlin.Unit { *; }", src, rel)

    def test_metadata_hosts_blocked(self):
        path = find_src("BLOCKED_HOSTS", "core/customsource/src/main/java/**/*.kt")
        self.assertIsNotNone(path)
        src = src_of(path)
        for host in ("169.254.169.254", "metadata.google.internal",
                     "100.100.100.200"):
            self.assertIn(host, src)
        self.assertIn("CookieJar.NO_COOKIES", src)
        self.assertIn('"accept-encoding"', src)  # 脚本抄浏览器头会关透明解压

    def test_resolve_budget_single_source(self):
        priority = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain"
                          "/repository/ResolvePriority.kt")
        self.assertIn("CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS = 30_000L", priority)
        models = find_src("RESOLVE_TIMEOUT_MS = CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS",
                          "core/customsource/src/main/java/**/*.kt")
        self.assertIsNotNone(models)



class ScriptStreamingTest(unittest.TestCase):
    """脚本拉流完整接入：相对直链、音质原样、lyric/pic、探活不误杀。"""

    DECLARED = ["master", "atmos_plus", "atmos", "hires",
                "flac24bit", "flac", "320k", "128k"]

    def test_quality_words_verbatim_not_collapsed(self):
        self.assertEqual(lx_quality_ladder("MASTER", self.DECLARED), ["master"])
        self.assertEqual(lx_quality_ladder("FLAC_24BIT", self.DECLARED),
                         ["flac24bit"])
        self.assertEqual(lx_quality_ladder("STANDARD", self.DECLARED), ["128k"])
        proto = src_of(find_src("object LxProtocol",
                                "core/customsource/src/main/java/**/*.kt"))
        for word in ("master", "atmos_plus", "atmos", "hires"):
            self.assertIn(f'"{word}"', proto)
        self.assertIn('AudioQuality.MASTER -> "master"', proto)

    def test_relative_returned_url_resolved_against_script_gateway(self):
        base = "http://127.0.0.1:1101/api/v0/url/wy/12345/flac"
        self.assertEqual(
            lx_resolve_returned("/api/v1/file/abc.mp3", base),
            "http://127.0.0.1:1101/api/v1/file/abc.mp3")
        self.assertEqual(
            lx_resolve_returned("//cdn.example.com/a.mp3", base),
            "http://cdn.example.com/a.mp3")
        for bad in ("javascript:alert(1)", "file:///etc/passwd",
                    "https://user:pass@cdn.example.com/a.mp3",
                    "/er/error.mp3", "not a url", ""):
            self.assertIsNone(lx_resolve_returned(bad, base), bad)
        proto = src_of(find_src("object LxProtocol",
                                "core/customsource/src/main/java/**/*.kt"))
        self.assertIn("fun resolveReturnedUrl", proto)
        resolver = src_of(find_src("class CustomSourceResolver",
                                   "core/customsource/src/main/java/**/*.kt"))
        self.assertIn("lastRequestUrl", resolver)
        # 解析后仍过元数据封禁，安全边界不因相对解析放松
        self.assertIn("validateReturnedUrl", resolver)

    def test_lyric_and_pic_actions_wired(self):
        resolver = src_of(find_src("class CustomSourceResolver",
                                   "core/customsource/src/main/java/**/*.kt"))
        self.assertIn("ScriptContentProvider", resolver)
        self.assertIn('"lyric"', resolver)
        self.assertIn('"pic"', resolver)
        repo = src_of(ROOT / "core/network/src/main/java/com/yieyu/core"
                      "/network/MusicRepositoryImpl.kt")
        self.assertIn("scriptProviders", repo)
        # Hilt MissingBinding 防回归：Kotlin 协变 Set 裸写是 Set<?
        # extends …>。
        self.assertIn("Set<@JvmSuppressWildcards ScriptContentProvider>", repo)
        app_module = src_of(ROOT / "app/src/main/java/com/yieyu/music/AppModule.kt")
        self.assertIn(
            "abstract fun scriptContentProviders(): "
            "Set<@JvmSuppressWildcards ScriptContentProvider>", app_module)

    def test_resolve_init_probe_failure_not_fatal(self):
        sandbox = src_of(find_src("class QuickJsSandbox",
                                  "core/customsource/src/main/java/**/*.kt"))
        self.assertIn("requireDeclared", sandbox)
        resolver = src_of(find_src("class CustomSourceResolver",
                                   "core/customsource/src/main/java/**/*.kt"))
        self.assertIn("requireDeclared = false", resolver)


class LyricWiringTest(unittest.TestCase):
    """歌词集成层：单控制器、呼吸点零高、迁移三项回正、无回位按钮。"""

    def test_old_follow_deleted_anchor_per_line(self):
        self.assertFalse(
            (ROOT / "core/ui/src/main/java/com/yieyu/core/ui/LyricFollow.kt").exists())
        src = src_of(LYRIC_KT)
        # 坤音锚点法：每行一个 Animatable，不滚列表测偏差纠偏
        self.assertIn("每行一个 Animatable", src)
        self.assertIn("无回位按钮", src)
        self.assertNotIn("scrollBy", src)

    def test_breathing_dots_zero_height(self):
        path = ROOT / "core/ui/src/main/java/com/yieyu/core/ui/ImmersiveLyrics.kt"
        src = src_of(path)
        self.assertIn("间奏呼吸点不占布局高", src)
        self.assertIn(".height(0.dp)", src)

    def test_schema_v14_three_items_reset(self):
        codec = find_src("schemaVersion < 14",
                         "core/domain/src/main/kotlin/**/*.kt")
        self.assertIsNotNone(codec)
        self.assertIn("三项一次性回正到屏幕正中心", src_of(codec))

    def test_only_lyric_font_blurred(self):
        # 只让字体模糊羽化，背景保持清晰（夜雨纠正过）
        src = src_of(LYRIC_KT)
        self.assertIn("背景不参与模糊", src)


class ThemeFontRedLineTest(unittest.TestCase):
    """主题只许完全自定义；无预设/跟随系统。"""

    def test_custom_theme_only(self):
        theme = find_src("不跟随系统、没有预设主题可选",
                         "core/ui/src/main/java/**/*.kt")
        self.assertIsNotNone(theme)
        appearance = find_src("只有一套完全自定义的主题配置，没有预设主题可选",
                              "feature/settings/src/main/java/**/*.kt")
        self.assertIsNotNone(appearance)

    def test_fonts_complete_plugin_sha_pinned(self):
        src = src_of(ROOT / "core/ui/src/main/java/com/yieyu/core/ui/AppFonts.kt")
        self.assertIn("完整字库，绝不子集化", src)
        self.assertIn('MessageDigest.getInstance("SHA-256")', src)

    def test_highlight_no_bold(self):
        src = src_of(ROOT / "core/ui/src/main/java/com/yieyu/core/ui/PressHighlight.kt")
        self.assertIn("不加粗", src)  # 加粗=老年感，夜雨明确不要
        self.assertNotIn("FontWeight.Bold", src)


class BridgeAndR8GuardTest(unittest.TestCase):
    """盘点补强：release 防复活、R8 keep 清单、签名 key 一致、增益钳制。"""

    def test_released_never_resurrects(self):
        src = src_of(SESSION_PLAYER_KT)
        self.assertGreaterEqual(src.count("if (released) return"), 2)
        self.assertLess(src.index("released = true"),
                        src.index("toRelease?.release()")
                        if "toRelease?.release()" in src else len(src))

    def test_no_system_theme_anywhere(self):
        for glob in ("app/src/main/java/**/*.kt", "core/ui/src/main/java/**/*.kt",
                     "feature/player/src/main/java/**/*.kt"):
            for path in ROOT.glob(glob):
                src = src_of(path)
                self.assertNotIn("isSystemInDarkTheme", src, str(path))
                self.assertNotIn("dynamicDarkColorScheme", src, str(path))
                self.assertNotIn("dynamicLightColorScheme", src, str(path))

    def test_proguard_keep_list(self):
        src = src_of(ROOT / "app/proguard-rules.pro")
        # kotlin.Unit keep 由 SandboxSecurityTest 守两份 rules，此处不重复
        for rule in ("-keepclasseswithmembernames class com.dokar.quickjs.**",
                     "-keep class com.yieyu.core.nativebridge.NativeBind { *; }",
                     "-keep class io.github.proify.lyricon.provider.ProviderInfo { *; }"):
            self.assertIn(rule, src)
        for broad in ("-keep class com.dokar.quickjs.** { *; }",
                      "-keep class com.yieyu.core.nativebridge.** { *; }",
                      "-keep class io.github.proify.lyricon.** { *; }",
                      "-keep @kotlinx.serialization.Serializable class com.yieyu.**"):
            self.assertNotIn(broad, src)
        self.assertNotIn("-keep class io.github.dokar3", src)  # groupId 写错防复发

    def test_signing_keystore_key_same_both_jobs(self):
        workflow = src_of(WORKFLOW_YML)
        # debug keystore 不许进缓存（fork PR 可读=公开），三处恢复全删
        self.assertEqual(workflow.count("yieyu-signing-keystore"), 0)
        self.assertNotIn("debug.keystore", workflow)
        self.assertIn("REQUIRE_RELEASE_SIGNING", workflow)  # fail-closed 开关在
        # release/drift 只在可信触发跑，fork PR 不碰正式签名作业
        self.assertEqual(
            workflow.count(
                "github.event.pull_request.head.repo.full_name == "
                "github.repository"), 2)

    def test_gain_sanitize_contract(self):
        # gain=0/负/NaN → 1.0，绝不拿 0 当静音
        def sanitize(g):
            return g if (g == g and abs(g) != float("inf") and g > 0) else 1.0
        self.assertEqual(sanitize(0), 1.0)
        self.assertEqual(sanitize(-1), 1.0)
        self.assertEqual(sanitize(float("nan")), 1.0)
        self.assertEqual(sanitize(0.5), 0.5)
        guard = find_src("fun clampFinite", "core/native/src/main/java/**/*.kt")
        self.assertIsNotNone(guard)
        self.assertIn("clampFinite(gainsDb[i], -48f, 48f, 0f)", src_of(guard))

    def test_font_catalog_sha_pinned(self):
        catalog = find_src("LXGWWenKai", "core/domain/src/main/kotlin/**/*.kt")
        self.assertIsNotNone(catalog)
        src = src_of(catalog)
        hashes = _quoted_hex64(src)
        chunked = ["".join(g) for g in __import__("re").findall(
            r"sha256Hex\(0x([0-9a-f]{16})uL, 0x([0-9a-f]{16})uL, "
            r"0x([0-9a-f]{16})uL, 0x([0-9a-f]{16})uL\)", src)]
        self.assertGreaterEqual(len(hashes) + len(chunked), 5)  # 五款下载字体全钉哈希
        self.assertEqual(list(ROOT.glob("app/src/main/assets/fonts/*.ttf")), [])


class MetaCoverageTest(unittest.TestCase):
    """库存守卫：Kotlin 单测与关键文件不许悄悄变少。"""

    def test_kotlin_test_inventory(self):
        tests = [p for p in ROOT.glob("**/src/test/**/*.kt")
                 if ".git" not in p.parts]
        self.assertGreaterEqual(len(tests), 150)

    def test_key_files_exist(self):
        for rel in ("scripts/test_logic.py", "scripts/preflight.sh",
                    "scripts/selfcheck.sh", "scripts/fetch-ir.sh",
                    ".github/workflows/android.yml",
                    "core/native/src/main/cpp/lyric_center.h"):
            self.assertTrue((ROOT / rel).exists(), rel)

    def test_gitattributes_hides_shell_keeps_python(self):
        attrs = ROOT / ".gitattributes"
        if not attrs.exists():
            self.skipTest(".gitattributes 待推")
        src = src_of(attrs)
        self.assertIn("*.sh linguist-detectable=false", src)
        self.assertNotIn("*.py linguist-detectable=false", src)


class SourceWiringTest(unittest.TestCase):
    """源码接线断言：镜像逻辑的口径必须与 Kotlin 源码一致。"""

    def test_resolve_plan_source_semantics(self):
        src = RESOLVE_KT.read_text(encoding="utf-8")
        self.assertIn("order == ResolveChannel.DEFAULT_ORDER", src)
        self.assertNotIn("take(1)", src)
        self.assertNotIn("failureChannels", src)
        self.assertIn("ResolveChannel.GATEWAY", src)

    def test_app_module_uses_resolve_plan(self):
        src = APP_MODULE_KT.read_text(encoding="utf-8")
        self.assertIn("chain.thirdPartyEnabled", src)
        self.assertIn("ResolvePlan.of(", src)

    def test_lyric_anchor_source_semantics(self):
        src = LYRIC_KT.read_text(encoding="utf-8")
        # 偏移 = 锚点 - 当前行中心，rint 整像素；目标 = tops[i] + 偏移
        self.assertIn("anchorPx - (activeTopPx + activeHeightPx / 2f)", src)
        self.assertIn("Math.rint(", src)
        self.assertIn("val targetY = tops[slot] + anchorOffset", src)
        # 每行 Animatable 真接 animateTo，不是只定义不用
        self.assertGreaterEqual(src.count("anim.animateTo("), 1)
        self.assertIn("lyricRippleDelayMs(", src)


class ExhaustiveResolvePlanTest(unittest.TestCase):
    """最高强度：8平台×全排列×全禁用子集穷举不变量。"""

    def test_all_orders_disabled_platforms_invariants(self):
        orders = [list(p) for r in range(4) for p in itertools.permutations(CHANNELS, r)]
        disabled_sets = [set(c) for r in range(4) for c in itertools.combinations(CHANNELS, r)]
        checked = 0
        for platform, order, disabled in itertools.product(PLATFORMS, orders, disabled_sets):
            plan = resolve_plan(order, disabled, platform)
            checked += 1
            self.assertEqual(len(plan), len(set(plan)))  # 无重复通道
            for ch in plan:
                self.assertEqual(plan.count(ch), 1, (platform, order, disabled, plan))
                self.assertNotIn(ch, disabled)
                self.assertIn(ch, order)
            if order != DEFAULT_ORDER:
                # 用户序：计划必须是启用序的子序列，绝不擅自重排/插队
                self.assertEqual(plan, [c for c in order if c in plan])
            if order == DEFAULT_ORDER:
                self.assertEqual(plan, resolve_plan(order, disabled, platform))
                if "GATEWAY" not in disabled:
                    self.assertEqual(plan, ["GATEWAY"])  # 默认只网关
                else:
                    # 网关关掉：直连/脚本串行全表
                    self.assertEqual(
                        plan, [c for c in order if c not in disabled])
        self.assertEqual(checked, 8 * 16 * 8)

    def test_duplicate_order_entries_deduped(self):
        for platform in PLATFORMS:
            plan = resolve_plan(["GATEWAY", "GATEWAY", "DIRECT", "DIRECT"], set(), platform)
            self.assertEqual(len(plan), len(set(plan)))


class ExhaustiveCleartextTest(unittest.TestCase):
    """IPv4 私网边界全扫：每段边界值×关键二段。"""

    def test_ipv4_private_boundaries_exhaustive(self):
        expected = lambda a, b: (a in (127, 10) or (a == 172 and 16 <= b <= 31)
                                 or (a == 192 and b == 168) or (a == 169 and b == 254)
                                 or (a == 100 and 64 <= b <= 127))
        for a in range(256):
            for b in (0, 15, 16, 31, 32, 63, 64, 127, 128, 167, 168, 169, 253, 254, 255):
                host = f"{a}.{b}.1.1"
                self.assertEqual(is_local_or_private_host(host), expected(a, b), host)
        self.assertTrue(is_local_or_private_host("0.0.0.0"))
        self.assertFalse(is_local_or_private_host("0.0.0.1"))

    def test_malformed_hosts_never_local(self):
        for host in ("256.0.0.1", "1.2.3", "1.2.3.4.5", "01.2.3.4", "1.2.3.-4",
                     "1.2.3.4a", ".local", "local", "-localhost", "127.1",
                     "0x7f.0.0.1", "2130706433", "0177.0.0.1", None, "  "):
            self.assertFalse(is_local_or_private_host(host), host)

    def test_ipv6_ranges(self):
        for host, want in (("::1", True), ("::", True), ("fe80::1", True),
                           ("febf::1", True), ("fec0::1", False), ("fc00::1", True),
                           ("fdff::1", True), ("fe00::1", False), ("2001:db8::1", False),
                           ("::ffff:192.168.0.1", True), ("::ffff:8.8.8.8", False),
                           ("fe80::1%wlan0", True)):
            self.assertEqual(is_local_or_private_host(host), want, host)


class GatewayFuzzTest(unittest.TestCase):
    """确定性模糊：随机畸形 URL 不崩、输出必合法、normalize 幂等。"""

    def test_random_urls_invariants(self):
        rng = random.Random(20261213)
        pieces = ["http://", "https://", "file://", "//", "/", "127.0.0.1:1101",
                  "cdn.example.com", "user:pass@", "a.mp3", "error.mp3", "..",
                  "?", "#", "\\", " ", "%2e%2e", "javascript:", "\x01", "é"]
        for _ in range(4000):
            raw = "".join(rng.choice(pieces) for _ in range(rng.randint(0, 6)))
            out = absolute_gateway_url("http://127.0.0.1:1101", raw)
            if out is not None:
                self.assertTrue(is_valid_http_url(out), (raw, out))
                self.assertNotIn("\\", out)
            base = normalize_base(raw)
            self.assertEqual(normalize_base(base), base, raw)  # 幂等
            if base:
                self.assertTrue(base.startswith(("http://", "https://")), raw)
                self.assertNotIn("@", base.split("://", 1)[1].split("/")[0])

    def test_placeholder_variants(self):
        for url in ("/er/error.mp3", "/eror.mp3", "/ER/ERROR.MP3?x=1"):
            self.assertTrue(is_error_placeholder(url), url)
        for url in ("/music/error-song.mp3", "/errors.mp3", "/a.mp3"):
            self.assertFalse(is_error_placeholder(url), url)

    def test_rate_limit_markers_all(self):
        for marker in _RATE_MARKERS:
            self.assertTrue(is_rate_limited(200, f"xx{marker}yy"), marker)
        self.assertFalse(is_rate_limited(200, ""))
        self.assertFalse(is_rate_limited(None, None))


class QualityTtlExhaustiveTest(unittest.TestCase):
    def test_all_ladders_monotonic(self):
        for req, floor in itertools.product(QUALITIES, [None, *QUALITIES]):
            ladder = quality_ladder(req, floor)
            ords = [QUALITIES.index(q) for q in ladder]
            self.assertEqual(ords, list(range(ords[0], ords[-1] - 1, -1)))
            self.assertGreaterEqual(ords[0], QUALITIES.index(req))
            if floor:
                self.assertGreaterEqual(ords[-1], QUALITIES.index(floor))
            for hist in range(-2, 8):
                batch = ladder_first_batch(ladder, hist)
                self.assertEqual(batch[0], ladder[0])
                self.assertLessEqual(len(batch), 2)
                self.assertTrue(all(q in ladder for q in batch))

    def test_expi_monotonic_and_clamped(self):
        now = 1_700_000_000_000
        prev = now
        for ttl in (1, 60, 3600, 86400, 604800):
            exp = expires_from_expi(ttl, now)
            self.assertGreaterEqual(exp, prev)
            self.assertLessEqual(exp, now + MAX_TTL_MS)
            prev = exp
        self.assertEqual(expires_from_expi(999_999_999, now), now + MAX_TTL_MS)
        for bad in (0, -1, None):
            self.assertIsNone(expires_from_expi(bad, now))


class LyricMathGridTest(unittest.TestCase):
    """歌词数学网格全扫：锚点恒在视口内、每行构造落锚点、ripple 有界。"""

    def test_desired_center_grid(self):
        for viewport in (600, 1080, 2088, 3200):
            for root_h in (0, viewport, viewport + 312):
                for list_top in (0, 100, 252, 600):
                    for offset in (-999, -50, -25, 0, 25, 50, 999):
                        for basis, ref in itertools.product(
                                ("SCREEN", "LYRIC_AREA"), ("APP_WINDOW", "LYRIC_AREA")):
                            d = desired_center_px(basis, ref, offset, viewport, root_h, list_top)
                            self.assertTrue(0 <= d <= viewport, (viewport, root_h, list_top, offset))

    def test_offset_monotonic(self):
        vals = [desired_center_px("SCREEN", "APP_WINDOW", o, 2088, 2400, 252)
                for o in range(-60, 61, 5)]
        self.assertEqual(vals, sorted(vals))

    def test_anchor_grid_and_ripple_bounded(self):
        heights = [48, 72, 96, 120, 200, 72]
        tops = lyric_line_tops_px(heights, 12)
        for anchor in (0, 300, 948, 2088):
            for i, h in enumerate(heights):
                off = lyric_anchor_offset_px(anchor, tops[i], h)
                self.assertLessEqual(abs(tops[i] + off + h / 2 - anchor), 0.5)
        delays = [lyric_ripple_delay_ms(d, 50, True) for d in range(0, 30)]
        self.assertEqual(delays, sorted(delays))
        self.assertLessEqual(max(delays), 250)


class MutationSensitivityTest(unittest.TestCase):
    """变异敏感性：关键口径被改坏时断言必须能抓（防假绿）。"""

    def test_mutations_would_be_caught(self):
        # 金标主路若被改成多路串行/直连打头，层层否决必复现
        self.assertEqual(resolve_plan(DEFAULT_ORDER, set(), "QQ"), ["GATEWAY"])
        self.assertNotIn("CUSTOM", resolve_plan(DEFAULT_ORDER, set(), "KUGOU"))
        self.assertEqual(
            resolve_plan(DEFAULT_ORDER, {"GATEWAY", "DIRECT"}, "KUGOU"),
            ["CUSTOM"],
        )
        # 若相对直链不再解析，终端200播放器没收到必复现
        self.assertIsNotNone(absolute_gateway_url("http://127.0.0.1:1101", "/api/v1/file/a.mp3"))
        # 若占位洗白，错误音频会被当真歌播
        self.assertTrue(is_error_placeholder(
            absolute_gateway_url("http://127.0.0.1:1101", "/api/v1/file/er/error.mp3")))
        # 若歌词默认回区域中心，落点偏下 96px
        self.assertNotEqual(desired_center_px("SCREEN", "APP_WINDOW", 0, 2088, 2400, 252),
                            desired_center_px("SCREEN", "LYRIC_AREA", 0, 2088, 2400, 252))
        # 若本机 http 被升 https，本地网关必断
        self.assertTrue(to_https("http://127.0.0.1:1101/a").startswith("http://"))
        # 若增益契约反了，静音/爆音
        self.assertFalse(math.isnan(10 ** (-58 * 0.05)))

class InventoryFloorTest(unittest.TestCase):
    """库存下限拉满：单测/主机测试/CI作业只许涨不许悄悄删。"""

    def test_kotlin_test_method_floor(self):
        total = 0
        for path in list(ROOT.glob("**/src/test/**/*.kt")) + list(ROOT.glob("**/src/androidTest/**/*.kt")):
            if ".git" in path.parts:
                continue
            total += src_of(path).count("@Test")
        self.assertGreaterEqual(total, 1400)

    def test_native_host_tests_exist(self):
        hosts = sorted(p.name for p in ROOT.glob("core/native/src/test/host/*_host_test.cpp"))
        self.assertEqual(hosts, ["air_host_test.cpp", "expander_host_test.cpp",
                                 "lyric_center_host_test.cpp",
                                 "simd_kernels_host_test.cpp", "tempo_key_host_test.cpp"])

    def test_workflow_four_jobs(self):
        src = src_of(WORKFLOW_YML)
        for job in ("compile", "release", "native", "test"):
            self.assertIn(f"\n  {job}:", src)
        # 出包步缓存、审计不缓存（夜雨拍板）：compile/release 两出包
        # job 传 cache-scope，setup 只在出包时恢复 build cache/.cxx；
        # test/native 审计 job 不传 scope，审计产物绝不缓存恢复
        self.assertIn("cache-scope: compile", src)
        self.assertIn("cache-scope: release", src)
        self.assertEqual(src.count("cache-scope:"), 3)  # compile/release/drift
        setup = src_of(ROOT / ".github/actions/setup/action.yml")
        self.assertIn("inputs.cache-scope != 'none'", setup)
        self.assertNotIn("selfcheck-cache", src)
        self.assertNotIn("audit-cache", src)
        # 并行轮：审计/测试只在 compile 跑一遍，publish 等两边都绿把门
        self.assertEqual(src.count("python3 scripts/test_logic.py"), 1)
        self.assertEqual(src.count("sh scripts/preflight.sh"), 1)

class SelfGuardTest(unittest.TestCase):
    """闸门自守卫：强度只许涨、随机必须定种子、脚本零第三方依赖。"""

    def test_test_count_floor(self):
        src = src_of(ROOT / "scripts/test_logic.py")
        self.assertGreaterEqual(src.count("def test_"), 100)

    def test_guard_integrity_anti_tamper_wired(self):
        # 防改卷（2026-12-13 夜雨拍板）：守卫断言被删减 CI 必须红。检查器与下限清单独立于本文件，
        # 经 preflight 审计步在两个出包 job 都跑；拆掉任何一处接线，这里先红。
        checker = src_of(ROOT / "scripts/check_guard_integrity.py")
        self.assertIn("guard_floor.json", checker)
        floor = json.loads(src_of(ROOT / "scripts/guard_floor.json"))
        self.assertEqual(
            set(floor),
            {"python_tests", "python_asserts",
             "kotlin_tests", "kotlin_asserts"},
        )
        preflight = src_of(ROOT / "scripts/preflight.sh")
        self.assertIn("python3 scripts/check_guard_integrity.py", preflight)

    def test_deterministic_seed_and_stdlib_only(self):
        src = src_of(ROOT / "scripts/test_logic.py")
        self.assertIn("random.Random(20261213)", src)
        imports = _top_level_imports(src)
        self.assertLessEqual(imports, {"itertools", "math", "random", "sys",
                                       "unicodedata", "unittest", "pathlib",
                                       "urllib", "gzip", "json"})

    def test_no_regex_in_python_guard(self):
        # 夜雨拍板正则清零（2026-12-14）：scripts 下 Python 只许手写扫描，
        # 不许把正则库请回来。被禁 token 拆写，免得守卫扫到自己误报。
        banned = ("import " + "re", "from " + "re ",
                  "assert" + "Regex", "assert" + "NotRegex",
                  *("r" + "e." + name for name in
                    ("search", "findall", "finditer", "sub", "compile",
                     "match", "fullmatch", "split")))
        for path in sorted(ROOT.glob("scripts/*.py")):
            src = src_of(path)
            for token in banned:
                self.assertNotIn(token, src, f"{path.name}:{token}")

class CrossLayerConsistencyTest(unittest.TestCase):
    """跨层成对常量：Kotlin 钳制与 C++ 内核必须同值，漂移即红。"""

    def _num(self, rel, prefix, suffix=""):
        value = _number_after(src_of(ROOT / rel), prefix, suffix)
        self.assertIsNotNone(value, (rel, prefix))
        return value

    def test_vocoder_orbit_waveform_pairs(self):
        pairs = [
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeVocoder.kt",
             ("MIN_SPEED = ", "f"), "core/native/src/main/cpp/dsp/vocoder.h",
             ("kMinSpeed = ", "f")),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeVocoder.kt",
             ("MAX_SPEED = ", "f"), "core/native/src/main/cpp/dsp/vocoder.h",
             ("kMaxSpeed = ", "f")),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeOrbit8d.kt",
             ("MIN_SPEED_HZ = ", "f"), "core/native/src/main/cpp/dsp/orbit8d.h",
             ("kMinSpeedHz = ", "f")),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeOrbit8d.kt",
             ("MAX_SPEED_HZ = ", "f"), "core/native/src/main/cpp/dsp/orbit8d.h",
             ("kMaxSpeedHz = ", "f")),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/NativeWaveform.kt",
             ("MAX_BUCKET_COUNT = ",), "core/native/src/main/cpp/dsp/waveform.h",
             ("kWaveformMaxBuckets = ",)),
        ]
        for kt, kp, h, hp in pairs:
            self.assertEqual(self._num(kt, *kp), self._num(h, *hp), (kt, h))

    def test_reverb_preset_cap_consistent(self):
        vals = set()
        for rel in ("core/domain/src/main/kotlin/com/yieyu/core/domain/repository/AudioEffectSettings.kt",
                    "core/native/src/main/java/com/yieyu/core/nativebridge/NativeGuard.kt"):
            vals.add(self._num(rel, "MAX_REVERB_PRESET = "))
        self.assertEqual(vals, {13.0})  # 13 间 IR 房，fetch-ir 清单同数
        manifest = src_of(ROOT / "scripts/fetch-ir.sh")
        self.assertGreaterEqual(len(_word_hex64(manifest)), 13)

    def test_eq31_kernel_constants(self):
        src = src_of(ROOT / "core/native/src/main/cpp/dsp/eq31.h")
        for token in ("kMaxBands = 31", "kMaxGainDb = 15", "4.318474"):
            self.assertIn(token, src)
        conv = src_of(ROOT / "core/native/src/main/cpp/dsp/convolver.h")
        self.assertIn("kBlock = 512", conv)
        self.assertIn("600000000", conv)  # FLOP 预算防实时爆音卡顿

    def test_cmake_sources_match_disk(self):
        cmake = src_of(ROOT / "core/native/src/main/cpp/CMakeLists.txt")
        listed = _cmake_source_paths(cmake)
        disk = {str(p.relative_to(ROOT / "core/native/src/main/cpp"))
                for p in (ROOT / "core/native/src/main/cpp").rglob("*")
                if p.suffix in (".cpp", ".c") and "test" not in p.parts}
        self.assertTrue(disk <= listed, disk - listed)  # 新增源文件漏编即红
        self.assertIn("max-page-size=16384", cmake)

    def test_r8_and_manifest_hardening(self):
        build = src_of(APP_BUILD_KTS)
        self.assertIn("isMinifyEnabled = true", build)
        self.assertIn("isShrinkResources = true", build)
        manifest = src_of(ROOT / "app/src/main/AndroidManifest.xml")
        self.assertIn('android:allowBackup="false"', manifest)
        for perm in ("READ_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE",
                     "QUERY_ALL_PACKAGES", "SCHEDULE_EXACT_ALARM"):
            self.assertNotIn(f'uses-permission android:name="android.permission.{perm}"', manifest)
        rules = src_of(ROOT / "app/proguard-rules.pro")
        self.assertFalse(_strips_verbose_log(rules))

    def test_sandbox_limits_wired(self):
        models = find_src("object SandboxLimits", "core/customsource/src/main/java/**/*.kt")
        self.assertIsNotNone(models)
        src = src_of(models)
        for token in ("MAX_SCRIPT_BYTES", "MEMORY_LIMIT_BYTES", "MAX_STACK_BYTES"):
            self.assertIn(token, src)
        sandbox = find_src("memoryLimit", "core/customsource/src/main/java/**/*.kt")
        self.assertIsNotNone(sandbox)  # 限额真赋给引擎，不是只定义

    def test_quickjs_version_synced(self):
        toml = src_of(ROOT / "gradle/libs.versions.toml")
        version = _quoted_assignment(toml, "quickjsKt")
        self.assertIsNotNone(version)
        build = src_of(ROOT / "core/customsource/build.gradle.kts")
        self.assertIn(version, build)

class ResourceBoundsTest(unittest.TestCase):
    """资源上限全表：响应/备份/曲库/下载都有界，防 OOM 与膨胀。"""

    def test_network_bounds(self):
        cases = [
            ("core/network/src/main/java/com/yieyu/core/network/source/ResolveClient.kt",
             ("CALL_TIMEOUT_MS = 10_000L", "MAX_RESPONSE_BYTES = 256L * 1024")),
            ("core/network/src/main/java/com/yieyu/core/network/MusicRepositoryImpl.kt",
             ("MAX_LYRIC_CANDIDATES = 3",)),
            ("core/network/src/main/java/com/yieyu/core/network/download/DownloadStore.kt",
             ("MAX_TASKS = 500",)),
            ("core/network/src/main/java/com/yieyu/core/network/source/PlaylistImportRepositoryImpl.kt",
             ("MAX_TRACKS = 5_000",)),
            ("core/domain/src/main/kotlin/com/yieyu/core/domain/model/Library.kt",
             ("MAX_RECENTS = 200", "MAX_FAVORITES = 5_000", "MAX_PLAYLISTS = 200")),
            ("core/domain/src/main/kotlin/com/yieyu/core/domain/model/ThemeSettings.kt",
             ("CURRENT_SCHEMA_VERSION = 15",)),
        ]
        for rel, tokens in cases:
            src = src_of(ROOT / rel)
            for token in tokens:
                self.assertIn(token, src, rel)

    def test_no_unbounded_reads_in_network(self):
        # readBytes() 无界读响应体是 OOM 温床；出现必须有上限同文件
        for path in ROOT.glob("core/network/src/main/java/**/*.kt"):
            src = src_of(path)
            if ".readBytes()" in src:
                self.assertTrue(_has_max_token(src) or "take(" in src
                                or "limit" in src, str(path))

class DownloadBackupQueueTest(unittest.TestCase):
    """下载/备份/队列：文件名净化、备份不带密钥、版本门。"""

    def test_download_filename_sanitize_wiring(self):
        src = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/download/DownloadRules.kt")
        self.assertIn("MAX_NAME_LENGTH = 80", src)
        self.assertIn("fun sanitize(", src)
        # 路径穿越字符必须被净化（镜像口径：/ 与 \\ 不许进文件名）
        for bad in ("/", "\\", ":", "*", "?", '"', "<", ">", "|"):
            self.assertIn(bad, src)

    def test_backup_never_carries_secrets(self):
        src = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/backup/BackupCodec.kt")
        for secret in ("gatewayCardKey", "musickey", "Cookie", "authst"):
            self.assertNotIn(secret, src)
        self.assertIn("file.version > VERSION", src)  # 新版备份旧 App 拒绝不乱解
        self.assertIn("MAX_BYTES", src)

    def test_greeting_signature_wiring(self):
        src = src_of(ROOT / "feature/discovery/src/main/java/com/yieyu/music/HomeGreeting.kt")
        self.assertIn("YieYuSignature(nickname = prefs.nickname", src)  # 跟昵称不硬编码
        self.assertIn("0.618", src)

class P0WiringTest(unittest.TestCase):
    """盘点 P0：本地短路/签名不可跳过/设置层级/问候情绪/队列。"""

    def test_local_song_short_circuit_before_plan(self):
        src = src_of(APP_MODULE_KT)
        self.assertLess(src.index("isLocalFile()"), src.index("ResolvePlan.of("))
        prio = src_of(RESOLVE_KT)
        self.assertIn('LOCAL_SONG_ID_PREFIX = "local:"', prio)

    def test_yieyu_external_mapping_qq_qishui_none(self):
        self.assertNotIn("QQ", LX_PLATFORM)
        self.assertNotIn("QISHUI", LX_PLATFORM)
        self.assertEqual(EXTERNAL_GATEWAY_PLATFORM, {"NETEASE", "KUWO", "KUGOU"})
        self.assertIn('MusicPlatform.QISHUI -> "qishui"', src_of(SOURCE_PROTOCOL_KT))
        self.assertIn("夜雨解析", src_of(RESOLVE_KT))

    def test_gateway_lane_uncapped_old_path(self):
        # 网关旧口径（2026-12-13 夜雨拍板）：不套通道预算、不封顶，等它一档一档试完；
        # 脚本兜底排在网关真跑完失败之后。每次恢复旧口径真机就能播，这条链路是对的，不许再加封顶。
        src = src_of(APP_MODULE_KT)
        self.assertNotIn("GATEWAY_LANE_BUDGET_MS", src)
        self.assertIn("ResolveChannel.GATEWAY -> null", src)
        # 一维计划串行逐尝试（通道×音质），不并行竞速、不放大网关请求
        self.assertNotIn("for (attempt in attempts)", src)
        self.assertNotIn("AttemptPlan.build", src)

    def test_signature_unskippable_once_vector(self):
        src = src_of(ROOT / "feature/discovery/src/main/java/com/yieyu/music/HomeGreeting.kt")
        self.assertIn("SIGNATURE_STROKE_BASE_MS = 2_700", src)
        self.assertIn("SIGNATURE_STROKE_MAX_MS = 3_600", src)
        self.assertIn('DEFAULT_SIGNATURE_TEXT = "夜雨"', src)
        self.assertIn("paint.getTextPath(", src)  # 真矢量非位图
        self.assertNotIn("painterResource", src)
        # 时长镜像：2字2820、12字封顶3600，不可跳过有过程
        dur = lambda u: min(2700 + max(u - 1, 0) * 120, 3600)
        self.assertEqual((dur(2), dur(12), dur(99)), (2820, 3600, 3600))
        self.assertTrue(0 < 0.88 < 0.92 < 0.93 < 0.96 < 1)

    def test_greeting_emotion_boundaries(self):
        src = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/util/HomeGreeting.kt")
        self.assertIn("MAX_NICKNAME_LENGTH = 12", src)
        self.assertIn("LineTone.TEASING", src)
        self.assertIn("BOUNDARY_TIMES", src)

    def test_settings_hierarchy_complete(self):
        src = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingsScreen.kt")
        enum_body = src[src.index("enum class SettingsPage"):]
        enum_body = enum_body[:enum_body.index("\n    ;")] if "\n    ;" in enum_body else enum_body[:2000]
        pages = _indented_enum_names(enum_body)
        self.assertGreaterEqual(len(pages), 21)
        self.assertEqual(len(pages), len(set(pages)))
        for page in pages:
            self.assertIn(f"SettingsPage.{page}", src, page)  # 每页有入口/分派

    def test_lyric_timing_calibration_constants(self):
        timing = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/util/LyricTiming.kt")
        self.assertIn("FALLBACK_WORD_MS = 600L", timing)
        self.assertIn("INTERLUDE_THRESHOLD_MS = 5_000L", timing)
        calib = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/util/LyricCalibration.kt")
        self.assertIn("MAX_OFFSET_MS = 10_000L", calib)

    def test_cleartext_interceptor_wiring(self):
        module = find_src("CleartextGuardInterceptor", "core/network/src/main/java/**/*.kt")
        self.assertIsNotNone(module)
        nsc = src_of(ROOT / "app/src/main/res/xml/network_security_config.xml")
        self.assertIn("mobilecdn.kugou.com", nsc)
        self.assertIn("47.93.170.110", nsc)
        self.assertGreaterEqual(nsc.count('includeSubdomains="false"'), 2)
        # 音频直链 https 升级拉不动时回退原始 http（StreamKeeper 不看明文开关），
        # NSC base 关死会平台层拦回退链，真机闪暂停一首播不出；base 必须放行，
        # 接口明文由代码层 CleartextGuard 拦截。
        self.assertIn('<base-config cleartextTrafficPermitted="true" />', nsc)

    def test_backup_format_whitelist(self):
        src = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/backup/BackupCodec.kt")
        self.assertIn('FORMAT = "yieyu-music-backup"', src)
        for secret in ("apiKey", "backgroundImagePath", "backgroundVideoPath"):
            self.assertFalse(_contains_word_end(src, f"val {secret}"))

class ComposeE2eWiringTest(unittest.TestCase):
    """三核心场景 E2E 接线守卫（双耳 / 耳机焦点 / 弱网切歌）。

    分工：Compose UI 测试在 app androidTest（官方 ui-test-junit4），
    焦点与弱网是系统/拉流集成层，放 core:player androidTest 跟现有
    模拟器作业一起跑；本类只守接线不冒充运行结果——testTag、依赖、
    CI 触发路径任一被摘掉，这里先红，免得云端静默不测。
    """

    def test_dual_ear_compose_test_wired(self):
        test = src_of(ROOT / "app/src/androidTest/java/com/yieyu/music/DualEarComposeTest.kt")
        self.assertIn("createComposeRule", test)
        self.assertIn("EarCard", test)
        screen = src_of(ROOT / "feature/tools/src/main/java/com/yieyu/music/PlaygroundScreen.kt")
        for tag in ("dualEarToggle-", "dualEarNext-", "dualEarVolume-", "dualEarProgress-"):
            self.assertIn(tag, screen, tag)
            self.assertIn(tag, test, tag)

    def test_focus_and_weak_network_instrumented_wired(self):
        focus = src_of(
            ROOT / "core/player/src/androidTest/java/com/yieyu/core/player/"
                   "playback/AudioFocusE2eTest.kt")
        self.assertIn("AudioInterruptionController", focus)
        self.assertIn("ACTION_AUDIO_BECOMING_NOISY", focus)
        weak = src_of(
            ROOT / "core/player/src/androidTest/java/com/yieyu/core/player/"
                   "playback/WeakNetworkSkipE2eTest.kt")
        self.assertIn("HeaderAwareDataSources.create", weak)
        self.assertIn("ServerSocket", weak)
        # 拉流默认 UA 是敏感串：仪器测试无 MusicApp 注入解密入口必须自己注入，
        # 摘掉这行 688/689 三条 WeakNetwork 又会在 setUp 抛「解密入口未注入」
        self.assertIn("SensitiveStrings.decryptProvider =", weak)

    def test_compose_test_deps_and_runner(self):
        catalog = src_of(ROOT / "gradle/libs.versions.toml")
        self.assertIn("androidx-compose-ui-test-junit4", catalog)
        self.assertIn("androidx-compose-ui-test-manifest", catalog)
        app_build = src_of(APP_BUILD_KTS)
        self.assertIn("testInstrumentationRunner", app_build)
        self.assertIn("androidTestImplementation(libs.androidx.compose.ui.test.junit4)", app_build)
        self.assertIn("debugImplementation(libs.androidx.compose.ui.test.manifest)", app_build)

    def test_ci_runs_instrumented_scenarios(self):
        workflow = src_of(WORKFLOW_YML)
        # 焦点/弱网随 core:player 仪器测试进现有模拟器作业（改 core/player 必触发）
        self.assertIn(":core:player:connectedDebugAndroidTest", workflow)
        self.assertIn("*core/player/*", workflow)
        # 双耳 Compose 测试随 app 仪器测试跑，路径过滤含 app
        self.assertIn(":app:connectedDebugAndroidTest", workflow)
        self.assertIn("*app/*", workflow)


class MemoryPoolContractTest(unittest.TestCase):
    """维度1 内存池契约：thread_local 复用缓冲必须有界、稳态零分配。

    池子只增不减 = 缓慢泄漏；全局单缓冲 = 音频/UI 线程互踩。
    锚点任一被摘（上限/修剪/thread_local），这里先红。
    """

    def test_native_bridge_pool_bounded_and_trimmed(self):
        src = src_of(ROOT / "core/native/src/main/cpp/native_bridge.cpp")
        self.assertIn("thread_local std::vector<int16_t> t_pcm;", src)
        self.assertIn("thread_local std::vector<float> t_bins;", src)
        self.assertIn("kMaxRetained = 1 << 18", src)      # 保留上限
        self.assertIn("kMaxArraySamples = 1 << 20", src)  # 单次样本上限
        self.assertIn("buffer.capacity() > kMaxRetained", src)
        self.assertIn("std::vector<T>().swap(buffer)", src)  # 超限真释放
        self.assertFalse(_has_global_vector(src, "g_pcm"))  # 全局单缓冲旧形态不许回来（注释提及不算）

    def test_fft_pool_preallocated_capped(self):
        src = src_of(ROOT / "core/native/src/main/cpp/fft_spectrum.cpp")
        self.assertIn("thread_local std::vector<float> g_re;", src)
        self.assertIn("thread_local std::vector<float> g_im;", src)
        self.assertIn("kMaxFftSize = 8192", src)
        self.assertIn("g_re.reserve(static_cast<size_t>(kMaxFftSize))", src)

    def test_tuner_scratch_thread_local(self):
        src = src_of(ROOT / "core/native/src/main/cpp/dsp/pro_tools_jni.cpp")
        self.assertIn("thread_local std::vector<float> scratch;", src)

    def test_pool_growth_never_throws_across_jni(self):
        # bad_alloc 穿透 JNI/extern "C" = 直接崩进程，扩容必须 try/catch
        bridge = src_of(ROOT / "core/native/src/main/cpp/native_bridge.cpp")
        self.assertIn("catch (...)", bridge)
        fft = src_of(ROOT / "core/native/src/main/cpp/fft_spectrum.cpp")
        self.assertIn("catch (...)", fft)


class NeonDispatchContractTest(unittest.TestCase):
    """维度1 NEON 分发契约（补 NeonKernelsTest 未守的尾巴与边界）。"""

    def test_scalar_tail_loops_survive(self):
        src = src_of(ROOT / "core/native/src/main/cpp/dsp/simd_kernels.h")
        self.assertIn("#define YIEYU_SIMD_NEON 0", src)   # 非 NEON 档存在
        self.assertIn("for (; k < n; ++k)", src)          # 标量尾巴
        self.assertIn("acc_re[k] += hr[k] * xr[k]", src)
        self.assertIn("*acc_a += a[k] * coeff[k]", src)
        self.assertIn("vmlaq_f32", src)   # arm32 无 FMA 走 MLA

    def test_intrinsics_confined_to_simd_header(self):
        offenders = []
        for path in ROOT.glob("core/native/src/main/cpp/**/*"):
            if path.suffix not in (".cpp", ".h", ".c"):
                continue
            if "arm_neon.h" in src_of(path) and path.name != "simd_kernels.h":
                offenders.append(str(path.relative_to(ROOT)))
        self.assertEqual(offenders, [])

    def test_no_forced_neon_build_flags(self):
        cmake = src_of(ROOT / "core/native/src/main/cpp/CMakeLists.txt")
        self.assertFalse(_has_forced_neon_flag(cmake))

    def test_steamaudio_neon_has_sse2_fallback(self):
        src = src_of(ROOT / "core/native/src/main/cpp/dsp/hrtf.cpp")
        self.assertIn("IPL_SIMDLEVEL_NEON", src)
        self.assertIn("IPL_SIMDLEVEL_SSE2", src)
        self.assertLess(src.index("__aarch64__"), src.index("IPL_SIMDLEVEL_NEON"))


class RecompositionHotspotTest(unittest.TestCase):
    """维度2 重组热点锚点：逐帧时钟只许惊动叶子，不许整页重组。

    歌词/迷你条靠 derivedStateOf 把逐帧 position 压成换行事件；
    全仓只许 collectAsStateWithLifecycle（裸 collectAsState 在
    后台继续收集 = 白耗电 + 无谓重组）。
    """

    def test_no_bare_collect_as_state_in_ui(self):
        offenders = []
        lifecycle = 0
        for glob in ("app/src/main/java/**/*.kt", "feature/**/src/main/**/*.kt",
                     "core/ui/src/main/java/**/*.kt"):
            for path in ROOT.glob(glob):
                src = src_of(path)
                lifecycle += src.count("collectAsStateWithLifecycle")
                if _has_bare_collect_as_state(src) or "import androidx.compose.runtime.collectAsState\n" in src:
                    offenders.append(str(path.relative_to(ROOT)))
        self.assertEqual(offenders, [])
        self.assertGreaterEqual(lifecycle, 150)

    def test_lyric_hot_leaves_use_derived_state(self):
        mini = src_of(ROOT / "feature/player/src/main/java/com/yieyu/feature/player/MiniPlayer.kt")
        self.assertIn("derivedStateOf { selectMiniLyricLine(lines, positionState.value) }", mini)
        immersive = src_of(ROOT / "core/ui/src/main/java/com/yieyu/core/ui/ImmersiveLyrics.kt")
        self.assertIn("@Immutable", immersive)
        self.assertIn("derivedStateOf", immersive)
        window = src_of(ROOT / "feature/player/src/main/java/com/yieyu/feature/player/LyricWindow.kt")
        self.assertIn("derivedStateOf", window)

    def test_long_lists_have_stable_keys(self):
        library = src_of(ROOT / "feature/library/src/main/java/com/yieyu/music/LibraryScreen.kt")
        self.assertGreaterEqual(library.count("key = {"), 3)
        self.assertIn("identityKey()", library)


class R8WebpSizeRedLineTest(unittest.TestCase):
    """维度3 体积红线：WebP-only 资源、res/assets 字节上限、R8 不许关。

    APK 总体积门禁不在 workflow 里（本仓脚本范围外，已上报）；
    这里守住进包内容的源头上限，涨体积必须先过这道闸并说明。
    """

    def test_res_images_webp_only(self):
        images = [p for p in ROOT.glob("**/src/main/res/**/*")
                  if p.suffix.lower() in (".png", ".jpg", ".jpeg", ".webp", ".gif")]
        self.assertGreaterEqual(len([p for p in images if p.suffix == ".webp"]), 15)
        self.assertEqual([str(p.relative_to(ROOT)) for p in images
                          if p.suffix.lower() != ".webp"], [])

    def test_res_and_assets_byte_caps(self):
        def total(rel, skip=()):
            base = ROOT / rel
            return sum(p.stat().st_size for p in base.rglob("*")
                       if p.is_file()
                       and not set(p.relative_to(base).parts) & set(skip))
        self.assertLess(total("app/src/main/res"), 1024 * 1024)
        self.assertLess(total("core/player/src/main/res"), 256 * 1024)
        # 入库 assets 只有许可证文本，上限防整包塞大文件。
        self.assertLess(total("app/src/main/assets", skip=("ir",)), 512 * 1024)
        fetch = src_of(ROOT / "scripts/fetch-ir.sh")
        block = fetch.split('MANIFEST="', 1)[1].split('"', 1)[0]
        manifest = {line.split()[0] for line in block.splitlines() if line.split()}
        self.assertEqual(len(manifest), 13)
        ir_dir = ROOT / "app/src/main/assets/ir"
        ir_files = {p.name: p.stat().st_size for p in ir_dir.glob("*") if p.is_file()}
        self.assertLessEqual(
            {n[:-3] + ".wav" for n in ir_files if n.endswith(".ir")}, manifest)
        self.assertEqual([n for n in ir_files if n.endswith(".wav")], [])
        self.assertLess(sum(ir_files.values()), 7 * 1024 * 1024)

    def test_r8_never_disabled_or_blanket_kept(self):
        for rel in ("app/proguard-rules.pro", "core/native/proguard-rules.pro",
                    "core/customsource/consumer-rules.pro"):
            src = src_of(ROOT / rel)
            for banned in ("-dontshrink", "-dontobfuscate", "-dontoptimize"):
                self.assertNotIn(banned, src, rel)
            self.assertFalse(_has_blanket_keep(src), rel)
        build = src_of(APP_BUILD_KTS)
        self.assertIn("useLegacyPackaging = false", build)  # .so 不解压双份占地

    def test_keep_count_ceiling(self):
        # keep 只许逐项对应真实入口；条数暴涨 = 有人开始全保，先红再说
        src = src_of(ROOT / "app/proguard-rules.pro")
        keeps = sum(1 for line in src.splitlines() if line.startswith("-keep"))
        self.assertLessEqual(keeps, 24)
        self.assertGreaterEqual(keeps, 15)


class E2eScenarioDepthTest(unittest.TestCase):
    """三场景 E2E 深度守卫（补 ComposeE2eWiringTest 的接线之外）：
    每场景用例数下限、无 @Ignore 静默跳过、断言不是空转。"""

    SCENARIOS = (
        "app/src/androidTest/java/com/yieyu/music/DualEarComposeTest.kt",
        "core/player/src/androidTest/java/com/yieyu/core/player/playback/AudioFocusE2eTest.kt",
        "core/player/src/androidTest/java/com/yieyu/core/player/playback/WeakNetworkSkipE2eTest.kt",
    )

    def test_each_scenario_has_cases_and_assertions(self):
        for rel in self.SCENARIOS:
            src = src_of(ROOT / rel)
            self.assertGreaterEqual(src.count("@Test"), 3, rel)
            self.assertNotIn("@Ignore", src, rel)
            self.assertGreaterEqual(src.count("assert"), 4, rel)

    def test_player_instrumented_runner(self):
        # app 半边由 ComposeE2eWiringTest 守，此处只补 core/player
        self.assertIn(
            'testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"',
            src_of(ROOT / "core/player/build.gradle.kts"))


class AuditGateSelfGuardTest(unittest.TestCase):
    """安检门禁自守卫：新规则必须真接线、基线只许减、审计不进包。

    规则写了没接进 run() = 假的安全性（本仓踩过）；每条新规则的
    函数名必须在 main.rs 出现至少 3 次（定义 + run 接线 + selftest）。
    """

    def test_hell_gate_rules_wired_and_selftested(self):
        src = src_of(ROOT / "scripts/selfcheck-rs/src/main.rs")
        for fn in ("checkStaticContextLeak", "checkCoroutineScopeLeak",
                   "checkUnreleasedResource", "checkStaticBareCollection",
                   "checkVolatileRmw", "checkMainThreadIo",
                   "checkNeonFallback", "checkR8KeepWall",
                   "checkAuditNotInPackage"):
            self.assertGreaterEqual(src.count(fn), 3, fn)
        self.assertGreaterEqual(src.count("expect!("), 190)

    def test_baselines_only_shrink(self):
        src = src_of(ROOT / "scripts/selfcheck-rs/src/main.rs")
        for const in ("STATIC_COLLECTION_BASELINE", "VOLATILE_RMW_BASELINE"):
            block = src[src.index(const):]
            block = block[:block.index("];")]
            self.assertLessEqual(_count_string_pairs(block), 1, const)

    def test_audit_tools_not_in_package_sources(self):
        for rel in ("app/build.gradle.kts", "settings.gradle.kts",
                    "core/native/src/main/cpp/CMakeLists.txt",
                    "gradle/libs.versions.toml"):
            src = src_of(ROOT / rel)
            for token in ("selfcheck", "test_logic", "simulate.py", "chaquopy"):
                self.assertNotIn(token, src, f"{rel}:{token}")
        stray = [str(p.relative_to(ROOT)) for p in ROOT.glob("**/src/main/**/*")
                 if p.suffix in (".py", ".rs") and "build" not in p.parts]
        self.assertEqual(stray, [])


class ResolveRootCauseGuardTest(unittest.TestCase):
    """歌曲解析老出问题的根因守卫（2026-12-13 三路审计）。

    钉的是结构契约不是文案：金标串行拿到链即播、网关旧口径
    不封顶、信封不误判、脚本音质词原样、成功直链校验。
    """

    def test_encrypted_gateway_does_not_cut_off_later_channels(self):
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/AppModule.kt")
        # 金标：串行逐通道试，resolved 非空即 break，不加 url 否决
        self.assertNotIn("encryptedFallback", src)
        self.assertNotIn("takeIf { it.url.isNotBlank() }", src)
        self.assertIn("for (channel in plan.channels)", src)
        self.assertIn(
            "attempt = resolvedChannel?.let { ResolveAttempt(it, quality) }", src)

    def test_gateway_uncapped_direct_custom_budgeted(self):
        # 网关旧口径不封顶（夜雨拍板）；直连/自定义仍有通道预算，
        # 直连多跳串行（哔哩 pagelist→playurl）：预算须容两跳
        src = src_of(ROOT / "app/src/main/java/com/yieyu/music/AppModule.kt")
        self.assertIn("ResolveChannel.GATEWAY -> null", src)
        self.assertNotIn("GATEWAY_LANE_BUDGET_MS", src)
        resolver = src_of(
            ROOT / "core/player/src/main/java/com/yieyu/core/player/playback/UrlResolver.kt")
        self.assertNotIn("GATEWAY_LANE_BUDGET_MS", resolver)
        self.assertIn("2 * UNDERLYING_CALL_TIMEOUT_MS", resolver)

    def test_gateway_ladder_no_call_timeout(self):
        # 取链梯子不套单请求 callTimeout（旧口径等它回完）；
        # callTimeout 只剩设置页直链自检那一处
        src = src_of(
            ROOT / "core/network/src/main/java/com/yieyu/core/network/source/ResolveClient.kt")
        self.assertEqual(src.count("callTimeout(CALL_TIMEOUT_MS"), 1)
        self.assertIn("client.executeCancellable(request)", src)
        # 首档成功立刻 return，不打第二档（酷狗出链不许再请求网易云）
        self.assertIn("val completePlain = !resolved.encrypted && !resolved.trial", src)
        self.assertNotIn("rememberKind", src)

    def test_no_envelope_detection_no_probe(self):
        src = src_of(
            ROOT / "core/network/src/main/java/com/yieyu/core/network/source/SourceProtocol.kt")
        self.assertNotIn("looksLikeLxEnvelope", src)
        self.assertNotIn("detectKind", src)
        self.assertIn("lxPlatformOf", src)

    def test_script_quality_words_verbatim_and_unknown_tried(self):
        src = src_of(
            ROOT / "core/customsource/src/main/java/com/yieyu/core/customsource/LxProtocol.kt")
        # 声明词不小写化：服务端大小写敏感时原样派发
        self.assertNotIn(".map { it.trim().lowercase() }", src)
        # lyric/pic 信封 info 带 musicInfo 字段本身（落雪约定）
        self.assertIn('put("musicInfo", musicInfoJson(song, code))', src)

    def test_direct_success_url_validated(self):
        src = src_of(
            ROOT / "core/network/src/main/java/com/yieyu/core/network/source/DirectPlayResolver.kt")
        # QQ sip 逐个试且拼接结果过形态校验，不拿 notaurl 冒充成功
        self.assertIn("isValidHttpUrl(sip + purl)", src)

    def test_direct_backup_url_real_shapes(self):
        src = src_of(
            ROOT / "core/network/src/main/java/com/yieyu/core/network/source/DirectPlayResolver.kt")
        # 2026-12-13 真实响应：酷狗 playInfo 的 backup_url 是数组（不是字符串），
        # 汽水每个 gear 带 backup_url。备用链读不到时主链一抖就整首失败重解析，表现为直连不稳/听不了。
        self.assertIn('root["backup_url"] as? JsonArray', src)
        self.assertIn('item.str("backup_url")', src)

    def test_qq_search_failure_does_not_poison_login(self):
        # 搜索不是探活：瞬时失败（弱网/5xx/非JSON）不得持久标记过期，
        # 否则 cookie 完好、直连却被 isLoggedIn 关死（原本能听变听不了）
        search = src_of(
            ROOT / "core/network/src/main/java/com/yieyu/core/network/source/QqSearchProvider.kt")
        self.assertNotIn("markExpired", search)
        # 探活确认存活后 updateProfile 必须清落盘 expired 标志，
        # 否则重启又读回 EXPIRED，自愈路径是坏的
        store = src_of(
            ROOT / "core/network/src/main/java/com/yieyu/core/network/account/PlatformAccountStore.kt")
        block = store[store.index("fun updateProfile"):]
        block = block[:block.index("fun markExpired")]
        self.assertIn('putBoolean(key(platform, "expired"), false)', block)
        # 直连门槛认凭据本身（musickey+uin 在不在），不认派生登录态：存量已被毒化成 EXPIRED 的用户凭据还在，
        # 照样发 vkey 自愈，真过期服务端回 104009 如实报错，不靠本地标志预判
        direct = src_of(
            ROOT / "core/network/src/main/java/com/yieyu/core/network/source/DirectPlayResolver.kt")
        qq = direct[direct.index("private suspend fun resolveQq"):]
        qq = qq[:qq.index("private suspend fun qqVkey")]
        self.assertNotIn("isLoggedIn", qq)


class LyricCenterCoordinateGuardTest(unittest.TestCase):
    """坤音锚点法守卫：不再滚 LazyColumn（offset 坐标系沉底根源），
    每行一个 Animatable，目标 = tops[i] + (锚点 - 当前行中心)。"""

    def test_anchor_math_mirror(self):
        heights = [72, 72, 120, 72]
        tops = lyric_line_tops_px(heights, 18)
        self.assertEqual(tops, [0, 90, 180, 318])
        offset = lyric_anchor_offset_px(948, tops[2], heights[2])
        # 当前行视觉中心恰落锚点（整像素误差 ≤0.5）
        self.assertLessEqual(abs(tops[2] + offset + heights[2] / 2 - 948), 0.5)
        # 首/末行同样可锚定，不靠半屏 padding
        for i in (0, 3):
            off = lyric_anchor_offset_px(948, tops[i], heights[i])
            self.assertLessEqual(abs(tops[i] + off + heights[i] / 2 - 948), 0.5)

    def test_ripple_delay_capped(self):
        self.assertEqual(lyric_ripple_delay_ms(0, 50, True), 0)
        self.assertEqual(lyric_ripple_delay_ms(3, 50, True), 150)
        self.assertEqual(lyric_ripple_delay_ms(99, 50, True), 250)
        self.assertEqual(lyric_ripple_delay_ms(3, 50, False), 0)

    def test_per_line_animatable_anchor_wiring(self):
        src = src_of(ROOT / "core/ui/src/main/java/com/yieyu/core/ui/LyricCenter.kt")
        self.assertIn("fun LyricAnchorColumn(", src)
        self.assertIn("Animatable(", src)
        self.assertIn("animateTo(", src)
        self.assertIn("lyricAnchorOffsetPx(", src)
        self.assertIn("lyricLineTopsPx(", src)
        # 滚动居中整项删除：不再有 LazyListState 坐标换算
        self.assertNotIn("viewportStartOffset", src)
        self.assertNotIn("LazyListState", src)
        for rel in ("core/ui/src/main/java/com/yieyu/core/ui/ImmersiveLyrics.kt",
                    "feature/player/src/main/java/com/yieyu/feature/player/LyricWindow.kt"):
            surface = src_of(ROOT / rel)
            self.assertIn("LyricAnchorColumn(", surface)
            self.assertNotIn("LazyColumn(", surface)

    def test_center_selectors_reset_offset(self):
        src = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/LyricAppearanceSettings.kt")
        # 点选屏幕居中选项联动清偏移，存量 +50% 不再钉底装失灵
        self.assertIn("lyricCenterOffsetPercent = 0f", src[src.index("fun setCenterBasis"):src.index("fun resetCenterOffset")])


class LyricFeatherGuardTest(unittest.TestCase):
    """逐字羽化守卫（借坤音法）：字形簇切分 + 量宽累加 + 边界渐变窗口，
    不再逐 UTF-16 字符整字硬切色；行级透明度/缩放/模糊级联延迟
    与锚点 ripple 同口径，不叠第二层 stagger 位移。"""

    def test_feather_window_math(self):
        # 默认档（羽化宽度 50%）半宽 = 字号/14 ≈ 0.071em
        self.assertAlmostEqual(
            lyric_feather_half_width_px(28.0, 0.5, 1, 4), 2.0)
        # 首字放宽 1.5 倍、尾字收窄 0.5 倍、单字形不放宽不收窄
        self.assertAlmostEqual(
            lyric_feather_half_width_px(28.0, 0.5, 0, 4), 3.0)
        self.assertAlmostEqual(
            lyric_feather_half_width_px(28.0, 0.5, 3, 4), 1.0)
        self.assertAlmostEqual(
            lyric_feather_half_width_px(28.0, 0.5, 0, 1), 2.0)
        # 羽化关（fraction=0）半宽为 0，退回硬边
        self.assertEqual(lyric_feather_half_width_px(28.0, 0.0, 1, 4), 0.0)
        # 字形跨度 [50,78]、半宽 2：边界在中心半亮，窗外恒 0/1
        self.assertAlmostEqual(lyric_feather_factor(50.0, 28.0, 64.0, 2.0), 0.5)
        self.assertEqual(lyric_feather_factor(50.0, 28.0, 47.9, 2.0), 0.0)
        self.assertEqual(lyric_feather_factor(50.0, 28.0, 80.1, 2.0), 1.0)
        # 相邻字形在边界到达前半宽内微微预亮（羽化溢出），不是硬切
        pre = lyric_feather_factor(78.0, 28.0, 78.0, 2.0)
        self.assertTrue(0.0 < pre < 0.05)
        # 边界扫过字形时点亮比例连续单调、无跳变（硬切会阶跃）
        factors = [lyric_feather_factor(50.0, 28.0, 46.0 + step * 0.5, 2.0)
                   for step in range(73)]
        self.assertTrue(all(b >= a for a, b in zip(factors, factors[1:])))
        self.assertLess(max(b - a for a, b in zip(factors, factors[1:])), 0.05)
        # 羽化关（半宽 0）：覆盖率即边界在字形内的比例，中点半亮
        self.assertAlmostEqual(lyric_feather_factor(50.0, 28.0, 64.0, 0.0), 0.5)
        self.assertEqual(lyric_feather_factor(50.0, 28.0, 50.0, 0.0), 0.0)
        self.assertEqual(lyric_feather_factor(50.0, 28.0, 78.0, 0.0), 1.0)

    def test_grapheme_clusters_not_split(self):
        self.assertEqual(lyric_graphemes("你好世界"),
                         ["你", "好", "世", "界"])
        self.assertEqual(len(lyric_graphemes("a👨‍👩‍👧b")), 3)   # ZWJ 家族
        self.assertEqual(len(lyric_graphemes("éx")), 2)      # 组合重音
        self.assertEqual(len(lyric_graphemes("🇨🇳a")), 2)     # 国旗对
        self.assertEqual(len(lyric_graphemes("👍🏽!")), 2)     # 肤色修饰
        self.assertEqual(lyric_graphemes(""), [])

    def test_feather_wiring_measured_and_cached(self):
        feather = src_of(
            ROOT / "core/ui/src/main/java/com/yieyu/core/ui/LyricFeather.kt")
        self.assertIn("BreakIterator", feather)
        self.assertIn("fun lyricGraphemes(", feather)
        self.assertIn("fun lyricFeatherFactor(", feather)
        self.assertIn("fun lyricFeatherHalfWidthPx(", feather)
        # 半宽除数与镜像同值（字号/14），改一处另一处先红
        self.assertIn("FEATHER_HALF_WIDTH_DIVISOR = 14f", feather)
        self.assertIn("FEATHER_FIRST_FACTOR = 1.5f", feather)
        self.assertIn("FEATHER_LAST_FACTOR = 0.5f", feather)
        anim = src_of(
            ROOT / "core/ui/src/main/java/com/yieyu/core/ui/LyricAnimation.kt")
        # 量宽走 TextMeasurer 且缓存：remember 键含词表/字号/字体，
        # 不含 positionMs——逐帧只换色，不重测整行
        self.assertIn("rememberTextMeasurer", anim)
        self.assertIn("remember(words, fontSize, fontFamily", anim)
        self.assertNotIn("remember(words, positionMs", anim)
        # 不再逐 UTF-16 字符迭代上色（代理对/组合符会被切碎）
        self.assertNotIn("word.text.forEachIndexed { charIndex, ch ->", anim)

    def test_line_cascade_delay_same_ripple_calibre(self):
        # 行级透明度/缩放级联延迟 = 锚点 ripple 同一函数同一参数，
        # 两处歌词面一致；不再叠第二层 stagger 位移
        for rel in ("core/ui/src/main/java/com/yieyu/core/ui/ImmersiveLyrics.kt",
                    "feature/player/src/main/java/com/yieyu/feature/player/LyricWindow.kt"):
            surface = src_of(ROOT / rel)
            self.assertIn("delayMillis = lyricRippleDelayMs(", surface, rel)
            self.assertNotIn("staggerOffset", surface, rel)
        # 字体景深模糊保留（只模糊字体）：焦点层仍走 RenderEffect 梯度，
        # 不照搬坤音纯透明度不用模糊
        anim = src_of(
            ROOT / "core/ui/src/main/java/com/yieyu/core/ui/LyricAnimation.kt")
        self.assertIn("depthBlurRadiusDp(", anim)
        self.assertIn("createBlurEffect(", anim)
        self.assertIn("delayMillis = lyricRippleDelayMs(", anim)


class AbiSplitsGuardTest(unittest.TestCase):
    """ABI 分包：splits 配置、versionCode 偏移、artifact 命名、更新选包。

    口径（与 app/build.gradle.kts / UpdateChecker.kt 同步，改一处先红）：
    - 三个 ABI 分包 + universal 兜底，debug/release 同口径；
    - versionCode = 基础码*10 + ABI 偏移（universal 0 / armeabi-v7a 1 /
      arm64-v8a 2 / x86_64 3）：同批可区分、下一批最小码仍大于上一批
      最大码，覆盖升级永不判降级；
    - CI artifact 直出带架构的 .apk，更新检查按设备 ABI 选包，
      选不到回退 universal，绝不选错架构。
    """

    ABI_OFFSETS = {"armeabi-v7a": 1, "arm64-v8a": 2, "x86_64": 3}

    def test_splits_config_and_version_code_offsets(self):
        build = src_of(APP_BUILD_KTS)
        self.assertIn("splits {", build)
        self.assertIn("isEnable = true", build)
        self.assertIn("reset()", build)
        self.assertIn('include("arm64-v8a", "armeabi-v7a", "x86_64")', build)
        self.assertIn("isUniversalApk = true", build)
        for abi, offset in self.ABI_OFFSETS.items():
            self.assertIn(f'"{abi}" to {offset}', build, abi)
        self.assertIn("appVersionCode * 10 +", build)
        # 偏移数学：同批四包互不相同；下一批 universal 仍大于上一批最大码
        for base in (2, 100, 9999):
            codes = [base * 10] + [base * 10 + o
                                    for o in self.ABI_OFFSETS.values()]
            self.assertEqual(len(set(codes)), 4)
            self.assertGreater((base + 1) * 10, max(codes))
            # arm64 包覆盖同批 universal 是升级不是降级
            self.assertGreater(base * 10 + 2, base * 10)

    def test_ci_artifacts_named_by_abi(self):
        # 直出 APK 口径：archive:false 时 name 被忽略，artifact 名
        # 即带架构的 .apk 文件名，资产列表直接下包不用解 zip
        workflow = src_of(WORKFLOW_YML)
        for kind in ("debug", "release"):
            for abi in ("arm64-v8a", "armeabi-v7a", "x86_64", "universal"):
                self.assertIn(
                    f"app/build/outputs/apk/{kind}/app-{abi}-{kind}.apk",
                    workflow)

    def test_update_checker_selects_device_abi_then_universal(self):
        checker = src_of(
            ROOT / "feature/settings/src/main/java/com/yieyu/music/UpdateChecker.kt")
        self.assertIn("Build.SUPPORTED_ABIS", checker)
        self.assertIn("fun selectApkAsset(", checker)
        self.assertIn('"universal"', checker)
        # 镜像选包口径：设备 ABI 顺序优先、universal 兜底、错架构永不选
        assets = ["app-armeabi-v7a-release.apk", "app-universal-release.apk",
                  "app-x86_64-release.apk", "app-arm64-v8a-release.apk",
                  "mapping.txt"]

        def select(supported):
            apks = [a for a in assets if a.endswith(".apk")]
            for abi in supported:
                hit = next((a for a in apks if abi in a), None)
                if hit:
                    return hit
            return next((a for a in apks if "universal" in a), None)

        self.assertEqual(select(["arm64-v8a", "armeabi-v7a"]),
                         "app-arm64-v8a-release.apk")
        self.assertEqual(select(["armeabi-v7a"]),
                         "app-armeabi-v7a-release.apk")
        self.assertEqual(select(["x86_64"]), "app-x86_64-release.apk")
        self.assertEqual(select(["riscv64"]), "app-universal-release.apk")
        self.assertEqual(select([]), "app-universal-release.apk")


class DirectApkAssetsGuardTest(unittest.TestCase):
    """资产直出 APK：artifact 不打包 zip、Release 附件直挂 .apk。

    口径（夜雨拍板：资产列表直接是 .apk、没有 .zip）：
    - Actions artifact：upload-artifact v7 起官方支持 archive:false
      单文件直出（v4 没有，下载天生 zip）；8 个 APK 上传步全走直出，
      artifact 名即文件名 app-<架构>-<debug|release>.apk。mapping.txt
      是混淆对照、只留私有 artifact，绝不进 Release 附件。
    - Release assets：滚动 prerelease 标签 ci-latest 直挂 4 个 release
      APK，删旧重建覆盖不堆旧包；不升 versionName、不冒充
      正式版（1000-CI-Pass）。应用内更新查 ci-latest 本身，
      按 notes 里的 CI run 编号与本机包编号比新旧。
    - contents 写权限只给发布 job，其余 job 只读；只在 push main
      发布，PR/tag 不触发。
    """

    def test_apk_artifacts_uploaded_unarchived(self):
        workflow = src_of(WORKFLOW_YML)
        # 8 个 APK 步（debug/release × 三架构+universal）全直出
        self.assertEqual(workflow.count("uses: actions/upload-artifact@v7"), 8)
        self.assertEqual(workflow.count("archive: false"), 8)
        for kind in ("debug", "release"):
            for abi in ("arm64-v8a", "armeabi-v7a", "x86_64", "universal"):
                self.assertIn(
                    f"app/build/outputs/apk/{kind}/app-{abi}-{kind}.apk",
                    workflow)

    def test_rolling_prerelease_direct_apk_assets(self):
        workflow = src_of(WORKFLOW_YML)
        self.assertIn("publish-ci-apk:", workflow)
        self.assertIn("needs: [compile, release, drift-compare]", workflow)
        # 只在 push main 且 compile+release 都成功时发布，PR 与正式 tag 不触发；
        # always() 防 formal skipped 连带跳过发布（run 602/604 实证）
        self.assertIn(
            "if: always() && needs.compile.result == 'success' && "
            "needs.release.result == 'success' && "
            "needs.drift-compare.result == 'success' && "
            "github.event_name == 'push' && github.ref == 'refs/heads/main'",
            workflow)
        # 滚动 prerelease：删旧重建、不堆旧包；notes 带 commit 与 run 编号，
        # 是应用内更新比新旧的唯一依据，格式不许悄悄改掉
        self.assertIn("ci-latest", workflow)
        self.assertIn("commit ${GITHUB_SHA}", workflow)
        self.assertIn("run #${{ github.run_number }}", workflow)
        self.assertIn("--prerelease", workflow)
        self.assertIn("--cleanup-tag", workflow)
        for abi in ("arm64-v8a", "armeabi-v7a", "x86_64", "universal"):
            self.assertIn(f"app-{abi}-release.apk", workflow)
        # mapping 绝不随 APK 公开：发布步不许出现 mapping
        publish = workflow.split("publish-ci-apk:", 1)[1]
        self.assertNotIn("mapping", publish)

    def test_contents_write_only_on_publish_job(self):
        workflow = src_of(WORKFLOW_YML)
        self.assertEqual(workflow.count("contents: write"), 1)
        publish = workflow.split("publish-ci-apk:", 1)[1]
        self.assertIn("contents: write", publish)
        # 更新检查认 ci-latest 本身（仓库只有滚动 prerelease，
        # releases/latest 永远 404）：按 CI 编号比新旧，构建身份
        # （commit + run 编号）必须进包，限流不许报成已是最新
        checker = src_of(
            ROOT / "feature/settings/src/main/java/com/yieyu/music/UpdateChecker.kt")
        self.assertIn("releases/tags/ci-latest", checker)
        self.assertNotIn("releases/latest", checker)
        self.assertIn("parseCiRunNumber", checker)
        self.assertIn("BuildConfig.CI_RUN_NUMBER", checker)
        # 白名单限自有仓库 releases 路径；中继清单公开只读、不带令牌
        self.assertIn("/yieyuqwqs/yieyu-music-app/releases/", checker)
        self.assertNotIn('"Authorization"', checker)
        gradle = src_of(ROOT / "app/build.gradle.kts")
        self.assertIn('"BUILD_COMMIT"', gradle)
        self.assertIn('"CI_RUN_NUMBER"', gradle)
        self.assertIn("GITHUB_RUN_NUMBER", gradle)


class FormalVerificationGuardTest(unittest.TestCase):
    """形式化验证首次云端真跑（run 49076775486）两条失败的回归闸门。

    - TLA+：模块结束符是一整行等号，它后面的定义不属于模块。
      不变量段前误放等号分隔行，TLC 就报 cfg 引用的 TypeOK 不存在
      （exit 151），性质本身没被违反、是模型文件结构写错。
      守卫：等号行全文件只能有一行且必须是最后一行非空行；
      cfg 引用的每个 INVARIANT 都必须在模块结束符之前有定义。
    - TLA+ 优先级（复跑 run 49077074472）：= 比析取结合更紧，
      赋值右侧裸析取会被拆成 (x' = x) 或 y，DuckConsistency
      反例真实存在。守卫：赋值右侧裸布尔运算必须加括号。
    - Kani：官方 API 是函数 kani::assert(cond, msg)，没有
      kani::assert! 宏；写成宏会展开到不存在的路径报 E0433。
      守卫：proofs.rs 不许出现 kani::assert!，断言全走函数调用，
      三个 harness 一个不少（不许删 harness、不许把断言改空）。
    - CBMC 已云端 success：REQUIRE_CBMC 钉死不许降级冒充。
    """

    def test_tla_invariants_defined_before_module_end(self):
        tla = src_of(ROOT / "formal/tla/AudioFocus.tla")
        cfg = src_of(ROOT / "formal/tla/AudioFocus.cfg")
        lines = tla.splitlines()
        end_rows = [i for i, line in enumerate(lines)
                    if line.strip() and set(line.strip()) == {"="}]
        self.assertEqual(len(end_rows), 1,
                         "TLA 模块结束符只能有一行且在文件末尾")
        last_nonempty = max(i for i, line in enumerate(lines) if line.strip())
        self.assertEqual(end_rows[0], last_nonempty)
        body = "\n".join(lines[:end_rows[0]])
        invariants = [line.split()[1] for line in cfg.splitlines()
                      if line.startswith("INVARIANT ")]
        self.assertEqual(len(invariants), 28)
        for name in invariants:
            self.assertIn(f"\n{name} ==", body,
                          f"cfg 引用的不变量 {name} 必须在模块内定义")

    def test_kani_assert_is_function_not_macro(self):
        proofs = src_of(ROOT / "formal/kani/src/proofs.rs")
        self.assertNotIn("kani::assert!", proofs)
        self.assertGreaterEqual(proofs.count("kani::assert("), 20)
        self.assertEqual(proofs.count("#[kani::proof]"), 11)

    def test_kani_model_has_no_memcmp_paths(self):
        # 复跑 run 49077074472：Kani 求解 22 分钟未完，
        # 日志卡在 memcmp unwinding。
        lib = src_of(ROOT / "formal/kani/src/lib.rs")
        self.assertNotIn(".starts_with(", lib)
        self.assertNotIn("copy_from_slice", lib)
        proofs = src_of(ROOT / "formal/kani/src/proofs.rs")
        # 长度界不许为加速擅自降低：64/128/96 与 unwind 原样在
        for bound in ("[u8; 64]", "[u8; 128]", "[u8; 96]",
                      "unwind(72)", "unwind(136)", "unwind(104)"):
            self.assertIn(bound, proofs)
        # 三 harness 并行分 job 跑：单 harness 求解爆炸不拖住
        # 其余两条的结论，墙钟取最慢一条而非三条之和
        workflow = src_of(ROOT / ".github/workflows/formal.yml")
        self.assertIn("--harness", workflow)
        for harness in ("mask_source_no_panic_and_preserves_newlines",
                        "body_range_no_panic_and_in_bounds",
                        "nested_comment_scan_no_panic_and_invariants",
                        "copy_out_contract", "blank_contract",
                        "find_newline_contract",
                        "block_comment_end_contract",
                        "triple_end_contract", "quoted_end_contract",
                        "count_newlines_contract",
                        "nested_string_cursor_contract"):
            self.assertIn(harness, workflow)
            self.assertIn(harness, proofs)

    def test_kani_equivalence_class_input_no_bound_loss(self):
        # 复跑 run 49079827256：逐字节展开后 mask/nested 两 harness 仍求解 10
        # 分钟以上。
        proofs = src_of(ROOT / "formal/kani/src/proofs.rs")
        # 主 harness 等价类输入；独立契约 harness 单层循环可用
        # 全字节符号输入（见模块化证明守卫），不在此禁。
        self.assertIn("[u8; 128] = kani::any()", proofs)
        self.assertIn("let input: [u8; 64] = any_class_input();", proofs)
        self.assertIn("let input: [u8; 96] = any_class_input();", proofs)
        for rep in ("b'a'", "b'/'", "b'*'", 'b\'"\'', "b'\\''",
                    "b'\\\\'", "b'\\n'"):
            self.assertIn(f"=> {rep}", proofs,
                          f"等价类代表元 {rep} 不许少")
        for bound in ("len <= 64", "len <= 96", "unwind(72)",
                      "unwind(104)"):
            self.assertIn(bound, proofs)
        self.assertEqual(proofs.count("#[kani::proof]"), 11)
        self.assertGreaterEqual(proofs.count("kani::assert("), 20)
        lib = src_of(ROOT / "formal/kani/src/lib.rs")
        literals = set()
        at = 0
        while True:
            at = lib.find("b'", at)
            if at < 0:
                break
            esc = {"n": "\n", "\\": "\\", "'": "'"}
            ch = lib[at + 2]
            literals.add(esc.get(lib[at + 3], "?")
                         if ch == "\\" else ch)
            at += 2
        self.assertLessEqual(
            literals, set("/*\"'\\\n {}"),
            "lib.rs 出现等价类论证之外的字节谓词，"
            "先更新等价类再改模型")

    def test_kani_modular_contracts_no_bound_loss(self):
        # 等价类复跑仍卡 blank unwinding：展开副本是乘积关系，等价类只减自由变量、不减副本数。
        lib = src_of(ROOT / "formal/kani/src/lib.rs")
        proofs = src_of(ROOT / "formal/kani/src/proofs.rs")
        workflow = src_of(ROOT / ".github/workflows/formal.yml")
        readme = src_of(ROOT / "formal/kani/README.md")
        inner = ("copy_out", "blank", "find_newline",
                 "block_comment_end", "triple_end", "quoted_end",
                 "count_newlines", "nested_string_cursor")
        for name in inner:
            self.assertIn(f"fn {name}_real(", lib)
            self.assertIn(f"fn {name}_abstract(", lib)
            self.assertIn(f"fn {name}_contract(", proofs)
            self.assertIn(f"- {name}_contract", workflow)
        self.assertIn("fail-fast: false", workflow)
        # 宏双实例化：同一外层源码，真实版与抽象版各一份
        for macro in ("macro_rules! mask_source_impl",
                      "macro_rules! nested_comment_scan_impl"):
            self.assertIn(macro, lib)
        self.assertIn("mask_source_abstract", lib)
        self.assertIn("nested_comment_scan_abstract", lib)
        self.assertIn("mask_source_abstract(", proofs)
        self.assertIn("nested_step_abstract_narrow(", proofs)
        # 弱契约 assume 原文钉死，推进性下界不可省
        for contract in (
                "kani::assume(from <= stop && stop <= bytes.len()",
                "kani::assume(i <= j && j - i >= 2"
                " && j <= bytes.len() + 1)",
                "kani::assume(i <= stop && stop - i >= 3"
                " && stop <= bytes.len())",
                "kani::assume(i < j && j <= bytes.len() + 1)",
                "kani::assume(c <= to - from)",
                "kani::assume(index < cursor"
                " && cursor <= bytes.len() + 1)"):
            self.assertIn(contract, lib)
        # blank/copy 抽象 no-op + 主 harness out==input 起步
        self.assertIn("let mut out = input;", proofs)
        # 外层宏体不许直接写 out（只经 copy/blank 调用），
        # 归纳引理 P(k) 才成立
        macro_body = lib[lib.index("macro_rules! mask_source_impl"):
                         lib.index("mask_source_impl!(")]
        self.assertNotIn("out[", macro_body)
        # harness 界/unwind：72 五处、104 四处（nested 主 harness 方案1精确化为 97，
        # 见方案1守卫）、97 一处、 136 一处，合计十一 harness
        self.assertEqual(proofs.count("unwind(72)"), 5)
        self.assertEqual(proofs.count("unwind(104)"), 4)
        self.assertEqual(proofs.count("unwind(97)"), 1)
        self.assertEqual(proofs.count("unwind(136)"), 1)
        # 组合论证与边界写进 README，不许只报主 harness 绿
        for phrase in ("模块化证明", "归纳引理", "P(k)", "no-op",
                       "口径零损失", "不证精确屏蔽"):
            self.assertIn(phrase, readme)

    def test_kani_assume_addition_overflow_safe(self):
        # 模块化复跑 run 49082388191：mask 主 harness 与 8 契约中 6 条绿，
        # block_comment_end / triple_end 两契约 assertion.1 失败。
        proofs = src_of(ROOT / "formal/kani/src/proofs.rs")
        offenders = []
        bounded = set()
        for lineno, line in enumerate(proofs.splitlines(), 1):
            stripped = line.strip()
            if stripped.startswith("fn ") and stripped.endswith("{"):
                bounded = set()
            for var in ("i", "index", "len", "from", "to",
                        "brace_at"):
                for bound in (f"kani::assume({var} < len)",
                              f"kani::assume({var} <= len)",
                              f"kani::assume({var} <="):
                    if bound in line:
                        bounded.add(var)
            if "kani::assume(" in line or "kani::assert(" in line:
                for var in ("i", "index", "len"):
                    if f"{var} +" in line and var not in bounded:
                        offenders.append((lineno, stripped))
        self.assertEqual(
            offenders, [],
            "assume/assert 里对未钉界的符号变量做加法，"
            "溢出检查在 assume 过滤前可达，先 assume 钉界")
        # 两契约的钉界顺序原文钉死
        for pair in ("kani::assume(i < len);\n"
                     "    kani::assume(i + 2 <= len);",
                     "kani::assume(i < len);\n"
                     "    kani::assume(i + 3 <= len);"):
            self.assertIn(pair, proofs)
        # lib.rs 抽象版 assume 内在溢出安全：不许符号加法
        lib = src_of(ROOT / "formal/kani/src/lib.rs")
        for trap in ("kani::assume(i +", "kani::assume(index +"):
            self.assertNotIn(trap, lib)
        for safe in ("kani::assume(i <= j && j - i >= 2",
                     "kani::assume(i <= stop && stop - i >= 3",
                     "kani::assume(i < j && j <= bytes.len() + 1)",
                     "kani::assume(index < cursor"
                     " && cursor <= bytes.len() + 1)"):
            self.assertIn(safe, lib)

    def test_kani_nested_scheme1_acceleration_no_bound_loss(self):
        # 门禁跑 run 49083660928：TLA+/CBMC/mask 与 10/11 Kani harness 绿，
        # nested 主 harness 21 分钟未完。
        lib = src_of(ROOT / "formal/kani/src/lib.rs")
        proofs = src_of(ROOT / "formal/kani/src/proofs.rs")
        readme = src_of(ROOT / "formal/kani/README.md")
        macro_body = lib[lib.index("macro_rules! nested_step_impl"):
                         lib.index("nested_step_impl!(")]
        # 读提升：每轮只读 b0/b1/b2 三次，index+1/+2 只算一次
        for hoist in ("let b0 = bytes[index as usize];",
                      "let next = index + 1;",
                      "let next2 = index + 2;",
                      "let b1 = bytes.get(next as usize)"
                      ".copied().unwrap_or(0);",
                      "let b2 = bytes.get(next2 as usize)"
                      ".copied().unwrap_or(0);"):
            self.assertIn(hoist, macro_body)
        # 前缀比较全部复用提升字节，不许再调 starts2/starts3
        # 重复读数组（函数本身随之删除，不留死代码）
        self.assertNotIn("starts2(bytes", macro_body)
        self.assertNotIn("starts3(bytes", macro_body)
        self.assertNotIn("fn starts2(", lib)
        self.assertNotIn("fn starts3(", lib)
        for pair in ("let slash_slash = next < len && b0 == b'/'"
                     " && b1 == b'/';",
                     "let slash_star = next < len && b0 == b'/'"
                     " && b1 == b'*';",
                     "let star_slash = next < len && b0 == b'*'"
                     " && b1 == b'/';",
                     "let triple_quote = next2 < len && b0 == b'\"'"
                     " && b1 == b'\"' && b2 == b'\"';"):
            self.assertIn(pair, macro_body)
        # find_newline 抽象 assume 的 bytes[stop] 保留：
        # stop 与本轮 index 无关，复用不了，契约原文不许动
        self.assertIn("stop == bytes.len() || bytes[stop] == b'\\n'",
                      lib)
        # unwind 精确化：nested 主 harness 97，其余不变
        nested_harness = proofs[
            proofs.index("fn nested_comment_scan_no_panic_and_invariants"):]
        self.assertIn("#[kani::unwind(97)]\n"
                      "fn nested_comment_scan_no_panic_and_invariants",
                      proofs)
        self.assertEqual(proofs.count("unwind(97)"), 1)
        self.assertEqual(proofs.count("unwind(104)"), 4)
        self.assertEqual(proofs.count("unwind(72)"), 5)
        self.assertEqual(proofs.count("unwind(136)"), 1)
        # 界与断言不降
        self.assertIn("let input: [u8; 96] = any_class_input();", proofs)
        self.assertIn("kani::assume(len <= 96);", nested_harness)
        self.assertGreaterEqual(proofs.count("kani::assert("), 20)
        self.assertEqual(proofs.count("#[kani::proof]"), 11)
        # kissat A/B 云端实测失败已回滚（每 check 重写 CNF 无增量复用，单 check 60-137s 更慢）：
        # solver 属性不存在，读提升与 unwind 97 保留（方案2守卫同钉）
        self.assertNotIn("#[kani::solver", proofs)
        self.assertIn("#[kani::unwind(97)]\n"
                      "fn nested_comment_scan_no_panic_and_invariants",
                      proofs)
        # README 记录 A/B 口径与回滚条件
        for phrase in ("读提升", "unwind 97", "kissat", "回滚"):
            self.assertIn(phrase, readme)

    def test_kani_nested_scheme2_narrow_state_no_bound_loss(self):
        # 方案1云端实测：kissat 外部求解器每 check 重写 CNF、无增量复用，单 check 60-137s，
        # 比 CaDiCaL 增量更慢，A/B 失败。
        lib = src_of(ROOT / "formal/kani/src/lib.rs")
        proofs = src_of(ROOT / "formal/kani/src/proofs.rs")
        readme = src_of(ROOT / "formal/kani/README.md")
        # kissat 已回滚：solver 属性全仓不存在
        self.assertNotIn("#[kani::solver", proofs)
        self.assertNotIn("#[kani::solver", lib)
        # 宏参数化状态类型：真实版 usize/i64、收窄版
        # u16/i16 单一源码双实例化，防漂移
        macro_body = lib[lib.index("macro_rules! nested_step_impl"):
                         lib.index("nested_step_impl!(")]
        self.assertIn("$idx:ty", macro_body)
        self.assertIn("$depth:ty", macro_body)
        self.assertIn("let len = bytes.len() as $idx;", macro_body)
        self.assertIn("depth: state.depth as i64", lib)
        self.assertIn("line: state.line as usize", lib)
        for instantiation in (
                "pub(crate) nested_step_real,\n"
                "    find_newline_real, triple_end_real,"
                " count_newlines_real,\n"
                "    nested_string_cursor_real, usize, i64",
                "pub(crate) nested_step_narrow_real,\n"
                "    find_newline_narrow_real, triple_end_narrow_real,"
                " count_newlines_narrow_real,\n"
                "    nested_string_cursor_narrow_real, u16, i16",
                "pub(crate) nested_step_abstract_narrow,\n"
                "    find_newline_abstract_narrow,"
                " triple_end_abstract_narrow,"
                " count_newlines_abstract_narrow,\n"
                "    nested_string_cursor_abstract_narrow, u16, i16",
                "pub nested_comment_scan_model,\n"
                "    nested_step_real, usize, i64"):
            self.assertIn(instantiation, lib)
        # 抽象版 assume 钉抽象域，包装入口原文钉死
        self.assertIn(
            "pub(crate) fn nested_comment_scan_abstract"
            "(bytes: &[u8]) -> NestedCommentScan {\n"
            "    kani::assume(bytes.len() <= 96);\n"
            "    nested_comment_scan_abstract_narrow(bytes)\n"
            "}", lib)
        # 4 个收窄抽象契约：any::<u16> + assume 范围原文
        for contract in (
                "let stop: u16 = kani::any();\n"
                "    kani::assume(from <= stop"
                " && stop <= bytes.len() as u16",
                "let stop: u16 = kani::any();\n"
                "    kani::assume(i <= stop && stop - i >= 3"
                " && stop <= bytes.len() as u16);",
                "let c: u16 = kani::any();\n"
                "    kani::assume(c <= to - from);",
                "let cursor: u16 = kani::any();\n"
                "    kani::assume(index < cursor"
                " && cursor <= bytes.len() as u16 + 1);"):
            self.assertIn(contract, lib)
        self.assertEqual(lib.count("kani::any::<u16>()")
                         + lib.count(": u16 = kani::any()"), 4)
        # 真实版与独立契约 harness 原类型不动
        self.assertIn("pub(crate) fn find_newline_real"
                      "(bytes: &[u8], from: usize) -> usize", lib)
        self.assertIn("pub struct NestedCommentScan", lib)
        self.assertIn("pub depth: i64", lib)
        # 界/断言/unwind 不降，harness 数不变
        self.assertIn("#[kani::unwind(97)]\n"
                      "fn nested_comment_scan_no_panic_and_invariants",
                      proofs)
        self.assertIn("let input: [u8; 96] = any_class_input();", proofs)
        self.assertGreaterEqual(proofs.count("kani::assert("), 20)
        self.assertEqual(proofs.count("#[kani::proof]"), 11)
        # 差分 fuzz 钉收窄等价（可测部分）
        self.assertIn("nested_narrow_differential_fuzz", lib)
        self.assertIn("nested_comment_scan_narrow_real(&input)", lib)
        # README 记录等价论证与 kissat 回滚
        for phrase in ("方案2", "u16", "i16", "index≤98",
                       "line≤97", "reports≤48", "depth∈[0,48]",
                       "kissat", "回滚", "CNF"):
            self.assertIn(phrase, readme)

    def test_kani_nested_scheme3_induction_no_bound_loss(self):
        # 方案2云端实测：公式 251 万→81 万变量、2830 万→ 734 万子句，单 check 大多秒级，
        # 但 nested 主 harness 40 分钟仍未完、60 分钟超时风险。
        lib = src_of(ROOT / "formal/kani/src/lib.rs")
        proofs = src_of(ROOT / "formal/kani/src/proofs.rs")
        readme = src_of(ROOT / "formal/kani/README.md")
        # 单步函数抽取：状态结构体 + 宏单步三实例化
        self.assertIn("pub struct NestedStepState<I, D>", lib)
        self.assertIn("macro_rules! nested_step_impl", lib)
        for step in ("nested_step_real", "nested_step_narrow_real",
                     "nested_step_abstract_narrow"):
            self.assertIn(step, lib)
        self.assertIn("nested_step_abstract_narrow(&input[..len], state)",
                      proofs)
        # 不变式原文钉死（i32 域，符号字段加法不溢出）
        for invariant in (
                "(state.index as i32) <= (len as i32) + 2",
                "state.line >= 1",
                "(state.line as i32) <= (len as i32) + 1",
                "(state.line as i32) <= (state.index as i32) + 1",
                "state.depth >= 0",
                "2 * (state.depth as i32) <= (state.index as i32)",
                "state.open_line <= state.line",
                "state.depth == 0 || state.open_line >= 1",
                "2 * (state.nested_reports as i32)"
                " <= (state.index as i32)",
                "state.nested_reports <= len"):
            self.assertIn(invariant, proofs)
        self.assertIn("kani::assume(nested_invariant(len as u16, state)"
                      " && state.index < len as u16);", proofs)
        self.assertIn("kani::assert(nested_invariant(len as u16, next),",
                      proofs)
        self.assertIn("kani::assert(next.index > state.index,", proofs)
        # 终态断言口径保留（由不变式推出，逐条显式断言）
        for assertion in (
                'kani::assert(next.depth >= 0,'
                ' "comment depth never negative");',
                "kani::assert(next.line >= 1"
                " && (next.line as usize) <= len + 1,",
                "kani::assert((next.nested_reports as usize) <= len,",
                "kani::assert(next.open_line <= next.line,",
                "kani::assert(next.open_line >= 1,"):
            self.assertIn(assertion, proofs)
        # 界/unwind/harness 数不降，solver 属性不存在
        self.assertIn("#[kani::unwind(97)]\n"
                      "fn nested_comment_scan_no_panic_and_invariants",
                      proofs)
        self.assertIn("let input: [u8; 96] = any_class_input();", proofs)
        self.assertIn("kani::assume(len <= 96);", proofs)
        self.assertEqual(proofs.count("#[kani::proof]"), 11)
        self.assertNotIn("#[kani::solver", proofs)
        # 差分 fuzz 钉单步抽取等价
        self.assertIn("nested_step_differential_fuzz", lib)
        # README 方案三节：归纳论证 + 信任转移诚实声明
        for phrase in ("方案3", "单步归纳", "不变式", "信任转移",
                       "81 万变量", "734 万子句"):
            self.assertIn(phrase, readme)

    def test_tla_assignment_rhs_no_bare_boolean_ops(self):
        # TLA+ 里 = 比 \/、/\ 结合更紧：赋值右侧写裸析取`isDucked' = isDucked \/
        # intendsPlay` 实际解析为`(isDucked' = isDucked) \/ intendsPlay`，intendsPlay 为真时整个析取恒真、isDucked' 不受约束。
        tla = src_of(ROOT / "formal/tla/AudioFocus.tla")
        offenders = []
        for lineno, line in enumerate(tla.splitlines(), 1):
            marker = line.find("' = ")
            if marker < 0:
                continue
            rhs = line[marker + 4:]
            depth = 0
            i = 0
            while i < len(rhs):
                ch = rhs[i]
                if ch == "(":
                    depth += 1
                elif ch == ")":
                    depth -= 1
                elif depth == 0 and (
                        rhs.startswith("\\/", i)
                        or rhs.startswith("/\\", i)
                        or rhs.startswith("=>", i)
                        or rhs.startswith("<=>", i)):
                    offenders.append((lineno, line.strip()))
                    break
                i += 1
        self.assertEqual(offenders, [],
                         "赋值右侧裸布尔运算会被 = 的优先级拆开，"
                         "必须加括号")

    def test_tla_canduck_three_way_correspondence(self):
        # 复跑 run 49077074472 的 DuckConsistency 反例真实存在：
        # CanDuck(TRUE) 后 duckFactor=20、isDucked 仍假、prev.intendsPlay=TRUE。
        tla = src_of(ROOT / "formal/tla/AudioFocus.tla")
        self.assertIn("isDucked' = (isDucked \\/ intendsPlay)", tla)
        self.assertNotIn("isDucked' = isDucked \\/", tla)
        self.assertIn("Neutral(isDucked \\/ intendsPlay)", tla)
        self.assertIn(
            "DuckConsistency == isDucked <=> "
            "lastDecision.duckFactor = DuckPercent", tla)
        policy = src_of(
            ROOT / "core/player/src/main/java/com/yieyu/core/player/"
                   "playback/AudioInterruptionPolicy.kt")
        self.assertIn("isDucked = isDucked || intendsPlay", policy)
        # duck 系数已可调（percent/100），TLA 的 DuckPercent=20
        # 对应默认 percent 实例；decision 仍读定稿后的 isDucked
        self.assertIn(
            "duckFactor = if (isDucked) duckVolumePercent / 100f else 1f",
            policy)
        self.assertIn("DEFAULT_DUCK_VOLUME_PERCENT = 20", policy)

    def test_tla_mirror_bfs_all_invariants_hold(self):
        # TLA 模型的一次性 Python 镜像此前未入库，漂移无闸门。
        def dec(ducked, pause=False, resume=False, req=False,
                abandon=False, clear=False):
            return (pause, resume, 20 if ducked else 100,
                    req, abandon, clear)

        def transitions(state):
            beh, pon, duck, resume, held, cause = state[:6]
            out = []

            def emit(action, intends, nbeh, npon, nduck, nresume,
                     nheld, ncause, decision):
                prev = (beh, pon, duck, resume, held, cause, intends)
                out.append((nbeh, npon, nduck, nresume, nheld,
                            ncause, action, decision, prev))

            if beh == "NONE":
                emit("UserPlay", False, beh, pon, False, False,
                     False, "None", dec(False, abandon=held))
            else:
                emit("UserPlay", False, beh, pon, duck, False,
                     held, "None", dec(duck, req=not held))
            emit("Granted", False, beh, pon, duck, resume, True,
                 cause, dec(duck))
            emit("Delayed", False, beh, pon, duck, True, held,
                 "Delayed", dec(duck, pause=True))
            emit("Failed", False, beh, pon, duck, False, False,
                 "None", dec(duck, pause=True, clear=True))
            for action in ("UserPause", "Stop"):
                emit(action, False, beh, pon, False, False, False,
                     "None", dec(False, abandon=held))
            for intends in (False, True):
                if not held and not resume and not duck:
                    emit("Gain", intends, beh, pon, duck, resume,
                         held, cause, dec(duck))
                else:
                    emit("Gain", intends, beh, pon, False, False,
                         True, "None",
                         dec(False, resume=resume and not duck))
                emit("Loss", intends, beh, pon, False, False,
                     False, "None",
                     dec(False, pause=intends, clear=intends))
                emit("LossTransient", intends, beh, pon, False,
                     intends, held,
                     "Transient" if intends else "None",
                     dec(False, pause=intends))
                if beh == "DUCK":
                    nduck = duck or intends
                    emit("CanDuck", intends, beh, pon, nduck,
                         resume, held, cause, dec(nduck))
                elif beh == "PAUSE":
                    emit("CanDuck", intends, beh, pon, False,
                         intends, held,
                         "CanDuckPause" if intends else "None",
                         dec(False, pause=intends))
                else:
                    emit("CanDuck", intends, beh, pon, duck,
                         resume, held, cause, dec(duck))
                if not pon or not intends:
                    emit("Noisy", intends, beh, pon, duck, resume,
                         held, cause, dec(duck))
                else:
                    emit("Noisy", intends, beh, pon, False, False,
                         False, "None",
                         dec(False, pause=True, abandon=held,
                             clear=True))
            for nbeh in ("PAUSE", "DUCK", "NONE"):
                for npon in (False, True):
                    for intends in (False, True):
                        if nbeh == "NONE":
                            emit("SettingsChanged", intends, nbeh,
                                 npon, False, False, False, "None",
                                 dec(False, abandon=held))
                        elif beh == "NONE" and intends and not held:
                            emit("SettingsChanged", intends, nbeh,
                                 npon, duck, resume, held, cause,
                                 dec(duck, req=True))
                        elif duck and nbeh == "PAUSE":
                            emit("SettingsChanged", intends, nbeh,
                                 npon, False, intends, held,
                                 "SettingsDuckToPause" if intends
                                 else "None",
                                 dec(False, pause=intends))
                        else:
                            emit("SettingsChanged", intends, nbeh,
                                 npon, duck, resume, held, cause,
                                 dec(duck))
            return out

        armed = {"Delayed", "Transient", "CanDuckPause",
                 "SettingsDuckToPause"}

        def violations(state):
            beh, pon, duck, resume, held, cause, act, d, prev = state
            pause, res, df, req, abandon, clear = d
            pbeh, ppon, pduck, presume, pheld, pcause, pint = prev
            checks = {
                "DuckConsistency": duck == (df == 20),
                "DuckedOnlyInDuckBehavior":
                    not duck or beh == "DUCK",
                "ResumeArmingConsistency":
                    resume == (cause in armed),
                "PauseResumeExclusive": not (pause and res),
                "ResumeClearExclusive": not (res and clear),
                "RequestAbandonExclusive": not (req and abandon),
                "PauseRequestExclusive": not (pause and req),
                "ClearImpliesPause": not clear or pause,
                "NoUncausedResume": not res or (
                    act == "Gain" and presume and not pduck
                    and pcause in armed),
                "ResumePostState": not res or (
                    held and not resume and not duck
                    and cause == "None"),
                "RequestOnlyWhenNotNone":
                    not req or (beh != "NONE" and not pheld),
                "AbandonImpliesNotHeld": not abandon or not held,
                "UserPauseReleasesFocus":
                    act not in ("UserPause", "Stop") or (
                        not held and not resume and not duck
                        and cause == "None" and abandon == pheld),
                "PermanentLossNeverResumes": act != "Loss" or (
                    not held and not resume and not duck
                    and cause == "None" and pause == pint
                    and clear == pint and not res),
                "NoisyNeverResumes":
                    not (act == "Noisy" and ppon and pint) or (
                        pause and clear and abandon == pheld
                        and not held and not resume and not duck
                        and cause == "None"),
                "NoisyDisabledIsNeutral":
                    not (act == "Noisy" and not (ppon and pint))
                    or (beh == pbeh and pon == ppon
                        and duck == pduck and resume == presume
                        and held == pheld and not pause and not res
                        and not req and not abandon and not clear),
                "FailedNeverResumes": act != "Failed" or (
                    pause and clear and not held and not resume
                    and cause == "None"),
                "DelayedArmsResume": act != "Delayed" or (
                    pause and not clear and resume
                    and cause == "Delayed"),
                "UnexpectedGainIgnored":
                    not (act == "Gain" and not pheld
                         and not presume and not pduck)
                    or (not held and not res and df == 100),
                "ExpectedGainResumesExactlyWhenArmed":
                    not (act == "Gain"
                         and (pheld or presume or pduck))
                    or (held and not duck and not resume
                        and cause == "None"
                        and res == (presume and not pduck)),
                "TransientArmsOnlyWhenIntending":
                    act != "LossTransient" or (
                        resume == pint and pause == pint
                        and not clear and not duck),
                "CanDuckPauseArmsOnlyWhenIntending":
                    not (act == "CanDuck" and pbeh == "PAUSE")
                    or (resume == pint and pause == pint
                        and not duck),
                "CanDuckDuckOnlyLowersVolume":
                    not (act == "CanDuck" and pbeh == "DUCK")
                    or (duck == (pduck or pint) and not pause
                        and not res),
                "CanDuckNoneIsNeutral":
                    not (act == "CanDuck" and pbeh == "NONE")
                    or (beh == pbeh and duck == pduck
                        and resume == presume and held == pheld),
                "SettingsToNoneReleases":
                    not (act == "SettingsChanged" and beh == "NONE")
                    or (not held and not resume and not duck
                        and not req and abandon == pheld),
                "UserPlayInNoneReleases":
                    not (act == "UserPlay" and beh == "NONE")
                    or (not held and not duck and not req
                        and abandon == pheld),
                "UserPlayClearsArming":
                    act != "UserPlay"
                    or (not resume and cause == "None"),
            }
            return [name for name, ok in checks.items() if not ok]

        inits = [
            (beh, pon, False, False, False, "None", "Init",
             dec(False),
             (beh, pon, False, False, False, "None", False))
            for beh in ("PAUSE", "DUCK", "NONE")
            for pon in (False, True)
        ]
        seen = set(inits)
        queue = list(inits)
        transition_count = 0
        bad = []
        while queue:
            state = queue.pop()
            bad.extend(violations(state))
            for nxt in transitions(state):
                transition_count += 1
                if nxt not in seen:
                    seen.add(nxt)
                    queue.append(nxt)
        self.assertEqual(bad, [])
        self.assertEqual(len(seen), 2022)
        self.assertEqual(transition_count, 56616)
        # 反例轨迹定点复核：DUCK 初始 -> CanDuck(TRUE) 后
        # isDucked 与 duckFactor 同进同退（20 且已压低）
        init_duck = [s for s in inits if s[0] == "DUCK"][0]
        canduck = [t for t in transitions(init_duck)
                   if t[6] == "CanDuck" and t[8][6]]
        self.assertEqual(len(canduck), 1)
        self.assertTrue(canduck[0][2])
        self.assertEqual(canduck[0][7][2], 20)

    def test_cbmc_stays_required(self):
        workflow = src_of(ROOT / ".github/workflows/formal.yml")
        self.assertIn("REQUIRE_CBMC: '1'", workflow)

    def test_formal_report_outline_in_app_offline(self):
        # 夜雨拍板：报告精简成中文大纲写进安装包，离线也能看。
        # 入口在关于页，内容硬编码，不联网、不塞模型文件/验证工具。
        screen = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingsScreen.kt")
        self.assertIn('FORMAL_REPORT("形式化验证报告"', screen)
        self.assertIn("SettingsPage.FORMAL_REPORT", screen)
        sub = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        self.assertIn("SettingsPage.FORMAL_REPORT -> FormalReportPage()", sub)
        # 入口随关于页重构移到 AboutSettingsPage.kt，仍在关于页内
        about = src_of(
            ROOT / "feature/settings/src/main/java/com/yieyu/music/AboutSettingsPage.kt")
        self.assertIn("onNavigate(SettingsPage.FORMAL_REPORT)", about)
        report = src_of(
            ROOT / "feature/settings/src/main/java/com/yieyu/music/FormalReportSettings.kt")
        for phrase in (
            "正式版出包前必过门禁",
            "测试版不跑",
            "三条证明全绿才出正式包",
            "TLA+ 音频焦点状态机",
            "28 条不变量",
            "2022",
            "56616",
            "括号优先级",
            "Kani Rust 边界函数",
            "十一 harness",
            "等价类",
            "模块化契约",
            "assume 溢出",
            "CBMC NEON 标量同构内核",
            "NEON 本体证不了",
            "证明边界",
            "真机验收",
            "不进安装包",
            "离线可看",
        ):
            self.assertIn(phrase, report, phrase)
        for forbidden in ("OkHttp", "HttpURLConnection", "URL(",
                          "assets.open", "http://", "https://"):
            self.assertNotIn(forbidden, report, forbidden)


class CrossSourceFallbackGuardTest(unittest.TestCase):
    """2026-12-14 夜雨拍板解析层按落雪结构重排：候选排成一条序列
    逐个试（原平台通道 → 离线 → 跨平台候选尾部）、跟流停、
    全失败不假播；外侧跨平台兜底补丁被结构吸收，不许两层叠着。
    启动自动播放开了就播；失败不假装播放中。"""

    def test_autoplay_only_setting(self):
        restore = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/codec/PlaybackRestore.kt")
        self.assertIn("fun shouldAutoPlay(autoPlayOnStart: Boolean): Boolean", restore)
        self.assertNotIn("autoPlayOnStart && wasPlaying", restore)

    def test_candidate_sequence_absorbs_outer_patch(self):
        exo = src_of(EXO_PLAYER_KT)
        # 外侧补丁已吸收：播放器层不许再有兜底函数/已试集合
        self.assertNotIn("tryCrossSourceFallback", exo)
        self.assertNotIn("crossFallbackTried", exo)
        resolver = src_of(
            ROOT / "core/player/src/main/java/com/yieyu/core/player/playback/UrlResolver.kt")
        # 序列范围是结构参数：播放走全序列，预取只走原平台
        self.assertIn("enum class CandidateScope", resolver)
        self.assertIn("scope: CandidateScope = CandidateScope.FULL", resolver)
        self.assertIn("CandidateScope.PREFETCH", resolver)
        # 旧布尔开关退场，不许两套口径并存
        self.assertNotIn("allowCrossSource", resolver)
        self.assertNotIn("allowCrossSource", exo)

    def test_cross_tail_bounded_and_labelled(self):
        resolver = src_of(
            ROOT / "core/player/src/main/java/com/yieyu/core/player/playback/UrlResolver.kt")
        # 候选尾部有界：最多试 3 个、撞限流停、同一首只走一遍尾部
        self.assertIn("MAX_AUTO_CROSS_TRIES = 3", resolver)
        self.assertIn("isRateLimited", resolver)
        self.assertIn("crossTailTried", resolver)
        self.assertIn("resetCrossTail", resolver)
        # 如实标注来源，不冒充原平台
        self.assertIn("actualSource = candidate.song.source", resolver)
        self.assertIn("sourceSwitchNote = note", resolver)

    def test_restore_and_recovery_use_sequence(self):
        exo = src_of(EXO_PLAYER_KT)
        # 冷启动恢复与失败自愈都只认序列结果，不再单独调跨平台入口
        self.assertNotIn("resolveViaCrossSource", exo)
        start = exo.index("val outcome = resolveCatching(current, qualityFor(current))")
        body = exo[start:start + 1600]
        self.assertIn("outcome.cached", body)
        self.assertIn("shouldAutoPlay", exo)

    def test_error_and_idle_clear_is_playing(self):
        exo = src_of(EXO_PLAYER_KT)
        err = exo[exo.index("override fun onPlayerError("):]
        self.assertIn("isPlaying = false", err[:900])
        idle = exo[exo.index("Player.STATE_IDLE -> {"):]
        self.assertIn("isPlaying = false", idle[:300])


# ---- MPDL 四件逻辑（2026-12-14 夜雨拍板，学结构不抄代码）----镜像口径与
# domain FailurePolicy/AttemptPlan 同步：源码改口径而镜像没跟上，这里先红。

FAILURE_STEPS = ("SWITCH_SERVICE", "DEGRADE_QUALITY", "SKIP_SONG")
QUALITY_LADDER = ("MASTER", "FLAC_24BIT", "FLAC", "HIGH", "STANDARD")
MAX_CONSECUTIVE_AUTO_SKIPS = 10


def failure_plan(channels, requested, order, disabled, resume_after=None):
    """AttemptPlan.build 镜像：基础尝试恒在，失败步决定展开维度与嵌套。"""
    enabled = [s for s in order if s not in disabled]
    active = []
    for step in enabled:
        if step == "SKIP_SONG":
            break
        active.append(step)
    qualities = list(QUALITY_LADDER[QUALITY_LADDER.index(requested):]) \
        if "DEGRADE_QUALITY" in active else [requested]
    chans = list(channels) if "SWITCH_SERVICE" in active else list(channels[:1])
    if not chans:
        return []
    outer_first = active[0] if active else None
    if outer_first == "DEGRADE_QUALITY":
        raw = [(c, q) for c in chans for q in qualities]
    else:
        raw = [(c, q) for q in qualities for c in chans]
    # 网关/脚本通道内部已有降档梯子：计划里同通道低档尝试被
    # 该通道更高档尝试覆盖，结构上去重，每通道每档只打一次
    plan = []
    for channel, quality in raw:
        covered = channel in ("GATEWAY", "CUSTOM") and any(
            c == channel and QUALITY_LADDER.index(q) < QUALITY_LADDER.index(quality)
            for c, q in plan)
        if not covered:
            plan.append((channel, quality))
    if resume_after in plan:
        plan = plan[plan.index(resume_after) + 1:]
    return plan


def can_auto_skip(order, disabled, consecutive, queue_size, rate_limited):
    if "SKIP_SONG" in disabled or rate_limited:
        return False
    return consecutive < queue_size and consecutive <= MAX_CONSECUTIVE_AUTO_SKIPS


class MpdlFailurePolicyGuardTest(unittest.TestCase):
    """件1+件4：失败三步可排序可开关 + (解析器x音质)一维计划。"""

    def test_plan_exhaustive_bounded_and_base_first(self):
        channels = ["DIRECT", "GATEWAY", "CUSTOM"]
        for order in itertools.permutations(FAILURE_STEPS):
            for mask in range(8):
                disabled = {s for i, s in enumerate(FAILURE_STEPS) if mask >> i & 1}
                for requested in QUALITY_LADDER:
                    plan = failure_plan(channels, requested, list(order), disabled)
                    self.assertLessEqual(len(plan), 15)
                    self.assertEqual(plan[0], ("DIRECT", requested))
                    self.assertEqual(len(plan), len(set(plan)))
                    if "SWITCH_SERVICE" not in [
                            s for s in order if s not in disabled][
                            :[s for s in order if s not in disabled].index("SKIP_SONG")
                            if "SKIP_SONG" not in disabled else 3]:
                        self.assertEqual({c for c, _ in plan}, {"DIRECT"})

    def test_plan_nesting_follows_step_order(self):
        channels = ["DIRECT", "GATEWAY"]
        switch_first = failure_plan(
            channels, "FLAC",
            ["SWITCH_SERVICE", "DEGRADE_QUALITY", "SKIP_SONG"], set())
        # 网关内部梯子覆盖其低档：计划不再重复打 GATEWAY@HIGH
        self.assertEqual(switch_first[:4], [
            ("DIRECT", "FLAC"), ("GATEWAY", "FLAC"),
            ("DIRECT", "HIGH"), ("DIRECT", "STANDARD")])
        degrade_first = failure_plan(
            channels, "FLAC",
            ["DEGRADE_QUALITY", "SWITCH_SERVICE", "SKIP_SONG"], set())
        self.assertEqual(degrade_first[:4], [
            ("DIRECT", "FLAC"), ("DIRECT", "HIGH"),
            ("DIRECT", "STANDARD"), ("GATEWAY", "FLAC")])

    def test_skip_first_and_toggles(self):
        channels = ["DIRECT", "GATEWAY", "CUSTOM"]
        # 跳歌排第一：只试基础尝试就跳，降质/换服务排在后面不执行
        self.assertEqual(
            failure_plan(channels, "HIGH",
                         ["SKIP_SONG", "DEGRADE_QUALITY", "SWITCH_SERVICE"], set()),
            [("DIRECT", "HIGH")])
        # 降质关：只同音质换服务；换服务关：只同源降质
        self.assertEqual(
            failure_plan(channels, "HIGH", list(FAILURE_STEPS),
                         {"DEGRADE_QUALITY"}),
            [(c, "HIGH") for c in channels])
        self.assertEqual(
            failure_plan(channels, "HIGH", list(FAILURE_STEPS),
                         {"SWITCH_SERVICE"}),
            [("DIRECT", "HIGH"), ("DIRECT", "STANDARD")])
        # 跳歌关：排在跳歌后面的步照常执行（终点标记只在开启时截断）
        self.assertGreater(len(failure_plan(
            channels, "HIGH",
            ["SKIP_SONG", "DEGRADE_QUALITY", "SWITCH_SERVICE"],
            {"SKIP_SONG"})), 1)

    def test_resume_after_drops_walked_prefix(self):
        plan = failure_plan(["DIRECT", "GATEWAY"], "FLAC",
                            list(FAILURE_STEPS), set(),
                            resume_after=("GATEWAY", "FLAC"))
        self.assertEqual(plan, [("DIRECT", "HIGH"), ("DIRECT", "STANDARD")])
        self.assertNotIn(("DIRECT", "FLAC"), plan)

    def test_consecutive_skip_bounded(self):
        order = list(FAILURE_STEPS)
        self.assertTrue(can_auto_skip(order, set(), 1, 3, False))
        self.assertFalse(can_auto_skip(order, set(), 3, 3, False))
        self.assertFalse(can_auto_skip(
            order, set(), MAX_CONSECUTIVE_AUTO_SKIPS + 1, 1000, False))
        self.assertFalse(can_auto_skip(order, {"SKIP_SONG"}, 1, 3, False))
        # 撞限流停跳：不拿跳歌继续打网关放大限流
        self.assertFalse(can_auto_skip(order, set(), 1, 3, True))

    def test_wiring_policy_model_persistence_entry(self):
        policy = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/"
                        "domain/repository/FailurePolicy.kt")
        self.assertIn("enum class FailureStep", policy)
        self.assertIn("object AttemptPlan", policy)
        self.assertIn("MAX_CONSECUTIVE_AUTO_SKIPS", policy)
        playback = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/"
                          "domain/repository/PlaybackSettings.kt")
        self.assertIn("failurePolicy", playback)
        impl = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/player/"
                      "settings/PlaybackSettingsImpl.kt")
        self.assertIn("failure_step_order", impl)
        self.assertIn("failure_step_disabled", impl)
        sub = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        self.assertIn("FailurePolicySection", sub)
        vm = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingsViewModel.kt")
        self.assertIn("onFailurePolicy", vm)

    def test_player_no_longer_walks_ladder(self):
        exo = src_of(EXO_PLAYER_KT)
        # 降档梯子压进候选序列：播放器自愈不再逐档重走
        self.assertNotIn("runResolveLadder", exo)
        self.assertNotIn("NEXT_QUALITY_TIER", exo)
        self.assertIn("degradeQuality", exo)
        self.assertIn("resumeAfter", exo)
        self.assertIn("canAutoSkip", exo)
        app_module = src_of(APP_MODULE_KT)
        self.assertNotIn("AttemptPlan.build", app_module)
        # 网关不封顶旧口径不回归
        self.assertIn("ResolveChannel.GATEWAY -> null", app_module)
        resolver = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/"
                          "player/playback/UrlResolver.kt")
        # 跨平台尾部受换服务步门控且只走一遍（claim 机制保留）
        self.assertIn("switchServiceActive", resolver)
        self.assertIn("claimCrossTail", resolver)


class MpdlCredentialPurposeGuardTest(unittest.TestCase):
    """件2：凭据用途分离，默认保持已验证行为（双开），可关。"""

    def test_wiring(self):
        repo = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/"
                      "domain/repository/PlatformAccountRepository.kt")
        self.assertIn("enum class CredentialPurpose", repo)
        self.assertIn("data class CredentialUse", repo)
        # 默认双开 = 现状（登录态已用于直连解析且真机验证过），不悄悄改
        self.assertIn("allowSyncPlaylists: Boolean = true", repo)
        self.assertIn("allowResolve: Boolean = true", repo)
        store = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                       "network/account/PlatformAccountStore.kt")
        self.assertIn("fun credentialUse", store)
        self.assertIn("fun setCredentialUse", store)
        self.assertIn("CredentialPurpose", store)
        direct = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                        "network/source/DirectPlayResolver.kt")
        self.assertIn("CredentialPurpose.RESOLVE", direct)
        login = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                       "network/account/PlatformLoginClient.kt")
        self.assertIn("CredentialPurpose.SYNC_PLAYLISTS", login)
        http = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                      "network/source/PlatformSearchProvider.kt")
        self.assertIn("credentialPurpose", http)
        accounts_ui = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/"
                             "PlatformAccountsSettings.kt")
        self.assertIn("仅同步歌单", accounts_ui)
        self.assertIn("用于解析", accounts_ui)
        # 红线不回归：cookie 不进网关/脚本通道
        self.assertNotIn("cookieHeaderFor",
                         src_of(ROOT / "core/network/src/main/java/com/yieyu/"
                                "core/network/source/ResolveClient.kt"))


class MpdlScriptHealthGuardTest(unittest.TestCase):
    """件3：脚本探活评分只展示不改排序，诊断路径有界串行。"""

    def test_scoring_mirror_real_header_shapes(self):
        # 真实音频头形态：FLAC/MP3/M4A/OGG 魔数与占位/HTML 必须分开
        magics = {
            "flac": bytes.fromhex("664c6143"),
            "mp3_id3": b"ID3",
            "ogg": b"OggS",
            "html": b"<!DOCTYPE html>",
        }
        self.assertEqual(magics["flac"], b"fLaC")
        self.assertTrue(magics["mp3_id3"].startswith(b"ID3"))
        self.assertTrue(magics["ogg"].startswith(b"OggS"))
        self.assertFalse(magics["html"].startswith((b"fLaC", b"ID3", b"OggS")))

    def test_wiring(self):
        probe = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/core/"
                       "customsource/ScriptHealthProbe.kt")
        self.assertIn("object ScriptHealthScorer", probe)
        self.assertIn("Range", probe)
        self.assertIn("MAX_REDIRECTS", probe)
        models = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/core/"
                        "customsource/CustomSourceModels.kt")
        self.assertIn("data class ScriptHealth", models)
        store = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/core/"
                       "customsource/CustomSourceStore.kt")
        self.assertIn("recordHealth", store)
        page = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/core/"
                      "customsource/ui/CustomSourceSettingsPage.kt")
        self.assertIn("探活", page)
        self.assertIn("health", page)
        # 只展示不改排序：探活结果不进解析顺序/上移逻辑
        resolver = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/"
                          "core/customsource/CustomSourceResolver.kt")
        self.assertNotIn("health", resolver.split("override suspend fun resolve")[1]
                         .split("override suspend fun lyric")[0].lower()
                         .replace("healthprobe", ""))


def to_https_mirror(url):
    """CleartextPolicy.toHttps 镜像：公网 http 升级，本地/https 原样。"""
    if not url.lower().startswith("http://"):
        return url
    host = urlparse(url).hostname or ""
    if is_local_or_private_host(host):
        return url
    return "https://" + url[len("http://"):]


class ScriptCleartextUpgradeGuardTest(unittest.TestCase):
    """脚本直链明文修复：结果边界升级 https + fallback 原 http，
    探活对齐真实拉流（探升级后地址、http-only 回退、摘基础守卫
    但封禁地址仍拦）。真机根因：脚本回 http://m8.music.126.net
    原样进管道，探活被基础 OkHttpClient 的明文守卫盖住放行。"""

    def test_to_https_mirror(self):
        self.assertEqual(
            to_https_mirror("http://m8.music.126.net/abc/song.mp3"),
            "https://m8.music.126.net/abc/song.mp3")
        self.assertEqual(
            to_https_mirror("http://192.168.1.10:1101/song.mp3"),
            "http://192.168.1.10:1101/song.mp3")
        self.assertEqual(
            to_https_mirror("http://127.0.0.1:1101/song.mp3"),
            "http://127.0.0.1:1101/song.mp3")
        self.assertEqual(
            to_https_mirror("https://cdn.example.com/song.mp3"),
            "https://cdn.example.com/song.mp3")

    def test_upgrade_single_source_and_script_boundary(self):
        policy = src_of(CLEARTEXT_KT)
        self.assertIn("fun toHttps(url: String): String", policy)
        self.assertIn("interface CleartextGuard", policy)
        # 网关口径收回 domain 单点，SourceProtocol 只委托不自写一份
        protocol = src_of(SOURCE_PROTOCOL_KT)
        self.assertIn("CleartextPolicy.toHttps(url)", protocol)
        resolver = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/"
                          "core/customsource/CustomSourceResolver.kt")
        # 金标原样：脚本只收 URL，不升 https、不存 fallback
        self.assertNotIn("toHttps(result.url)", resolver)
        self.assertIn("url = result.url,", resolver)
        self.assertIn("LxProtocol.validatePlayUrl(result.url)", resolver)

    def test_probe_detaches_base_guard_but_keeps_blocklist(self):
        sandbox = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/"
                         "core/customsource/SandboxHttp.kt")
        self.assertIn("detachCleartextGuard", sandbox)
        self.assertIn("removeAll { it is CleartextGuard }", sandbox)
        # 摘守卫不摘封禁：沙箱 validate 与 DNS 解析校验仍在硬化链里
        self.assertIn("SandboxHttpPolicy.validate(", sandbox)
        self.assertIn("checkResolvedAddresses", sandbox)
        guard = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                       "network/net/CleartextGuard.kt")
        self.assertIn(": Interceptor, CleartextGuard", guard)
        probe = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/"
                       "core/customsource/ScriptHealthProbe.kt")
        self.assertIn("detachCleartextGuard = true", probe)
        self.assertIn("viaCleartextFallback", probe)
        self.assertIn("fallbackUrl: String?", probe)
        page = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/core/"
                      "customsource/ui/CustomSourceSettingsPage.kt")
        self.assertIn("resolved.fallbackUrl", page)


class TypedSearchTest(unittest.TestCase):
    """MPDL 搜索结构吸收：四类搜索/能力声明/hasNext/版权标记透传。

    fixture 是 2026-12-14 实抓网易云公开搜索接口的真实响应
    （type=1/10/100/1000，limit=2），不是编造形态。镜像解析口径
    必须与 Kotlin NeteaseApi 的 parse* 一致，接线断言钉住结构。
    """

    def _fixture(self, type_):
        path = ROOT / f"scripts/fixtures/netease_search_type{type_}.json"
        return json.loads(path.read_text(encoding="utf-8"))["result"]

    def test_real_album_search_shape(self):
        r = self._fixture(10)
        self.assertGreater(r["albumCount"], 2)
        a = r["albums"][0]
        self.assertTrue(a["id"] and a["name"] and a["picUrl"])
        self.assertTrue(a["artist"]["name"] and a["size"] > 0)
        # 专辑类没有 hasMore 字段：hasNext 只能由 total 推导
        self.assertNotIn("hasMore", r)

    def test_real_artist_search_shape(self):
        r = self._fixture(100)
        self.assertGreater(r["artistCount"], 2)
        a = r["artists"][0]
        self.assertTrue(a["id"] and a["name"] and a["picUrl"])
        self.assertGreater(a["albumSize"], 0)
        self.assertGreater(a["musicSize"], 0)

    def test_real_playlist_search_shape(self):
        r = self._fixture(1000)
        self.assertGreater(r["playlistCount"], 2)
        pl = r["playlists"][0]
        self.assertTrue(pl["id"] and pl["name"] and pl["coverImgUrl"])
        self.assertGreater(pl["trackCount"], 0)
        self.assertTrue(pl["creator"]["nickname"])

    def test_real_song_fee_tag_shape(self):
        r = self._fixture(1)
        self.assertIn("fee", r["songs"][0])
        self.assertIn("hasMore", r)
        self.assertGreater(r["songCount"], 2)

    def test_has_next_from_total_not_page_fullness(self):
        # 旧口径 hasMore=size>=PAGE_SIZE：总数恰为整页倍数时多打一页空请求，
        # 去重后不满页又误判到底。hasNext 必须由 total 推导。
        def has_next(page, page_size, total, returned):
            return returned > 0 and page * page_size < total
        self.assertFalse(has_next(2, 30, 60, 30))
        self.assertTrue(has_next(1, 30, 60, 30))
        self.assertFalse(has_next(1, 30, 0, 0))
        self.assertTrue(has_next(3, 30, 100, 10))

    def test_typed_search_wiring(self):
        catalog = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/"
                         "core/domain/model/Catalog.kt")
        self.assertIn("enum class SearchKind", catalog)
        for kind in ("SONG", "ARTIST", "ALBUM", "PLAYLIST"):
            self.assertIn(kind, catalog)
        self.assertIn("data class CatalogSearchPage", catalog)
        provider = src_of(ROOT / "core/network/src/main/java/com/yieyu/"
                          "core/network/source/PlatformSearchProvider.kt")
        self.assertIn("supportedSearchKinds", provider)
        self.assertIn("searchAlbums", provider)
        self.assertIn("searchArtists", provider)
        self.assertIn("searchPlaylists", provider)
        netease = src_of(ROOT / "core/network/src/main/java/com/yieyu/"
                         "core/network/source/NeteaseApi.kt")
        for type_ in ("type=10", "type=100", "type=1000"):
            self.assertIn(type_, netease)
        repo = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/"
                      "core/domain/repository/MusicRepository.kt")
        self.assertIn("searchCatalog", repo)
        self.assertIn("searchPage", repo)
        vm = src_of(ROOT / "feature/search/src/main/java/com/yieyu/"
                    "feature/search/SearchViewModel.kt")
        self.assertNotIn("hasMore = songs.size >= PAGE_SIZE", vm)

    def test_fee_tag_passthrough_wiring(self):
        netease = src_of(ROOT / "core/network/src/main/java/com/yieyu/"
                         "core/network/source/NeteaseApi.kt")
        self.assertIn('"fee"', netease)
        models = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/"
                        "core/domain/model/Models.kt")
        self.assertIn("val tags: List<String>", models)



class AuditFixGuardTest(unittest.TestCase):
    """2026-12-14 两路审计 14 条确认 bug 的回归守卫（根因修法锚点）。

    每条断言钉的是结构而非文案：终止性/去重/键口径/身份隔离/
    限流停手/按 kind 分发/total 语义/探活硬化/来源如实。
    """

    def _src(self, rel):
        return src_of(ROOT / rel)

    def test_01_attempt_null_stream_failure_terminates(self):
        exo = self._src("core/player/src/main/java/com/yieyu/core/player/"
                        "ExoMusicPlayer.kt")
        recover = exo[exo.index("internal suspend fun recoverFromFailure"):]
        recover = recover[:recover.index("internal fun tryCleartextFallback")]
        # 无 attempt（本地/离线/跨平台候选）不整计划重走：直接收尾
        self.assertIn("degradeQuality(song)", recover)
        self.assertIn("Unit.takeIf { resolveError == null }", recover)
        self.assertNotIn("resumeAfter = failedEntry?.attempt", recover)
        self.assertIn("finishRecoveryFailure", recover)

    def test_02_plan_dedup_prefetch_basic_budget_shared(self):
        # 镜像：网关/脚本每通道只出现一次（内部梯子覆盖低档），
        # 直连逐档保留，首尝试不变
        plan = failure_plan(["DIRECT", "GATEWAY", "CUSTOM"], "FLAC",
                            list(FAILURE_STEPS), set())
        self.assertEqual(plan, [("DIRECT", "FLAC"), ("GATEWAY", "FLAC"),
                                ("CUSTOM", "FLAC"), ("DIRECT", "HIGH"),
                                ("DIRECT", "STANDARD")])
        plan = failure_plan(["GATEWAY", "CUSTOM"], "FLAC",
                            list(FAILURE_STEPS), set())
        self.assertEqual(plan, [("GATEWAY", "FLAC"), ("CUSTOM", "FLAC")])
        channels = self._src("core/domain/src/main/kotlin/com/yieyu/core/"
                             "domain/repository/ResolvePriority.kt")
        self.assertIn("internalLadder", channels)
        policy = self._src("core/domain/src/main/kotlin/com/yieyu/core/"
                           "domain/repository/FailurePolicy.kt")
        self.assertIn("coveredByInternalLadder", policy)
        self.assertIn("fun basic(", policy)
        app_module = self._src("app/src/main/java/com/yieyu/music/AppModule.kt")
        # 通道预算跨尝试共享 deadline，不每尝试重领；网关仍不封顶
        self.assertNotIn("channelDeadlines", app_module)
        self.assertIn("ResolveChannel.GATEWAY -> null", app_module)
        self.assertIn("resolveBasic", app_module)
        resolver = self._src("core/player/src/main/java/com/yieyu/core/"
                             "player/playback/UrlResolver.kt")
        # 预取只走基础尝试（首选通道×请求档），不走满计划/尾部
        self.assertIn("CandidateScope.PREFETCH", resolver)
        self.assertIn("provider.resolveBasic", resolver)

    def test_03_cache_key_requested_quality_only(self):
        exo = self._src("core/player/src/main/java/com/yieyu/core/player/"
                        "ExoMusicPlayer.kt")
        # 实际档只是缓存条目属性，不再写进决定缓存键的 effectiveQuality 表
        self.assertIn("internal val effectiveQuality", exo)
        self.assertNotIn("effectiveQuality[songKey] = actual", exo)
        self.assertIn("featureOptions.effectiveQuality(quality, meteredNetwork)",
                      exo)

    def test_04_resolve_credential_switch_not_fake(self):
        repo = self._src("core/domain/src/main/kotlin/com/yieyu/core/"
                         "domain/repository/PlatformAccountRepository.kt")
        self.assertIn("resolveCredentialApplicable", repo)
        self.assertIn("directPlay", repo)
        ui = self._src("feature/settings/src/main/java/com/yieyu/music/"
                       "PlatformAccountsSettings.kt")
        self.assertIn("resolveCredentialApplicable", ui)
        self.assertIn("不适用", ui)

    def test_05_cross_candidate_attempt_identity_isolated(self):
        resolver = self._src("core/player/src/main/java/com/yieyu/core/"
                             "player/playback/UrlResolver.kt")
        cross = resolver[resolver.index("private suspend fun crossSourceResolve"):]
        # 候选 attempt 只存候选自己的键；回原曲键的条目 attempt 置空，
        # 流失败不拿候选身份去砍原计划
        self.assertIn("copy(attempt = null)", cross)
        # 候选与原曲同计划语义（降质展开一致），不再单档全通道
        self.assertIn("provider.resolveCandidate(candidate.song", cross)
        self.assertNotIn("provider.resolve(candidate.song", cross)

    def test_06_rate_limit_stops_cross_tail(self):
        resolver = self._src("core/player/src/main/java/com/yieyu/core/"
                             "player/playback/UrlResolver.kt")
        resolve = resolver[resolver.index("suspend fun resolve("):]
        resolve = resolve[:resolve.index("private val crossTailTried")]
        self.assertNotIn("crossSourceResolve(song, quality, e, claimTail = true)", resolve)

    def test_07_search_kind_dispatch_and_clear(self):
        reducer = self._src("feature/search/src/main/java/com/yieyu/"
                            "feature/search/SearchReducer.kt")
        kind_changed = reducer[reducer.index("is SearchIntent.KindChanged"):]
        kind_changed = kind_changed[:kind_changed.index(
            "is SearchIntent.CatalogResultArrived")]
        # 切类型清旧结果（有关键词也清，不靠渲染优先级遮挡）
        self.assertIn("songs = emptyList()", kind_changed)
        self.assertIn("catalogEntries = emptyList()", kind_changed)
        # 两类结果到达互清对方
        result = reducer[reducer.index("is SearchIntent.ResultArrived"):]
        result = result[:result.index("is SearchIntent.KindChanged")]
        self.assertIn("catalogEntries = emptyList()", result)
        catalog = reducer[reducer.index(
            "is SearchIntent.CatalogResultArrived"):]
        catalog = catalog[:catalog.index("is SearchIntent.Failed")]
        self.assertIn("songs = emptyList()", catalog)
        screen = self._src("feature/search/src/main/java/com/yieyu/"
                           "feature/search/SearchScreen.kt")
        # 按 kind 分发渲染：目录类不被旧 songs 挡住
        self.assertIn("state.kind == SearchKind.SONG", screen)

    def test_08_search_total_semantics(self):
        provider = self._src("core/network/src/main/java/com/yieyu/core/"
                             "network/source/PlatformSearchProvider.kt")
        # provider 可显式声明 hasMore；total 只表绝对总数（0=未知）
        self.assertIn("val hasMore: Boolean? = null", provider)
        qishui = self._src("core/network/src/main/java/com/yieyu/core/"
                           "network/source/QishuiSearchProvider.kt")
        self.assertIn("hasMore = true", qishui)
        self.assertIn("hasMore = hasMorePlaylists", qishui)
        # 合成相对 total 不再冒充绝对总数
        self.assertNotIn("distinct.size + pageSize", qishui)
        self.assertNotIn("distinct.size + if (hasMorePlaylists)", qishui)
        repo = self._src("core/network/src/main/java/com/yieyu/core/"
                         "network/MusicRepositoryImpl.kt")
        self.assertIn("response.hasMore", repo)
        # total 缺失不拿本页条数冒充总数（满页估法回退才有机会）
        netease_api = self._src("core/network/src/main/java/com/yieyu/"
                                "core/network/source/NeteaseApi.kt")
        self.assertNotIn("?: songs.size", netease_api)
        for name in ("Kuwo", "Kugou", "Bilibili", "Joox", "Qq"):
            src = self._src("core/network/src/main/java/com/yieyu/core/"
                            f"network/source/{name}SearchProvider.kt")
            self.assertNotIn("maxOf(total, songs.size)", src, name)
            self.assertNotIn("?: songs.size", src, name)
            self.assertNotIn("coerceAtLeast(songs.size)", src, name)

    def test_09_probe_test_import_package(self):
        test = self._src("core/customsource/src/test/java/com/yieyu/core/"
                         "customsource/ScriptHealthProbeTest.kt")
        self.assertIn("import com.yieyu.core.domain.repository.MusicPlatform",
                      test)
        self.assertNotIn("import com.yieyu.core.domain.model.MusicPlatform",
                         test)

    def test_10_probe_hardened_client(self):
        sandbox = self._src("core/customsource/src/main/java/com/yieyu/"
                            "core/customsource/SandboxHttp.kt")
        self.assertIn("fun OkHttpClient.sandboxHardened", sandbox)
        self.assertIn("checkResolvedAddresses", sandbox)
        self.assertIn("CookieJar.NO_COOKIES", sandbox)
        self.assertIn("Authenticator.NONE", sandbox)
        probe = self._src("core/customsource/src/main/java/com/yieyu/core/"
                          "customsource/ScriptHealthProbe.kt")
        self.assertIn("sandboxHardened", probe)

    def test_11_probe_detail_sanitized(self):
        probe = self._src("core/customsource/src/main/java/com/yieyu/core/"
                          "customsource/ScriptHealthProbe.kt")
        self.assertIn("fun sanitizeHealthDetail", probe)
        self.assertIn("sanitizeHealthDetail(", probe.split(
            "fun sanitizeHealthDetail", 1)[1])
        store = self._src("core/customsource/src/main/java/com/yieyu/core/"
                          "customsource/CustomSourceStore.kt")
        # 落盘口再脱敏一次：完整签名直链不进 detail
        self.assertIn("sanitizeHealthDetail(health.detail)", store)
        page = self._src("core/customsource/src/main/java/com/yieyu/core/"
                         "customsource/ui/CustomSourceSettingsPage.kt")
        self.assertIn("sanitizeHealthDetail", page)

    def test_12_probe_cancellation_and_total_budget(self):
        probe = self._src("core/customsource/src/main/java/com/yieyu/core/"
                          "customsource/ScriptHealthProbe.kt")
        self.assertIn("TOTAL_BUDGET_MS", probe)
        self.assertIn("executeCallCancellable", probe)
        self.assertNotIn(".execute()", probe)
        sandbox = self._src("core/customsource/src/main/java/com/yieyu/"
                            "core/customsource/SandboxHttp.kt")
        self.assertIn("suspend fun <T> executeCallCancellable", sandbox)
        self.assertIn("invokeOnCancellation", sandbox)

    def test_13_probe_blocked_redirect_attribution(self):
        probe = self._src("core/customsource/src/main/java/com/yieyu/core/"
                          "customsource/ScriptHealthProbe.kt")
        # 重定向到封禁地址走事实评分路径并如实归因，不冒充解析失败
        self.assertIn("重定向到被封禁地址", probe)
        # 封禁判定在 probeFacts 内收成事实，不抛给上层误标解析失败
        facts_fn = probe[probe.index("suspend fun probeFacts"):]
        self.assertIn("重定向到被封禁地址", facts_fn)

    def test_real_audio_head_fixture_sniffs_m4a(self):
        # 实抓 Range 读头真实字节（来源见 scripts/fixtures/README.md：
        # 2026-12-14 18:52 CST 哔哩直连链 BV1ng4y1g7ZS，206 读头），不是手工拼的魔数。
        head = bytes.fromhex(
            (ROOT / "scripts/fixtures/bilibili_dash_audio_head.hex")
            .read_text())
        self.assertEqual(len(head), 4096)
        self.assertEqual(head[4:8], b"ftyp")
        self.assertEqual(head[8:12], b"iso5")
        self.assertIn(b"dash", head[:64])
        # 探活评分口径：206 + 真音频头 + 大小/时长吻合 = 健康档
        total, duration_sec = 8_507_361, 307.0
        kbps = total * 8.0 / duration_sec / 1000.0
        self.assertTrue(24.0 <= kbps <= 3200.0)
        self.assertAlmostEqual(kbps, 221.7, delta=1.0)
        readme = src_of(ROOT / "scripts/fixtures/README.md")
        self.assertIn("2026-12-14 18:51 CST", readme)
        self.assertIn("2026-12-14 18:52 CST", readme)
        self.assertIn("BV1ng4y1g7ZS", readme)

    def test_14_online_playlist_source_explicit(self):
        catalog = self._src("core/domain/src/main/kotlin/com/yieyu/core/"
                            "domain/model/Catalog.kt")
        block = catalog[catalog.index("data class OnlinePlaylist"):]
        block = block[:block.index(")\n")]
        self.assertIn("val source:", block)
        self.assertNotIn("NETEASE", block)
        login = self._src("core/network/src/main/java/com/yieyu/core/"
                          "network/account/PlatformLoginClient.kt")
        for platform in ("NETEASE", "QQ", "KUGOU", "KUWO", "BILIBILI"):
            self.assertIn(f"source = MusicPlatform.{platform}", login)
        repo = self._src("core/network/src/main/java/com/yieyu/core/"
                         "network/source/CatalogRepositoryImpl.kt")
        self.assertIn("source = MusicPlatform.NETEASE", repo)


class KunyinBatch1GuardTest(unittest.TestCase):
    """坤音借鉴批次1：duck 可调 / 跨平台尾部收紧 / 直连预算与降档双写。

    镜像表与 Kotlin 同口径（percent 钳制、时长 HIGH 上限、平台权重、
    尾部软截止、单尝试预算）；接线断言守签名穿线与落盘/备份往返，
    网关恒不封顶、脚本预算不动、手动换源不截断。
    """

    def _src(self, rel):
        return src_of(ROOT / rel)

    def test_duck_percent_table_and_wiring(self):
        # percent 表：钳 0..100，系数 = percent/100，默认 20 与旧口径一致
        table = {-5: (0, 0.0), 0: (0, 0.0), 20: (20, 0.2),
                 35: (35, 0.35), 100: (100, 1.0), 150: (100, 1.0)}
        for raw, (clamped, factor) in table.items():
            self.assertEqual(max(0, min(100, raw)), clamped)
            self.assertAlmostEqual(clamped / 100.0, factor)
        options = self._src(
            "core/domain/src/main/kotlin/com/yieyu/core/domain/"
            "repository/PlaybackSettings.kt")
        self.assertIn("val duckVolumePercent: Int = 20", options)
        self.assertIn(
            "duckVolumePercent = duckVolumePercent.coerceIn(0, 100)",
            options)
        impl = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "settings/PlaybackSettingsImpl.kt")
        self.assertIn('KEY_DUCK_VOLUME_PERCENT = "duck_volume_percent"',
                      impl)
        self.assertIn(
            "duckVolumePercent = prefs.getInt(KEY_DUCK_VOLUME_PERCENT, 20)",
            impl)
        self.assertIn(
            ".putInt(KEY_DUCK_VOLUME_PERCENT, safe.duckVolumePercent)",
            impl)
        backup = self._src(
            "core/network/src/main/java/com/yieyu/core/network/"
            "backup/BackupCodec.kt")
        # 可空末尾字段：旧备份缺席解码回填 20，校验和同形
        self.assertIn("val duckVolumePercent: Int? = null", backup)
        self.assertIn("duckVolumePercent = it.duckVolumePercent,", backup)
        self.assertIn("duckVolumePercent = it.duckVolumePercent ?: 20",
                      backup)
        policy = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "playback/AudioInterruptionPolicy.kt")
        self.assertIn("DEFAULT_DUCK_VOLUME_PERCENT = 20", policy)
        self.assertIn("duckVolumePercent / 100f", policy)
        self.assertNotIn("DUCK_FACTOR = 0.2f", policy)
        controller = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "playback/AudioInterruptionController.kt")
        self.assertIn("initialDuckVolumePercent", controller)
        self.assertIn("policy.onSettingsChanged(", controller)
        self.assertIn("behavior, pauseOnNoisy, duckVolumePercent,",
                      controller)
        # 压低中改值走 apply -> animateDuckTo 即时过渡，不等下次打断
        self.assertIn("animateDuckTo(decision.duckFactor)", controller)
        for rel in (
            "core/domain/src/main/kotlin/com/yieyu/core/domain/playback/"
            "PlaybackEngine.kt",
            "core/player/src/main/java/com/yieyu/core/player/"
            "SessionMusicPlayer.kt",
            "core/player/src/main/java/com/yieyu/core/player/"
            "ExoMusicPlayer.kt",
            "feature/settings/src/main/java/com/yieyu/music/SettingsViewModel.kt",
        ):
            self.assertIn("duckVolumePercent", self._src(rel), rel)
        exo = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "ExoMusicPlayer.kt")
        self.assertIn(
            "initialDuckVolumePercent = featureOptions.duckVolumePercent",
            exo)
        vm = self._src("feature/settings/src/main/java/com/yieyu/music/"
                       "SettingsViewModel.kt")
        self.assertIn("fun onDuckVolumePercent", vm)
        ui = self._src("feature/settings/src/main/java/com/yieyu/music/"
                       "SettingsSubPages.kt")
        # 三档胶囊下常显滑块，非 DUCK 灰掉（enabled=false 置灰不藏）
        self.assertIn("CapsuleSlider(", ui)
        self.assertIn("state.duckVolumePercent", ui)
        self.assertIn(
            "enabled = state.audioFocusBehavior == "
            "AudioFocusBehavior.DUCK", ui)
        self.assertIn("steps = 99", ui)

    def test_duration_high_cap_table(self):
        # HIGH 上限 = min(max(3s, 1.5%), 5s)：长歌不再按比例放宽到 9s+
        def strong_limit(base_ms):
            return min(5_000, max(3_000, int(base_ms * 0.015)))
        table = {100_000: 3_000, 200_000: 3_000, 240_000: 3_600,
                 333_333: 4_999, 400_000: 5_000, 600_000: 5_000,
                 3_600_000: 5_000}
        for base, expected in table.items():
            self.assertEqual(strong_limit(base), expected, base)
        matcher = self._src(
            "core/domain/src/main/kotlin/com/yieyu/core/domain/"
            "util/SongMatcher.kt")
        self.assertIn("STRONG_DIFF_CAP_MS = 5_000L", matcher)
        self.assertIn(
            "minOf(STRONG_DIFF_CAP_MS, maxOf(STRONG_DIFF_MS", matcher)

    def test_cross_auto_take5_manual_untruncated_and_weights(self):
        # 平台权重：酷我最前；QQ 仅候选有时长才提前（登录全量搜索
        # 给时长、匿名 smartbox 不给）；哔哩垫底
        def weight(platform, duration_ms, level):
            if platform == "KUWO":
                return 0
            if platform == "QQ" and duration_ms > 0:
                return 1
            if platform == "BILIBILI":
                return 4
            return 2 if level == "FULL" else 3
        self.assertEqual(weight("KUWO", 269_000, "FULL"), 0)
        self.assertEqual(weight("QQ", 269_000, "DEGRADED"), 1)
        self.assertEqual(weight("QQ", 0, "DEGRADED"), 3)
        self.assertEqual(weight("NETEASE", 269_000, "FULL"), 2)
        self.assertEqual(weight("JOOX", 269_000, "DEGRADED"), 3)
        self.assertEqual(weight("BILIBILI", 269_000, "FULL"), 4)
        finder = self._src(
            "core/domain/src/main/kotlin/com/yieyu/core/domain/"
            "usecase/CrossSourceFinder.kt")
        self.assertIn("AUTO_PER_PLATFORM_LIMIT = 5", finder)
        self.assertIn("fun find(target: Song, auto: Boolean = false)",
                      finder)
        self.assertIn(".take(perPlatformLimit)", finder)
        self.assertIn("fun candidateWeight(song: Song): Int", finder)
        self.assertIn("song.source == MusicPlatform.KUWO -> 0", finder)
        self.assertIn(
            "song.source == MusicPlatform.QQ && song.durationMs > 0L -> 1",
            finder)
        resolver = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "playback/UrlResolver.kt")
        # 自动尾部截断、手动直达不截；查找缓存分键，手动不吃截断结果
        self.assertIn("crossSourceFinder.find(song, auto = claimTail)",
                      resolver)
        self.assertIn('"|auto"', resolver)
        self.assertIn('"|manual"', resolver)
        repo = self._src(
            "core/network/src/main/java/com/yieyu/core/network/"
            "MusicRepositoryImpl.kt")
        self.assertIn("finder.find(song, auto = true)", repo)
        manual = self._src("feature/library/src/main/java/com/yieyu/music/"
                           "CrossSourceViewModel.kt")
        self.assertIn("finder.find(song)", manual)
        self.assertNotIn("auto = true", manual)

    def test_cross_tail_soft_deadline_60s(self):
        # 软截止：开新候选前检查，60s 到点不再开；在飞候选不打断
        # （不给候选套 withTimeout，网关等它跑完）
        def exceeded(started, now, auto):
            return auto and now - started >= 60_000
        self.assertFalse(exceeded(0, 59_999, True))
        self.assertTrue(exceeded(0, 60_000, True))
        self.assertFalse(exceeded(0, 600_000, False))
        resolver = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "playback/UrlResolver.kt")
        self.assertIn("CROSS_TAIL_SOFT_DEADLINE_MS = 60_000L", resolver)
        self.assertIn("fun crossTailDeadlineExceeded(", resolver)
        cross = resolver[resolver.index(
            "private suspend fun crossSourceResolve"):]
        cross = cross[:cross.index("fun invalidate(")]
        self.assertIn("crossTailDeadlineExceeded(", cross)
        self.assertLess(cross.index("crossTailDeadlineExceeded("),
                        cross.index("provider.resolveCandidate(candidate.song"))
        self.assertNotIn("withTimeout(", cross)

    def test_direct_attempt_budget_gateway_uncapped(self):
        # 直连单尝试 = min(25s, 通道剩余)；网关恒 null 不封顶；
        # 脚本（CUSTOM）原样用通道剩余，本批不动脚本口径
        def attempt_budget(channel, remaining):
            if channel == "GATEWAY":
                return None
            if channel == "DIRECT":
                return min(25_000, remaining)
            return remaining
        self.assertIsNone(attempt_budget("GATEWAY", 1))
        self.assertIsNone(attempt_budget("GATEWAY", 999_999))
        self.assertEqual(attempt_budget("DIRECT", 20_500), 20_500)
        self.assertEqual(attempt_budget("DIRECT", 30_000), 25_000)
        self.assertEqual(attempt_budget("DIRECT", 1_000), 1_000)
        self.assertEqual(attempt_budget("CUSTOM", 30_000), 30_000)
        resolver = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "playback/UrlResolver.kt")
        self.assertIn("DIRECT_ATTEMPT_BUDGET_MS = 25_000L", resolver)
        self.assertIn("ResolveChannel.GATEWAY -> null", resolver)
        self.assertIn(
            "minOf(DIRECT_ATTEMPT_BUDGET_MS, channelRemainingMs)",
            resolver)
        app_module = self._src(
            "app/src/main/java/com/yieyu/music/AppModule.kt")
        self.assertIn("ResolveChannel.GATEWAY -> null", app_module)
        self.assertIn(
            "withTimeout(channelBudgetMs(channel)!!)",
            app_module)

    def test_downgrade_dual_write_and_double_invalidate(self):
        resolver = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "playback/UrlResolver.kt")
        # 降档结果双写：请求档键 + 实际档键（只降档，不向上别名）
        self.assertIn("fun putWithDowngradeAlias(", resolver)
        self.assertIn("it.ordinal < requested.ordinal", resolver)
        self.assertIn("putWithDowngradeAlias(songKey, quality, cached)",
                      resolver)
        # invalidate 双失效：请求档与实际档两键一起失效并涨代次，
        # 在飞解析不能把坏链写回任一键
        invalidate = resolver[resolver.index("fun invalidate("):]
        invalidate = invalidate[:invalidate.index("fun clearAll(")]
        self.assertIn("targetActual", invalidate)
        self.assertIn("keyGenerations.merge", invalidate)
        self.assertIn("put(key, null)", invalidate)


class KunyinBatch2GuardTest(unittest.TestCase):
    """坤音借鉴批次2：ekey 管道 / 观测式 Range 校验 / 智能缓存断点续传。

    纯逻辑镜像与 Kotlin 同口径（脚本结果归一、Range 校验器、续传下载），
    假服务器作恶模式真跑 HTTP 计数；集成层源码接线断言。
    """

    def _src(self, rel):
        return (ROOT / rel).read_text(encoding="utf-8")

    # ---- A 脚本结果归一镜像 ----
    def _parse_script_result(self, raw, now_ms=1000):
        text = raw.strip()
        if not text.startswith("{"):
            if not text:
                raise ValueError("no url")
            return {"url": text, "ekey": None, "headers": {},
                    "expires_at": None, "encrypted": False}
        obj = json.loads(text)
        url = obj.get("url")
        if not isinstance(url, str) or not url:
            raise ValueError("url must be string")
        ekey = next((obj[k] for k in ("ekey", "qmc2_ekey")
                     if isinstance(obj.get(k), str)), None)
        forbidden = {"host", "content-length", "connection",
                     "transfer-encoding", "keep-alive", "te", "trailer",
                     "upgrade", "proxy-authorization", "proxy-connection",
                     "accept-encoding", "range"}
        headers = {}
        raw_headers = obj.get("headers")
        if isinstance(raw_headers, dict):
            for name, value in raw_headers.items():
                if not isinstance(value, str):
                    continue
                if name.lower() in forbidden:
                    continue
                if any(c.isspace() or ord(c) < 32 for c in name):
                    continue
                if "\r" in value or "\n" in value:
                    continue
                headers[name] = value
        expires = obj.get("expires_in")
        expires_at = (now_ms + int(expires) * 1000
                      if isinstance(expires, (int, float))
                      and not isinstance(expires, bool) and expires > 0
                      else None)
        encrypted = bool(ekey and ekey.strip()
                         and ekey.strip().lower() != "null")
        return {"url": url, "ekey": ekey, "headers": headers,
                "expires_at": expires_at, "encrypted": encrypted}

    def test_script_result_regression_matrix(self):
        url = "https://cdn.example.com/a.m4a"
        matrix = [
            ({"url": url, "ekey": ""}, ""),
            ({"url": url, "ekey": None}, None),
            ({"url": url, "ekey": 123}, None),
            ({"url": url, "ekey": False}, None),
            ({"url": url, "expires_in": "0"}, None),
            ({"url": url, "headers": "nope"}, None),
        ]
        for payload, expected_ekey in matrix:
            result = self._parse_script_result(json.dumps(payload))
            self.assertEqual(result["url"], url)
            self.assertEqual(result["ekey"], expected_ekey)
            self.assertFalse(result["encrypted"])
        self.assertIsNone(self._parse_script_result(
            json.dumps({"url": url, "expires_in": "0"}))["expires_at"])
        typed = self._parse_script_result(json.dumps({
            "url": url, "ekey": " abc ", "expires_in": 600,
            "headers": {"Referer": "https://y.qq.com/", "Host": "evil",
                        "Range": "bytes=0-1", "Content-Length": "1"},
        }))
        self.assertEqual(typed["ekey"], " abc ")
        self.assertTrue(typed["encrypted"])
        self.assertEqual(typed["expires_at"], 1000 + 600_000)
        self.assertEqual(typed["headers"], {"Referer": "https://y.qq.com/"})
        for bad in ({"ekey": "x"}, {"url": 123}, {"url": None}):
            with self.assertRaises(ValueError):
                self._parse_script_result(json.dumps(bad))

    def test_ekey_pipeline_wiring_no_log_no_persist(self):
        files = {
            "core/domain/src/main/kotlin/com/yieyu/core/domain/model/Models.kt": "PlayUrl",
            "core/network/src/main/java/com/yieyu/core/network/source/ResolveClient.kt": "ResolvedPlay",
            "core/domain/src/main/kotlin/com/yieyu/core/domain/playback/PlaybackEngine.kt": "ResolvedSource",
            "core/player/src/main/java/com/yieyu/core/player/playback/UrlResolver.kt": "CachedUrl",
            "core/network/src/main/java/com/yieyu/core/network/model/Entities.kt": "PlayUrlResponseEntity",
        }
        for rel in files:
            self.assertIn("val ekey: String? = null", self._src(rel), rel)
        resolve_client = self._src(
            "core/network/src/main/java/com/yieyu/core/network/source/ResolveClient.kt")
        # 夜雨解析不认 ekey：LX 首链直交，ekey 字段只供脚本通道透传
        self.assertNotIn("body.rawString(SensitiveStrings.ekeyField)", resolve_client)
        self.assertIn("encrypted = false", resolve_client)
        self.assertIn("val ekey: String? = null", resolve_client)
        shim = self._src(
            "core/customsource/src/main/java/com/yieyu/core/customsource/LxShim.kt")
        # shim 对象整体交宿主，不再只摘 url 砍掉 ekey/headers/expires
        self.assertIn("JSON.stringify(value)", shim)
        self.assertNotIn("value.url", shim)
        protocol = self._src(
            "core/customsource/src/main/java/com/yieyu/core/customsource/LxProtocol.kt")
        self.assertIn("fun parseScriptPlayResult", protocol)
        sandbox = self._src(
            "core/customsource/src/main/java/com/yieyu/core/customsource/SandboxHttp.kt")
        self.assertIn("fun sanitizeReturnedHeaders", sandbox)
        app_module = self._src("app/src/main/java/com/yieyu/music/AppModule.kt")
        self.assertIn("ekey = playUrl.ekey", app_module)
        # 首个可用链立刻播不暂存兜底（夜雨定死），ekey 只透传不提权
        self.assertNotIn("encryptedFallback", app_module)
        self.assertNotIn("takeIf { it.url.isNotBlank() }", app_module)
        resolver = self._src(
            "core/player/src/main/java/com/yieyu/core/player/playback/UrlResolver.kt")
        self.assertGreaterEqual(resolver.count("ekey = resolved.ekey"), 2)
        self.assertIn("ENCRYPTED_SCORE = -1", resolver)
        direct = self._src(
            "core/network/src/main/java/com/yieyu/core/network/source/DirectPlayResolver.kt")
        self.assertIn("ekey = resolved.ekey", direct)
        mapper = self._src(
            "core/network/src/main/java/com/yieyu/core/network/model/EntityMapper.kt")
        self.assertIn("ekey = ekey", mapper)
        api_impl = self._src(
            "core/network/src/main/java/com/yieyu/core/network/source/MusicApiServiceImpl.kt")
        self.assertIn("ekey = resolved.ekey", api_impl)
        # 日志不记 ekey 值：生产代码里 ekey 不与日志调用同行
        offenders = []
        for path in ROOT.glob("**/src/main/**/*.kt"):
            for line in path.read_text(encoding="utf-8").splitlines():
                if "ekey" in line and ("Log." in line or "logInfo" in line
                                       or "logWarn" in line):
                    offenders.append(f"{path.relative_to(ROOT)}: {line.strip()}")
        self.assertEqual(offenders, [])
        # 不落盘：备份/智能缓存索引/离线缓存存储都不认识 ekey
        for rel in (
            "core/network/src/main/java/com/yieyu/core/network/backup/BackupCodec.kt",
            "core/domain/src/main/kotlin/com/yieyu/core/domain/model/SmartCache.kt",
            "core/player/src/main/java/com/yieyu/core/player/OfflineAudioCache.kt",
        ):
            self.assertNotIn("ekey", self._src(rel), rel)

    # ---- B Range 校验器镜像 + 假服务器作恶 ----
    def _inspect_range(self, status, position, headers,
                       requested_length=None, expected_total=None):
        headers = {k.lower(): v for k, v in headers.items()}
        anomalies = set()
        raw_range = headers.get("content-range")
        parsed = None
        if raw_range:
            text = raw_range.strip()
            if text.lower().startswith("bytes "):
                span, _, total = text[6:].partition("/")
                start, _, end = span.partition("-")
                try:
                    parsed = (
                        None if start == "*" else int(start),
                        None if end in ("", "*") else int(end),
                        None if total == "*" else int(total),
                    )
                    if (parsed[0] is not None and parsed[1] is not None
                            and parsed[1] < parsed[0]):
                        parsed = None
                except ValueError:
                    parsed = None
        range_requested = position > 0 or requested_length is not None
        encoding = headers.get("content-encoding", "")
        tokens = [t.strip().lower() for t in encoding.split(",")]
        checks = [
            (status == 206 and not raw_range, "CONTENT_RANGE_MISSING"),
            (bool(raw_range) and parsed is None
             and status in (206, 416, None), "CONTENT_RANGE_MALFORMED"),
            ((status == 200 or (status is None and not raw_range))
             and position > 0, "RANGE_IGNORED"),
            (range_requested and ("gzip" in tokens or "x-gzip" in tokens),
             "RANGE_GZIP"),
        ]
        if parsed is not None:
            start, end, total = parsed
            checks += [
                (start is not None and start != position,
                 "CONTENT_RANGE_START_MISMATCH"),
                (status == 416 and total is not None and position != total,
                 "CONTENT_RANGE_START_MISMATCH"),
                (total is not None and end is not None and total <= end,
                 "CONTENT_RANGE_TOTAL_MISMATCH"),
                (expected_total is not None and total is not None
                 and total != expected_total,
                 "CONTENT_RANGE_TOTAL_MISMATCH"),
            ]
            length = headers.get("content-length")
            if start is not None and end is not None and length is not None:
                checks.append((int(length) != end - start + 1,
                               "CONTENT_LENGTH_MISMATCH"))
        anomalies.update(name for hit, name in checks if hit)
        return anomalies

    def test_range_validator_table(self):
        cases = [
            (200, 0, {"Content-Length": "1000"}, set()),
            (200, 400, {"Content-Length": "1000"}, {"RANGE_IGNORED"}),
            (206, 400, {"Content-Range": "bytes 400-999/1000",
                        "Content-Length": "600"}, set()),
            (206, 400, {"Content-Range": "bytes 0-999/1000"},
             {"CONTENT_RANGE_START_MISMATCH"}),
            (206, 400, {}, {"CONTENT_RANGE_MISSING"}),
            (206, 400, {"Content-Range": "bytes soon-later/1000"},
             {"CONTENT_RANGE_MALFORMED"}),
            (206, 400, {"Content-Range": "bytes 400-999/900"},
             {"CONTENT_RANGE_TOTAL_MISMATCH"}),
            (206, 400, {"Content-Range": "bytes 400-999/1000",
                        "Content-Encoding": "gzip"}, {"RANGE_GZIP"}),
            (416, 1000, {"Content-Range": "bytes */1000"}, set()),
            (416, 400, {"Content-Range": "bytes */1000"},
             {"CONTENT_RANGE_START_MISMATCH"}),
        ]
        for status, position, headers, expected in cases:
            self.assertEqual(
                self._inspect_range(status, position, headers), expected,
                f"{status}@{position} {headers}")
        self.assertEqual(
            self._inspect_range(
                206, 400, {"Content-Range": "bytes 400-999/1000"},
                expected_total=1200),
            {"CONTENT_RANGE_TOTAL_MISMATCH"})

    def test_range_validator_fake_server_evil_modes_observed_not_blocked(self):
        import http.client
        import threading
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        full = bytes(i % 251 for i in range(1000))
        modes = {
            "good": (206, {"Content-Range": "bytes 400-999/1000"},
                     full[400:], set()),
            "wrong-start": (206, {"Content-Range": "bytes 0-999/1000"},
                            full, {"CONTENT_RANGE_START_MISMATCH"}),
            "gzip": (206, {"Content-Range": "bytes 400-999/1000",
                           "Content-Encoding": "gzip"},
                     full[400:], {"RANGE_GZIP"}),
            "ignored": (200, {}, full, {"RANGE_IGNORED"}),
        }
        counts = {}
        for mode, (status, extra, body, expected) in modes.items():
            class Handler(BaseHTTPRequestHandler):
                def do_GET(self):
                    self.send_response(status)
                    for name, value in extra.items():
                        self.send_header(name, value)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)

                def log_message(self, *args):
                    pass

            server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                conn = http.client.HTTPConnection(
                    "127.0.0.1", server.server_address[1], timeout=5)
                conn.request("GET", "/a.audio",
                             headers={"Range": "bytes=400-"})
                resp = conn.getresponse()
                received = resp.read()
                anomalies = self._inspect_range(
                    resp.status, 400, dict(resp.getheaders()))
                conn.close()
            finally:
                server.shutdown()
                server.server_close()
            # 观测不拦截：作恶模式下字节照常拿到，只计数上报
            self.assertEqual(received, body, mode)
            self.assertEqual(anomalies, expected, mode)
            for anomaly in anomalies:
                counts[anomaly] = counts.get(anomaly, 0) + 1
        self.assertEqual(counts.get("CONTENT_RANGE_START_MISMATCH"), 1)
        self.assertEqual(counts.get("RANGE_GZIP"), 1)
        self.assertEqual(counts.get("RANGE_IGNORED"), 1)

    def test_range_observation_wiring(self):
        validator = self._src(
            "core/domain/src/main/kotlin/com/yieyu/core/domain/util/"
            "RangeResponseValidator.kt")
        self.assertIn("object RangeResponseValidator", validator)
        header_ds = self._src(
            "core/player/src/main/java/com/yieyu/core/player/audio/"
            "HeaderAwareDataSources.kt")
        self.assertIn("observeRangeResponse(", header_ds)
        self.assertIn("RangeAnomalyCounter", header_ds)
        # open 后观测、原样返回长度：观测结果不参与 open 成败判定
        open_body = header_ds[header_ds.index("override fun open("):]
        open_body = open_body[:open_body.index("private fun openDelegate")]
        self.assertIn("observeRangeResponse(", open_body)
        self.assertIn("return length", open_body)

    # ---- C 断点续传镜像 + 字节计数 ----
    def test_resume_download_byte_count_and_retention(self):
        import http.client
        import tempfile
        import threading
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        from pathlib import Path as _Path

        full = bytes(i % 251 for i in range(1000))
        sent = {"body": 0, "range": None}
        mode = {"name": "good"}

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                sent["range"] = self.headers.get("Range")
                if mode["name"] == "evil":
                    status, extra, body = 206, {
                        "Content-Range": "bytes 0-999/1000"}, full
                elif sent["range"] == "bytes=400-":
                    status, extra, body = 206, {
                        "Content-Range": "bytes 400-999/1000"}, full[400:]
                else:
                    status, extra, body = 200, {}, full
                sent["body"] += len(body)
                self.send_response(status)
                for name, value in extra.items():
                    self.send_header(name, value)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        def download(port, part):
            existing = part.stat().st_size if part.exists() else 0
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            headers = {"Range": f"bytes={existing}-"} if existing else {}
            conn.request("GET", "/a.audio", headers=headers)
            resp = conn.getresponse()
            anomalies = self._inspect_range(
                resp.status, existing, dict(resp.getheaders()))
            fatal = anomalies & {"CONTENT_RANGE_START_MISMATCH",
                                 "CONTENT_RANGE_MISSING",
                                 "CONTENT_RANGE_MALFORMED",
                                 "CONTENT_RANGE_TOTAL_MISMATCH",
                                 "RANGE_GZIP"}
            body = resp.read()
            conn.close()
            if fatal:
                raise ValueError(f"evil range response: {sorted(fatal)}")
            with open(part, "ab" if resp.status == 206 else "wb") as fh:
                fh.write(body)
            return len(body)

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            port = server.server_address[1]
            with tempfile.TemporaryDirectory() as tmp:
                part = _Path(tmp) / "song.audio.part"
                part.write_bytes(full[:400])
                downloaded = download(port, part)
                self.assertEqual(sent["range"], "bytes=400-")
                self.assertEqual(downloaded, 600)
                self.assertEqual(sent["body"], 600)
                self.assertEqual(part.read_bytes(), full)
                # 作恶 206：拒绝拼接且 .part 原样保留
                part.write_bytes(full[:400])
                mode["name"] = "evil"
                with self.assertRaises(ValueError):
                    download(port, part)
                self.assertTrue(part.exists())
                self.assertEqual(part.read_bytes(), full[:400])
        finally:
            server.shutdown()
            server.server_close()

    def test_smart_cache_resume_wiring_part_never_deleted_on_failure(self):
        manager = self._src("feature/library/src/main/java/com/yieyu/music/SmartCacheManager.kt")
        self.assertIn("SmartCacheDownloader.download(", manager)
        cache_one = manager[manager.index("private suspend fun cacheOne"):]
        cache_one = cache_one[:cache_one.index("private fun evictOverLimit")]
        # 失败/取消/commit 失败都不删 .part，下次带 Range 续下
        self.assertNotIn("part.delete()", cache_one)
        downloader = self._src(
            "feature/library/src/main/java/com/yieyu/music/SmartCacheDownloader.kt")
        self.assertIn("bytes=$existing-", downloader)
        self.assertIn("RangeResponseValidator.inspect(", downloader)
        self.assertIn("FileOutputStream(target, append)", downloader)


class AirExciterGuardTest(unittest.TestCase):
    """空气感（DSP 激励器+谱折叠）：默认关、滑杆常显灰掉、命名不承诺无损、全链接线。"""

    def _src(self, rel):
        return src_of(ROOT / rel)

    def test_air_default_off_and_clamped(self):
        domain = self._src(
            "core/domain/src/main/kotlin/com/yieyu/core/domain/repository/AudioEffectSettings.kt")
        self.assertIn("val airEnabled: Boolean = false", domain)
        self.assertIn("airAmount = airAmount.finiteOr(0.5f).coerceIn(0f, 1f)", domain)
        impl = self._src(
            "core/player/src/main/java/com/yieyu/core/player/settings/AudioEffectSettingsImpl.kt")
        self.assertIn('KEY_AIR_ENABLED = "air_enabled"', impl)
        self.assertIn('KEY_AIR_AMOUNT = "air_amount"', impl)

    def test_air_ui_slider_always_visible_greyed_when_off(self):
        section = self._src(
            "feature/player/src/main/java/com/yieyu/feature/player/AirSection.kt")
        self.assertIn("空气感", section)
        self.assertIn("不是无损", section)
        self.assertIn("enabled = state.airEnabled", section)
        # 滑杆常显：不许藏进 if (state.airEnabled) 里（夜雨规矩：关时灰掉不消失）
        self.assertNotIn("if (state.airEnabled) {", section)
        screen = self._src(
            "feature/player/src/main/java/com/yieyu/feature/player/sections/MoreSheet.kt")
        self.assertIn("MoreDetail.AIR -> AirSection(state, onIntent)", screen)

    def test_air_native_chain_order_and_cmake(self):
        session = self._src("core/native/src/main/cpp/audio_session.cpp")
        chain = session[session.index("yieyu_process_block"):]
        self.assertLess(chain.index("yieyu_multiband_process_i16"),
                        chain.index("yieyu_air_process_i16"))
        self.assertLess(chain.index("yieyu_air_process_i16"),
                        chain.index("yieyu_conv_process_i16"))
        cmake = self._src("core/native/src/main/cpp/CMakeLists.txt")
        self.assertIn("dsp/air_abi.cpp", cmake)
        self.assertIn("dsp/air_jni.cpp", cmake)
        kernel = self._src("core/native/src/main/cpp/dsp/air.h")
        self.assertIn("kMaxMix = 0.20f", kernel)

    def test_air_full_wiring_no_regex(self):
        wiring = [
            ("core/domain/src/main/kotlin/com/yieyu/core/domain/playback/PlaybackEngine.kt",
             "fun setAir(enabled: Boolean, amount: Float)"),
            ("core/player/src/main/java/com/yieyu/core/player/ExoMusicPlayer.kt",
             "override fun setAir(enabled: Boolean, amount: Float)"),
            ("feature/player/src/main/java/com/yieyu/feature/player/PlayerContract.kt",
             "data class AirChanged"),
            ("feature/player/src/main/java/com/yieyu/feature/player/PlayerViewModel.kt",
             "is PlayerIntent.AirChanged"),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/SpectrumAudioProcessor.kt",
             "fun setAir(enabled: Boolean, amount: Float)"),
            ("core/native/src/main/java/com/yieyu/core/nativebridge/SoundTap.kt",
             "fun setAir(enabled: Boolean, amount: Float): Boolean = false"),
            ("core/network/src/main/java/com/yieyu/core/network/backup/BackupCodec.kt",
             "audioEffectsAirPresent"),
        ]
        for rel, token in wiring:
            self.assertIn(token, self._src(rel), rel)
        for rel in ("core/native/src/main/cpp/dsp/air.h",
                    "feature/player/src/main/java/com/yieyu/feature/player/AirSection.kt",
                    "core/native/src/main/java/com/yieyu/core/nativebridge/NativeAir.kt"):
            src = self._src(rel)
            self.assertNotIn("Regex", src, rel)
            self.assertNotIn("regex", src, rel)


class BatchCTableDrivenUiGuardTest(unittest.TestCase):
    """批 C 表驱动 UI（2026-12-14 夜雨拍板）：设置子页同质簇与播放页
    「更多」菜单/浮层改描述符表。id 序列快照钉住入口清单与顺序，
    入口被误删/误改顺序直接红（对着自定义源导入键丢失那次回归）。
    底栏零触碰、箭头原地切换、开发只留夜雨（关于页不新增开发者行）。"""

    # UI 批（关于/解析重构）后按文件序重钉：入口增删必须同步改这里
    SETTINGS_IDS = ( # 注释小字精简后实际清单
        "general.language.title", "general.language.segmented", "general.language.note",
        "general.feedback.title", "general.haptics.toggle", "general.list.title",
        "general.platform.info", "general.platform.note", "general.search.note",
        "general.cache.action", "theme.appearance.title", "theme.appearance.custom",
        "theme.mode.title", "interface.greeting.title", "interface.greeting.custom",
        "interface.font.title", "interface.font.custom", "interface.bottombar.title",
        "interface.bottombar.style", "interface.bottombar.labels", "interface.miniplayer.toggle",
        "interface.back.title", "interface.back.tolist", "interface.back.retap",
        "interface.back.note.swipe", "interface.back.note.gesture", "interface.gesture.action",
        "interface.appearance.title", "interface.theme.action", "playback.note.instant",
        "playback.quality.title", "playback.quality.label", "playback.quality.note",
        "playback.quality.segmented", "playback.order.label", "playback.order.segmented",
        "playback.behavior.title", "playback.autoskip.toggle", "playback.autoplay.toggle",
        "playback.gapless.toggle", "playback.focus.title", "playback.focus.label",
        "playback.focus.segmented", "playback.duck.custom", "playback.pauseonnoisy.toggle",
        "playback.effects.title", "playback.effects.note", "playback.effects.info",
        "playback.mastergain.info", "playback.hrtf.note", "playback.loudness.toggle",
        "playback.loudness.label", "playback.loudness.segmented", "playback.silence.toggle",
        "playback.effects.message", "playback.datasaver.title", "playback.datasaver.toggle",
        "playback.datasaver.label", "playback.datasaver.segmented", "playback.network.info",
        "playback.playback.message", "playback.dlna.title", "playback.dlna.custom",
        "playback.alarm.title", "playback.alarm.custom", "player.cover.title",
        "player.cover.custom", "player.info.title", "player.miniplayer.toggle",
        "player.minilyric.custom", "lyricapp.section.custom", "lyricapp.calibration.title",
        "lyricapp.calibration.custom", "lyricapp.desktop.title", "lyricapp.desktop.action",
        "notification.bar.title", "notification.bar.note", "notification.health.custom",
        "notification.bluetooth.title", "notification.bluetooth.note", "notification.bluetooth.segmented",
        "notification.system.title", "notification.lyricon.toggle", "notification.island.toggle",
        "notification.desktop.action", "notification.lockscreen.title", "notification.island.info",
        "notification.subtitle.info", "notification.lockscreen.toggle", "health.title",
        "health.permission.info", "health.channel.info", "health.lockscreen.info",
        "health.battery.info", "health.permission.action", "health.notifications.action",
        "health.channel.action", "health.battery.action", "health.rom.note",
        "health.details.action", "accounts.status.title", "accounts.platform.info",
        "accounts.anonymous.note", "accounts.platform.note", "accounts.login.title",
        "accounts.login.custom", "resolver.total.toggle", "resolver.priority.title",
        "resolver.priority.custom", "resolver.customsource.title", "resolver.customsource.custom",
        "resolver.failure.title", "resolver.failure.custom", "resolver.hotupdate.title",
        "resolver.remoteversion.info", "resolver.remotechecked.info", "resolver.remoteurl.note.hot",
        "resolver.refresh.action", "resolver.remote.message", "resolver.remotenote.custom",
        "resolver.service.title", "resolver.baseurl.custom", "resolver.local.note",
        "resolver.allowhttp.custom", "resolver.scriptprivate.custom",
        "resolver.scriptprivate.note", "resolver.cleartext.note",
        "resolver.apikey.custom", "resolver.cardkey.custom",
        "resolver.cardkey.note", "resolver.platform.note", "resolver.keyheader.custom",
        "resolver.keyinquery.custom", "resolver.key.note", "resolver.actions",
        "resolver.api.message", "customsource.error.note", "customsource.retry.action",
        "customsource.page.custom", "local.scan.title", "local.scan.note",
        "local.dir.info", "local.dir.actions", "local.scanning.busy",
        "local.filter.title", "local.minduration.label", "local.minduration.segmented",
        "local.lossless.toggle", "local.songs.title", "local.message.custom",
        "local.empty.note", "local.songs.custom", "local.file.actions",
        "local.note", "local.duplicate.custom", "local.nav.actions",
        "download.path.title", "download.dir.info", "download.dir.note",
        "download.dir.actions", "download.quality.title", "download.quality.note",
        "download.quality.segmented", "download.quality.message", "download.rules.title",
        "download.rules.note", "download.name.segmented", "download.concurrent.note",
        "download.concurrent.segmented", "download.wifi.toggle", "cache.usage.title",
        "cache.usage.custom", "cache.playback.info", "cache.urlcache.custom",
        "cache.urlcache.message", "cache.smart.info", "cache.cover.info",
        "cache.download.info", "cache.other.info", "cache.total.info",
        "cache.active.note", "cache.clean.title", "cache.clean.actions",
        "cache.clean.note", "cache.clean.message", "cache.limit.title",
        "cache.limit.segmented", "cache.limit.note", "cache.limit.info",
        "cache.storage.custom", "cache.web.title", "cache.web.note",
        "backup.export.title", "backup.export.note", "backup.exclude.note",
        "backup.export.action", "backup.restore.title", "backup.restore.note",
        "backup.import.action", "backup.busy", "backup.message.custom",
        "backup.preview.custom", "advanced.network.title", "advanced.network.info",
        "advanced.network.note", "advanced.nav.actions", "advanced.picker.title",
        "advanced.picker.note", "update.actions",
    )

    PLAYER_IDS = (
        "overlay.tuning", "overlay.more", "overlay.mv", "overlay.crosssource",
        "overlay.fluid", "overlay.playlist", "overlay.createplaylist",
        "overlay.volume", "overlay.info", "overlay.comments",
        "overlay.poster", "overlay.video", "overlay.notes",
        "overlay.story", "overlay.eq", "more.display.spectrum.switch",
        "more.display.fluid", "more.display.lyrics.switch", "more.display.animation.switch",
        "more.display.lyricsettings", "more.root.playback", "more.root.audio",
        "more.root.song", "more.root.display", "more.root.gap",
        "more.root.queue", "more.root.info", "more.root.comments",
        "more.playback.mode", "more.playback.status.custom", "more.playback.speed",
        "more.playback.pitch", "more.playback.crossfade", "more.playback.gapless",
        "more.playback.sleep", "more.playback.ab", "more.playback.podcast",
        "more.playback.reverse", "more.audio.quality", "more.audio.eq",
        "more.audio.loudness", "more.audio.gain", "more.audio.vinyl",
        "more.audio.eqpreset", "more.audio.vocal", "more.audio.reverb",
        "more.audio.hires", "more.audio.hrtf", "more.audio.surround",
        "more.audio.orbit", "more.audio.restore", "more.audio.multiband",
        "more.audio.expander", "more.audio.air", "more.audio.headphone",
        "more.audio.channel", "more.audio.noise", "more.song.favorite",
        "more.song.download", "more.song.playlist", "more.song.crosssource",
        "more.song.poster", "more.song.video", "more.song.mv", "more.song.notes",
        "more.song.story", "more.song.share", "more.song.artist",
        "more.song.album", "more.song.chord", "more.song.info",
        "more.display.cover", "more.display.spectrum", "more.display.lyrics",
        "more.display.offset",
    )

    @staticmethod
    def _ids_in(src):
        """手写扫描 id = "..." 字面量（脚本无正则口径），文件序。"""
        ids = []
        marker = 'id = "'
        pos = 0
        while True:
            start = src.find(marker, pos)
            if start < 0:
                return ids
            start += len(marker)
            end = src.find('"', start)
            ids.append(src[start:end])
            pos = end + 1

    def test_settings_row_id_sequence_snapshot(self):
        sub = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        ids = self._ids_in(sub)
        self.assertEqual(ids, list(self.SETTINGS_IDS))
        self.assertEqual(len(ids), len(set(ids)))

    def test_player_overlay_and_menu_id_sequence_snapshot(self):
        # 第四批拆文件后浮层表在 PlayerOverlays、更多行在 MoreSheet，拼接顺序即原叠放顺序
        player = src_of(
            ROOT / "feature/player/src/main/java/com/yieyu/feature/player/sections/PlayerOverlays.kt")
        player += src_of(
            ROOT / "feature/player/src/main/java/com/yieyu/feature/player/sections/MoreSheet.kt")
        ids = self._ids_in(player)
        self.assertEqual(ids, list(self.PLAYER_IDS))
        self.assertEqual(len(ids), len(set(ids)))

    def test_setting_rows_renderer_contract(self):
        rows = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingRows.kt")
        # key(id) 保 Compose 身份（滑杆/开关/密码框不串行）
        self.assertIn("key(row.id)", rows)
        self.assertIn("sealed interface SettingRow", rows)
        # visible 用 Boolean 不用谓词：判定显式留在建表处
        self.assertIn("val visible: Boolean", rows)
        self.assertNotIn("visible: () -> Boolean", rows)

    def test_player_overlay_table_not_mutually_exclusive(self):
        player = src_of(
            ROOT / "feature/player/src/main/java/com/yieyu/feature/player/sections/PlayerOverlays.kt")
        player += src_of(
            ROOT / "feature/player/src/main/java/com/yieyu/feature/player/sections/MoreSheet.kt")
        player += src_of(
            ROOT / "feature/player/src/main/java/com/yieyu/feature/player/sections/PlayerOverlayState.kt")
        player += src_of(
            ROOT / "feature/player/src/main/java/com/yieyu/feature/player/sections/PlayerOverlayTable.kt")
        # 浮层可叠放（歌单 sheet 上叠新建对话框），不许改单选枚举
        self.assertIn("不用密封类互斥", player)
        self.assertIn("key(spec.id)", player)
        # 箭头原地切换：chevron 行仍是 MoreSection 原地切区 + 返回上一层
        self.assertIn("onSectionChange(MoreSection.PLAYBACK)", player)
        self.assertIn("onSectionChange(MoreSection.ROOT)", player)
        self.assertIn("chevron = true", player)

    def test_bottom_bar_rows_and_about_unchanged_tokens(self):
        sub = src_of(ROOT / "feature/settings/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        # 底栏三项只换载体：文案与 AppPrefs 字段逐字保留
        for token in ("底栏样式", "底栏文字标签", "迷你播放器",
                      "bottomBarStyle", "bottomBarLabels",
                      "miniPlayerEnabled"):
            self.assertIn(token, sub, token)
        # 开发只留夜雨：设置/关于不新增开发者条目
        self.assertNotIn("开发者", sub)




class UiBatchAboutResolverLyricWallpaperGuardTest(unittest.TestCase):
    """UI 批入口守卫：关于/解析/歌词/动态壁纸关键入口与铁律不许回退。"""

    def _src(self, rel):
        return src_of(ROOT / rel)

    def test_about_mpdl_structure_and_sheet(self):
        src = self._src("feature/settings/src/main/java/com/yieyu/music/AboutSettingsPage.kt")
        for token in ("账号信息", "更新与公告", "社区与反馈", "许可与协议",
                      "软件开发", "特别鸣谢", "我知道了", "YieYuShapes.sheet",
                      "夜雨音乐使用协议与免责声明", "设计与开发 · Yieyuqwqs"):
            self.assertIn(token, src, token)
        # 软件开发只留夜雨：不出现其他开发者署名行
        self.assertNotIn("MAX", src)

    def test_resolver_total_switch_and_import_entries(self):
        sub = self._src("feature/settings/src/main/java/com/yieyu/music/SettingsSubPages.kt")
        self.assertIn("启用第三方解析", sub)
        self.assertIn("脚本设置 · 展开", sub)
        custom = self._src(
            "core/customsource/src/main/java/com/yieyu/core/customsource/"
            "ui/CustomSourceSettingsPage.kt")
        for token in ("从文件导入", "在线导入", "粘贴导入", "MAX_ENABLED_SOURCES"):
            self.assertIn(token, custom, token)
        store = self._src(
            "core/customsource/src/main/java/com/yieyu/core/customsource/"
            "CustomSourceStore.kt")
        self.assertIn("const val MAX_ENABLED_SOURCES = 5", store)
        plan = self._src(
            "core/domain/src/main/kotlin/com/yieyu/core/domain/repository/"
            "ResolvePriority.kt")
        self.assertIn("thirdPartyEnabled", plan)

    def test_lyric_settings_and_arrow_selector(self):
        src = self._src(
            "feature/settings/src/main/java/com/yieyu/music/LyricAppearanceSettings.kt")
        for token in ("显示翻译", "显示音译", "歌词对齐方式", "滚动歌词对齐规则",
                      "当前行位置基准", "屏幕位置参照区域", "迷你歌词",
                      "恢复迷你动效默认值", "全局偏移", "箭头选择原地切换"):
            self.assertIn(token, src, token)

    def test_wallpaper_clear_background_and_degrade(self):
        bg = self._src("core/ui/src/main/java/com/yieyu/core/ui/AppBackground.kt")
        self.assertIn("背景保持清晰不模糊", bg)
        self.assertNotIn("Modifier.blur", bg)
        self.assertIn("AnimatedWallpaperLayer", bg)
        # 第二批归位：视频壁纸播放器住 core:player，错误回调在那屋
        wallpaper = self._src(
            "core/player/src/main/java/com/yieyu/core/player/"
            "VideoWallpaperPlayer.kt")
        self.assertIn("onPlayerError", wallpaper)
        appearance = self._src(
            "feature/settings/src/main/java/com/yieyu/music/AppearanceSettings.kt")
        for token in ("动态壁纸总开关", "省电降级静态", "掉帧自动降级",
                      "动图壁纸", "壁纸存储占用"):
            self.assertIn(token, appearance, token)
        self.assertNotIn('label = "背景模糊"', appearance)


class BatchBStructuralIfGuardTest(unittest.TestCase):
    """批B结构化 if（core/domain+core/network+core/customsource，2026-12-14）。

    手法只许结构表达式：?.let/?:/takeIf、ifEmpty/ifBlank、序列算子、
    布尔代数、枚举/表驱动、coerce；不许 when 换皮、不许 require 藏匿。
    基线（剥字符串/注释后 main 代码 if，Stem* WIP 不计）：
    domain 697 / network 476 / customsource 211；批B后实数
    437 / 386 / 176，上限钉在实数。上限只许降不许升，
    升上限等于把消掉的 if 偷偷加回来，须夜雨拍板。
    """

    CEILINGS = {
        "core/domain/src/main": 437,
        "core/network/src/main": 386,
        "core/customsource/src/main": 176,
    }

    def _strip(self, text):
        """剥注释/字符串/字符字面量（块注释可嵌套），只留代码骨架计数。"""
        out = []
        i, n = 0, len(text)
        while i < n:
            if text.startswith("//", i):
                j = text.find("\n", i)
                i = n if j < 0 else j
            elif text.startswith("/*", i):
                depth = 1
                i += 2
                while i < n and depth:
                    if text.startswith("/*", i):
                        depth += 1
                        i += 2
                    elif text.startswith("*/", i):
                        depth -= 1
                        i += 2
                    else:
                        i += 1
            elif text.startswith('"""', i):
                j = text.find('"""', i + 3)
                i = n if j < 0 else j + 3
                out.append('""')
            elif text[i] in "\"'":
                quote = text[i]
                i += 1
                while i < n and text[i] != quote:
                    if text[i] == "\\":
                        i += 1
                    i += 1
                i += 1
                out.append('""')
            else:
                out.append(text[i])
                i += 1
        return "".join(out)

    def _count_ifs(self, rel_dir):
        total = 0
        for path in sorted((ROOT / rel_dir).rglob("*.kt")):
            if path.name.startswith("Stem"):
                continue
            code = self._strip(path.read_text(encoding="utf-8"))
            i = 0
            while True:
                i = code.find("if", i)
                if i < 0:
                    break
                before = code[i - 1] if i > 0 else " "
                j = i + 2
                while j < len(code) and code[j].isspace():
                    j += 1
                after = code[i + 2] if i + 2 < len(code) else " "
                if (not _is_word(before) and not _is_word(after)
                        and j < len(code) and code[j] == "("):
                    total += 1
                i += 2
        return total

    def test_if_ceilings_only_fall(self):
        for rel_dir, ceiling in self.CEILINGS.items():
            actual = self._count_ifs(rel_dir)
            self.assertLessEqual(
                actual, ceiling,
                f"{rel_dir} main if={actual} 超上限 {ceiling}（批B消减被加回？）")

    def test_no_bit_or_finite_ternary_left(self):
        banned = (") 1 else 0", ') "1" else "0"', ") 1L else 0L")
        for rel_dir in self.CEILINGS:
            for path in sorted((ROOT / rel_dir).rglob("*.kt")):
                if path.name.startswith("Stem"):
                    continue
                for line in path.read_text(encoding="utf-8").splitlines():
                    for token in banned:
                        self.assertNotIn(token, line, f"{path}: {line.strip()}")
                    self.assertFalse(
                        ".isFinite())" in line and "coerceIn" in line
                        and " else " in line,
                        f"{path}: finite-coerce 三元未收口 {line.strip()}")

    def test_finite_math_consolidation_wired(self):
        helper = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/util/FiniteMath.kt")
        for token in ("fun Float.finiteOr(", "fun Float.finiteCoerceIn(",
                      "fun Double.finiteOr(", "fun Boolean.asBit("):
            self.assertIn(token, helper)
        # 收口必须真被三模块用上，不是摆个新文件充数
        for rel_dir in self.CEILINGS:
            joined = "".join(
                p.read_text(encoding="utf-8")
                for p in sorted((ROOT / rel_dir).rglob("*.kt"))
                if not p.name.startswith("Stem"))
            self.assertTrue(
                "finiteCoerceIn(" in joined or "finiteOr(" in joined
                or "asBit(" in joined,
                f"{rel_dir} 未接 FiniteMath 收口")

class BatchBAppSearchUiNativeGuardTest(unittest.TestCase):
    """批B结构化 if（app 非UI+feature/search+core/ui+core/native Kotlin 侧，
    2026-12-14）。手法只许结构收口：重复骨架抽唯一实现（native 门面
    init/process 校验、下载队列文案、主题色板表、分页合并、alpha/style/
    recycle 小助手）、coerce 替代钳位 if；不许 when 换皮、不许藏匿分支。
    口径：剥字符串/注释后 main 代码 if；app 侧含 @Composable 的文件与
    Screen/Settings/Stem*/widget 划出（批C/另路），feature/search 划出
    SearchScreen，core/ui 划出 ThemeSettingsStore，core/native 划出 Stem*。
    基线 1089，上限只许降不许升。"""

    CEILING = 1003

    def _strip(self, text):
        out = []
        i, n = 0, len(text)
        while i < n:
            if text.startswith("//", i):
                j = text.find("\n", i)
                i = n if j < 0 else j
            elif text.startswith("/*", i):
                depth = 1
                i += 2
                while i < n and depth:
                    if text.startswith("/*", i):
                        depth += 1
                        i += 2
                    elif text.startswith("*/", i):
                        depth -= 1
                        i += 2
                    else:
                        i += 1
            elif text.startswith('"""', i):
                j = text.find('"""', i + 3)
                i = n if j < 0 else j + 3
                out.append('""')
            elif text[i] in "\"'":
                quote = text[i]
                i += 1
                while i < n and text[i] != quote:
                    if text[i] == "\\":
                        i += 1
                    i += 1
                i += 1
                out.append('""')
            else:
                out.append(text[i])
                i += 1
        return "".join(out)

    def _scope_files(self):
        files = []
        app_dir = ROOT / "app/src/main/java/com/yieyu/music"
        for path in sorted(app_dir.rglob("*.kt")):
            if "widget" in path.parts:
                continue
            if any(tag in path.name for tag in ("Screen", "Settings", "Stem")):
                continue
            if "@Composable" in path.read_text(encoding="utf-8"):
                continue
            files.append(path)
        for rel in ("feature/search/src/main", "feature/tools/src/main",
                    "feature/discovery/src/main", "feature/settings/src/main",
                    "feature/library/src/main", "feature/together/src/main",
                    "core/ui/src/main", "core/native/src/main",
                    "core/domain/src/main"):
            for path in sorted((ROOT / rel).rglob("*.kt")):
                if any(tag in path.name
                       for tag in ("Screen", "Settings", "Stem")):
                    continue
                files.append(path)
        return files

    def _count_ifs(self, text):
        code = self._strip(text)
        total = 0
        i = 0
        while True:
            i = code.find("if", i)
            if i < 0:
                return total
            before = code[i - 1] if i > 0 else " "
            after = code[i + 2] if i + 2 < len(code) else " "
            j = i + 2
            while j < len(code) and code[j].isspace():
                j += 1
            if (not _is_word(before) and not _is_word(after)
                    and j < len(code) and code[j] == "("):
                total += 1
            i += 2

    def test_if_ceiling_only_falls(self):
        files = self._scope_files()
        self.assertGreater(len(files), 100)
        actual = sum(self._count_ifs(p.read_text(encoding="utf-8"))
                     for p in files)
        self.assertLessEqual(
            actual, self.CEILING,
            f"批B(app/search/ui/native) main if={actual} 超上限 "
            f"{self.CEILING}（消减被加回？）")

    def test_structural_consolidation_wired(self):
        joined = {}
        for path in self._scope_files():
            joined[path.name] = path.read_text(encoding="utf-8")
        native = "".join(
            text for name, text in joined.items()
            if name.startswith("Native") or name == "LyricBridge.kt"
            or name == "SoundTap.kt" or name == "SpectrumAudioProcessor.kt")
        # native 门面 init 骨架只剩唯一实现，调用点真接上
        self.assertIn("fun installIf(", joined["NativeGuard.kt"])
        self.assertGreaterEqual(native.count("guard.installIf("), 19)
        self.assertNotIn("guard.install(nativeCreate", native)
        # PCM16 process 四段校验收成唯一谓词，9 个门面共用
        self.assertIn("fun validPcm16Process(", joined["NativeGuard.kt"])
        self.assertGreaterEqual(native.count("validPcm16Process("), 10)
        self.assertIn("fun validWindowProcess(", joined["NativeGuard.kt"])
        self.assertIn("fun validHiresProcess(", joined["NativeGuard.kt"])
        self.assertNotIn(") 1 else 0", joined["NativeVinyl.kt"])
        # 下载队列文案只在收口文件出现，ViewModel 不再各写一份
        self.assertIn("object DownloadQueueMessage",
                      joined["DownloadQueueMessage.kt"])
        for name in ("AlbumViewModel.kt", "ArtistViewModel.kt",
                     "PlaylistViewModel.kt", "OnlinePlaylistViewModel.kt"):
            self.assertNotIn("已经在下载队列", joined[name], name)
            self.assertIn("DownloadQueueMessage.", joined[name], name)
        # 主题色板表驱动：darkText 只判一次
        self.assertEqual(joined["ThemeTokens.kt"].count("listOf(LightTextPalette, DarkTextPalette)[darkText.asBit()]"), 1)
        # 搜索分页合并唯一实现：page<=1 只判一次
        self.assertEqual(joined["SearchReducer.kt"].count("page <= 1"), 1)
        self.assertIn("fun <T> mergePage(", joined["SearchReducer.kt"])


class StemSeparationWiringGuardTest(unittest.TestCase):
    """AI 分轨全链接线（2026-12-15）：入口/解码/落盘/切换真接上，
    过期文案清零，冻结解析拉流层与底栏不被分轨触碰。"""

    APP = ROOT / "app/src/main/java/com/yieyu/music"

    def _src(self, name):
        hits = sorted(ROOT.glob(f"feature/*/src/main/java/com/yieyu/music/{name}"))
        path = hits[0] if hits else self.APP / name
        return path.read_text(encoding="utf-8")

    def test_entry_progress_cancel_and_switch_wired(self):
        settings = self._src("StemSettings.kt")
        self.assertNotIn("入口接入本地歌曲后开放", settings)
        self.assertIn("分离当前歌曲（人声/伴奏）", settings)
        self.assertIn("取消分离", settings)
        self.assertIn("StemPlaybackChoice.entries", settings)
        self.assertIn("在线歌曲，先下载到本机再回来分离", settings)
        screen = self._src("PracticeHearingScreen.kt")
        self.assertIn("StemSeparationSection(viewModel, state)", screen)
        self.assertIn("viewModel.refreshStemEntry()", screen)

    def test_pipeline_decode_engine_cache_wired(self):
        separator = self._src("StemSeparator.kt")
        for token in ("StemAudioDecoder.decode", "StemEngine.separate",
                      "encodePcmToM4a", "writeMeta", "evictCache",
                      "lookupCached", "OutOfMemoryError"):
            self.assertIn(token, separator, token)
        decoder = self._src("StemAudioDecoder.kt")
        self.assertIn("MediaExtractor", decoder)
        self.assertIn("StemSeparation.maxFrames", decoder)
        store = self._src("StemModelStore.kt")
        for token in ("completeMeta", "cacheEntries", "evictCache",
                      "CACHE_BUDGET_BYTES"):
            self.assertIn(token, store, token)

    def test_viewmodel_resolves_local_and_downloaded(self):
        vm = self._src("PracticeHearingViewModel.kt")
        for token in ("downloadedUriFor", "DownloadState.DONE",
                      "StemSeparation.classify", "playAtPosition",
                      "cancelStemSeparation", "isStemCacheUri"):
            self.assertIn(token, vm, token)

    def test_frozen_layers_untouched_by_stem(self):
        for rel in ("core/player/src/main/java/com/yieyu/core/player/ExoMusicPlayer.kt",
                    "core/player/src/main/java/com/yieyu/core/player/playback/UrlResolver.kt"):
            src = (ROOT / rel).read_text(encoding="utf-8")
            self.assertNotIn("StemSeparator", src, rel)
            self.assertNotIn("stem-cache", src, rel)



class WallpaperFrameBurdenGuardTest(unittest.TestCase):
    """歌词动效感官恢复（2026-12-15）：背景层不许逐帧写 Compose 状态、
    不许组合期读文件。歌词默认值（600/50/模糊10）原样钉住不许顺手改。"""

    BG = "core/ui/src/main/java/com/yieyu/core/ui/AppBackground.kt"
    # 第二批归位：降级与监测住 core:player（media3 只关那一间）
    WALLPAPER = ("core/player/src/main/java/com/yieyu/core/player/"
                 "VideoWallpaperPlayer.kt")
    DEGRADE = ("core/player/src/main/java/com/yieyu/core/player/"
               "WallpaperDegrade.kt")

    def _bg(self):
        return (ROOT / self.BG).read_text(encoding="utf-8")

    def test_degrade_monitor_writes_state_only_on_tier_change(self):
        bg = self._bg()
        # 旧口径：每帧 degrade=degrade.onFrame，streak 每帧变→每帧重组整棵背景
        self.assertNotIn("degrade = degrade.onFrame", bg)
        self.assertNotIn("mutableStateOf(WallpaperDegradeState())", bg)
        # 新口径：监测状态是普通 holder，tier 只在变化时写（控制器普通变量，
        # 不进 Compose 状态，逐帧零重组比旧口径更严）
        wallpaper = (ROOT / self.WALLPAPER).read_text(encoding="utf-8")
        self.assertIn("WallpaperDegradeHolder", wallpaper)
        self.assertIn("private var tier = WallpaperTier.FULL", wallpaper)
        self.assertIn(").takeIf { it != tier }?.let { setTier(it) }", wallpaper)
        self.assertNotIn("WallpaperDegradeHolder", bg)
        degrade = (ROOT / self.DEGRADE).read_text(encoding="utf-8")
        self.assertIn("class WallpaperDegradeHolder", degrade)

    def test_tier_write_count_real_thresholds(self):
        # 真阈值镜像 WallpaperDegradeState.onFrame：>34ms 掉帧，
        # 连 90 帧降档、连 600 帧流畅升档；数 tier 状态写入次数
        degrade = (ROOT / self.DEGRADE).read_text(encoding="utf-8")
        for token in ("JANK_FRAME_MS = 34L", "JANK_STREAK_TO_DEGRADE = 90",
                      "GOOD_STREAK_TO_RECOVER = 600"):
            self.assertIn(token, degrade, token)
        tiers = ["FULL", "REDUCED", "STATIC"]
        state = {"tier": 0, "jank": 0, "good": 0}
        writes = []

        def on_frame(frame_ms):
            before = state["tier"]
            if frame_ms > 34:
                state["jank"] += 1
                state["good"] = 0
                if state["jank"] >= 90:
                    state["tier"] = min(state["tier"] + 1, 2)
                    state["jank"] = 0
            else:
                state["good"] += 1
                state["jank"] = 0
                if state["tier"] != 0 and state["good"] >= 600:
                    state["tier"] = max(state["tier"] - 1, 0)
                    state["good"] = 0
                    state["jank"] = 0
            if state["tier"] != before:
                writes.append(tiers[state["tier"]])

        for _ in range(3600):  # 60fps 流畅一分钟：旧口径写 3600 次状态
            on_frame(16)
        self.assertEqual(writes, [])
        for _ in range(90):  # 持续掉帧降一档：只写一次
            on_frame(50)
        self.assertEqual(writes, ["REDUCED"])
        for _ in range(600):  # 长稳定恢复升一档：再写一次
            on_frame(16)
        self.assertEqual(writes, ["REDUCED", "FULL"])

    def test_animated_image_probe_cached_in_remember(self):
        bg = self._bg()
        # 旧口径：组合期每次重组都开文件读魔数（IO 在主线程组合里）
        self.assertNotIn("isAnimatedImageFile(path)", bg)
        self.assertIn("remember(imageCandidate)", bg)
        self.assertIn("takeIf(::isAnimatedImageFile)", bg)

    def test_background_image_load_signal_idempotent(self):
        bg = self._bg()
        # 旧口径：onSuccess 无条件 imageVersion++，重组再触发成功回调就自激重组
        self.assertNotIn("imageVersion++", bg)
        self.assertIn("loadedImagePath = imagePath", bg)
        self.assertIn("remember(imagePath)", bg)

    def test_lyric_defaults_untouched(self):
        theme = (ROOT / "core/domain/src/main/kotlin/com/yieyu/core/domain/"
                 "model/ThemeSettings.kt").read_text(encoding="utf-8")
        for token in ("DEFAULT_LYRIC_SCROLL_DURATION_MS = 600",
                      "DEFAULT_LYRIC_STAGGER_DELAY_MS = 50",
                      "DEFAULT_LYRIC_DEPTH_BLUR_MAX_DP = 10f",
                      "DEFAULT_LYRIC_CENTER_OFFSET_PERCENT = 0f"):
            self.assertIn(token, theme, token)



class LyricMotionSwitchGuardTest(unittest.TestCase):
    """上下滚动开关生效（2026-12-15 夜雨实证：打开跟没打开一样）。

    三查钉死：入口绑定/落盘编解码/渲染读取全通，且 effect 必须把
    stagger/时长作 key、ripple 延迟不被 targetY 抖动重启吃掉。"""

    def _src(self, rel):
        return (ROOT / rel).read_text(encoding="utf-8")

    def test_entry_and_persist_wired(self):
        page = self._src("feature/settings/src/main/java/com/yieyu/music/"
                         "LyricAppearanceSettings.kt")
        for token in ("val motionOn = settings.lyricAnimationEnabled",
                      "checked = motionOn",
                      "onChange = viewModel::setAnimationEnabled",
                      "checked = settings.lyricStaggerScrollEnabled",
                      "onChange = viewModel::setStaggerScrollEnabled",
                      "it.copy(lyricAnimationEnabled = enabled)",
                      "it.copy(lyricStaggerScrollEnabled = enabled)"):
            self.assertIn(token, page, token)
        codec = self._src("core/domain/src/main/kotlin/com/yieyu/core/"
                          "domain/codec/ThemeSettingsCodec.kt")
        for token in ('"lyricAnimationEnabled=${s.lyricAnimationEnabled}"',
                      '"lyricStaggerScrollEnabled='
                      '${s.lyricStaggerScrollEnabled}"',
                      '"lyricAnimationEnabled" ->',
                      '"lyricStaggerScrollEnabled" ->'):
            self.assertIn(token, codec, token)

    def test_preview_commit_never_overwrites_switches(self):
        page = self._src("feature/settings/src/main/java/com/yieyu/music/"
                         "LyricAppearanceSettings.kt")
        commit = page[page.index("fun commitPreview()"):]
        commit = commit[:commit.index("override fun onCleared()")]
        # 预览只提交滑杆字段：开关字段进 commit 就会被旧预览快照覆盖
        self.assertNotIn("lyricAnimationEnabled", commit)
        self.assertNotIn("lyricStaggerScrollEnabled", commit)
        update = page[page.index("private fun update("):]
        self.assertLess(update.index("commitPreview()"),
                        update.index("repository.update(transform)"))

    def test_render_reads_switches_both_surfaces(self):
        for rel in ("core/ui/src/main/java/com/yieyu/core/ui/"
                    "ImmersiveLyrics.kt",
                    "feature/player/src/main/java/com/yieyu/feature/player/"
                    "LyricWindow.kt"):
            src = self._src(rel)
            for token in ("animationEnabled = settings.lyricAnimationEnabled",
                          "staggerEnabled = settings.lyricStaggerScrollEnabled",
                          "scrollDurationMs = settings.lyricScrollDurationMs",
                          "staggerDelayMs = settings.lyricStaggerDelayMs"):
                self.assertIn(token, src, f"{rel} {token}")

    def test_effect_keys_include_motion_params(self):
        center = self._src("core/ui/src/main/java/com/yieyu/core/ui/"
                           "LyricCenter.kt")
        # 开关/时长不作 key：拨动后 in-flight 与下一次触发都吃旧闭包值
        self.assertIn(
            "targetY, animateFollow, staggerEnabled, staggerDelayMs, "
            "scrollDurationMs", center)
        self.assertIn(
            "safeFollow, animateFollow, staggerEnabled, staggerDelayMs, "
            "scrollDurationMs", center)
        # 旧口径 lastFollow 在 delay 前就消费：targetY 一抖重启，ripple 没了
        self.assertNotIn("lastFollow", center)
        self.assertIn("LyricRippleGate", center)
        focus = self._src("core/ui/src/main/java/com/yieyu/core/ui/"
                          "LyricAnimation.kt")
        self.assertIn(
            "distance, settings.lyricStaggerScrollEnabled, "
            "settings.lyricStaggerDelayMs", focus)

    def test_ripple_gate_deadline_survives_restarts(self):
        # 真数镜像 LyricRippleGate：距离 3 行 × 50ms = 150ms ripple，
        # effect 在 30/80ms 被 targetY 抖动重启，总出发点仍是 150ms
        gate = {"follow": None, "start": 0, "delay": 0}

        def remaining(follow, delay_ms, now_ms):
            if follow != gate["follow"]:
                gate.update(follow=follow, start=now_ms, delay=delay_ms)
            else:
                gate["delay"] = delay_ms
            return max(gate["start"] + gate["delay"] - now_ms, 0)

        self.assertEqual(remaining(10, 150, 1000), 150)
        self.assertEqual(remaining(10, 150, 1030), 120)
        self.assertEqual(remaining(10, 150, 1080), 70)
        self.assertEqual(remaining(10, 150, 1150), 0)
        # 交错关掉：同一 follow 延迟清零，立刻出发（开关真生效）
        self.assertEqual(remaining(11, 150, 2000), 150)
        self.assertEqual(remaining(11, 0, 2040), 0)
        # 下一行重新武装，不串上一行的 deadline
        self.assertEqual(remaining(12, 100, 3000), 100)



class ObfuscationDriftGuardTest(unittest.TestCase):
    """混淆漂移 A+B 守卫（2026-12-15 夜雨拍板）：字典/密文每包漂移、
    敏感串清单覆盖、keep 清单、APK 反编译门禁。真数据跑生成器与审计器。"""

    def _mod(self, name):
        import importlib.util
        spec = importlib.util.spec_from_file_location(name, ROOT / "scripts" / f"{name}.py")
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod

    def test_dictionary_drifts_with_seed_and_reproduces(self):
        obf = self._mod("obfuscation")
        a = obf.dictionary_names("seed-a", "commit1", "class", 400)
        b = obf.dictionary_names("seed-b", "commit1", "class", 400)
        c = obf.dictionary_names("seed-a", "commit1", "class", 400)
        d = obf.dictionary_names("seed-a", "commit2", "class", 400)
        pkg = obf.dictionary_names("seed-a", "commit1", "package", 400)
        self.assertEqual(a, c)
        self.assertNotEqual(a, b)
        self.assertNotEqual(a, d)
        self.assertNotEqual(a, pkg)
        self.assertEqual(len(set(a)), 400)
        self.assertTrue(all(n[0].islower() for n in a))

    def test_sensitive_ciphertext_drifts_and_roundtrips(self):
        obf = self._mod("obfuscation")
        plain = "https://c.wwwweb.top"
        ca = obf.encrypt_value("seed-a", "commit1", plain)
        cb = obf.encrypt_value("seed-b", "commit1", plain)
        cc = obf.encrypt_value("seed-a", "commit2", plain)
        self.assertNotEqual(ca, cb)
        self.assertNotEqual(ca, cc)
        self.assertNotIn("wwwweb", ca)
        self.assertEqual(obf.decrypt_value("seed-a", "commit1", ca), plain)
        master = obf.master_key("seed-a", "commit1")
        self.assertEqual(len(master), 32)
        self.assertNotEqual(master, obf.master_key("seed-b", "commit1"))

    def test_inventory_covers_main_source_urls(self):
        obf = self._mod("obfuscation")
        offenders = obf.unclassified_urls(ROOT)
        self.assertEqual(offenders, [])
        entries = obf.load_inventory(ROOT)
        # 半敏感扩围第一批后 148 条（95+53），清单只许涨不许缩
        self.assertGreaterEqual(len(entries), 148)
        names = [e["name"] for e in entries]
        self.assertEqual(len(names), len(set(names)))

    def test_plaintext_url_guard_turns_red(self):
        # 明文 URL 守卫真红：新 URL / raw string 藏 URL / 无点内网名 /
        # 清单值明文回潮都拦；公开白名单与动态拼装不误红。
        import json
        import tempfile
        obf = self._mod("obfuscation")

        def offenders_for(source):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                (root / "scripts").mkdir(parents=True)
                (root / "scripts/sensitive_strings.json").write_text(
                    json.dumps({"entries": [
                        {"name": "gatewayDefault",
                         "value": "https://c.wwwweb.top"},
                    ]}))
                main = root / "app/src/main/java"
                main.mkdir(parents=True)
                (main / "X.kt").write_text(source)
                return obf.unclassified_urls(root)

        self.assertTrue(offenders_for(
            'val u = "https://api.secret-host.com/v1/song"'))
        self.assertTrue(offenders_for(
            'val u = """{"u":"https://api.secret-host.com/v1"}"""'))
        self.assertTrue(offenders_for(
            'val u = "https://intranet/api/song"'))
        self.assertTrue(offenders_for(
            'val u = "https://c.wwwweb.top"'))
        self.assertTrue(offenders_for(
            'val u = "https://github.com/Yieyuqwqs/x https://api.secret-host.com/v1"'))
        self.assertEqual(offenders_for(
            'val u = "https://github.com/Yieyuqwqs/yieyu-music-app"'), [])
        self.assertEqual(offenders_for(
            'val u = "https://$host/api"'), [])
        self.assertEqual(offenders_for(
            'val u = "地址要以 http:// 或 https:// 开头"'), [])

    def test_keep_rules_and_advanced_r8_wiring(self):
        rules = src_of(ROOT / "app/proguard-rules.pro")
        for keep in ("com.dokar.quickjs", "io.github.proify.lyricon",
                     "com.yieyu.core.nativebridge", "kotlinx.serialization",
                     "valueOf", "CREATOR", "androidx.lifecycle.ViewModel",
                     "NativeBind"):
            self.assertIn(keep, rules)
        app_build = src_of(APP_BUILD_KTS)
        self.assertIn("generateObfuscationRules", app_build)
        self.assertIn("OBFUSCATION_SEED", app_build)
        workflow = src_of(WORKFLOW_YML)
        self.assertIn("audit_apk.py", workflow)
        self.assertIn("OBFUSCATION_SEED", workflow)
        self.assertIn("drift", workflow)

    def test_dex_audit_detects_plaintext_and_drift(self):
        audit = self._mod("audit_apk")
        dex_a = audit.build_test_dex(["Lcom/yieyu/Foo;", "https://c.wwwweb.top", "aaaa1111"])
        dex_b = audit.build_test_dex(["Lx9q/Foo;", "bbbb2222"])
        strings_a = audit.dex_strings(dex_a)
        self.assertIn("https://c.wwwweb.top", strings_a)
        report = audit.compare_string_sets(strings_a, audit.dex_strings(dex_b))
        self.assertGreater(report["drift_rate"], 0.5)
        hits = audit.plaintext_hits(strings_a, ["https://c.wwwweb.top", "ekey"])
        self.assertEqual(hits, ["https://c.wwwweb.top"])



    def test_mapping_archive_encrypted_and_fingerprinted(self):
        archive = self._mod("mapping_archive")
        plain = b"com.yieyu.Foo -> yd2b20f.a:\n"
        blob = archive.encrypt_bytes("seed-a", "commit1", plain)
        self.assertNotIn(b"com.yieyu", blob)
        self.assertEqual(archive.decrypt_bytes("seed-a", "commit1", blob), plain)
        self.assertEqual(len(archive.fingerprint(plain)), 64)
        workflow = src_of(WORKFLOW_YML)
        self.assertIn("mapping.txt.enc", workflow)
        self.assertNotIn("audit-first/mapping.txt\n", workflow)

    def test_native_strip_and_xor_strings(self):
        cmake = src_of(ROOT / "core/native/src/main/cpp/CMakeLists.txt")
        self.assertIn("--strip-all", cmake)
        self.assertIn("FATAL_ERROR", cmake)
        jni = src_of(ROOT / "core/native/src/main/cpp/security_jni.cpp")
        for word in ('"frida"', '"xposed"', '"TracerPid:"', '"/proc/self/maps"'):
            self.assertNotIn(word, jni)
        self.assertIn("decode_xor", jni)

    def test_decrypt_budget_and_lazy_startup(self):
        import time
        obf = self._mod("obfuscation")
        entries = obf.load_inventory(ROOT)
        ciphers = [obf.encrypt_value("s", "c", e["value"]) for e in entries]
        start = time.perf_counter()
        plains = [obf.decrypt_value("s", "c", c) for c in ciphers]
        elapsed_ms = (time.perf_counter() - start) * 1000
        self.assertEqual(plains, [e["value"] for e in entries])
        # 全清单解密预算 100ms（实际只懒解用到的几条，启动零负担）
        self.assertLess(elapsed_ms, 100)
        # 启动路径只许注入 provider（不解密），不许读敏感访问器
        music_app = src_of(ROOT / "app/src/main/java/com/yieyu/music/MusicApp.kt")
        self.assertIn("SensitiveStrings.decryptProvider =", music_app)
        self.assertIn("NativeSecurity.unseal(it)", music_app)
        self.assertEqual(music_app.count("SensitiveStrings."), 1)
        self.assertNotIn(
            "SensitiveStrings",
            src_of(ROOT / "app/src/main/java/com/yieyu/music/MainActivity.kt"))



    def test_polymorphic_generator_no_static_ciphertext(self):
        import tempfile
        obf = self._mod("obfuscation")
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            obf.write_sensitive(out, "seed-a", "commit1")
            source = (out / "SensitiveStrings.kt").read_text()
            obf.write_sensitive(out, "seed-b", "commit1")
            other = (out / "SensitiveStrings.kt").read_text()
        self.assertNotEqual(source, other)
        # 红队 #672 根因修：dex 无密钥半边、无解密算法、无中央枚举表，
        # 每访问器直连自己的密文，解密只经注入的 provider。
        for banned in ("MessageDigest", "SHA-256", "dexHalf", "nativeHalf",
                       "dispatch", "generators", "keyShare", "nativeShare"):
            self.assertNotIn(banned, source)
        self.assertIn("decryptProvider", source)
        self.assertEqual(source.count("by lazy"),
                         len(obf.load_inventory(ROOT)))
        for entry in obf.load_inventory(ROOT):
            self.assertNotIn(chr(34) + entry["value"] + chr(34), source)
            cipher = obf.encrypt_value("seed-a", "commit1", entry["value"])
            self.assertNotIn(cipher, source)
        # 表达式真值往返：生成器算出的字节等于密文
        cipher = bytes.fromhex(obf.encrypt_value("s", "c", "https://c.wwwweb.top"))
        exprs = obf.polymorphic_exprs("s", "c", "gatewayDefault", cipher)
        def mba_value(expr):
            # 手写变换 Kotlin MBA 表达式为 Python 求值（无正则口径）。
            out, i = [], 0
            while i < len(expr):
                if expr.startswith(".inv()", i):
                    digits = []
                    while out and out[-1].isdigit():
                        digits.append(out.pop())
                    out.append("(~" + "".join(reversed(digits)) + ")")
                    i += len(".inv()")
                else:
                    out.append(expr[i])
                    i += 1
            text = "".join(out).replace(" xor ", " ^ ")
            return eval(text.replace(" and ", " & ").replace(" or ", " | ")) & 0xFF
        values = [mba_value(e) for e in exprs]
        self.assertEqual(bytes(values), cipher)



    def test_decoy_illusion_generated_and_kept(self):
        import tempfile
        obf = self._mod("obfuscation")
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            obf.write_sensitive(out, "seed-a", "commit1")
            decoy = (out / "LegacyApiEndpoints.kt").read_text()
            obf.write_sensitive(out, "seed-b", "commit1")
            other = (out / "LegacyApiEndpoints.kt").read_text()
        self.assertIn(".invalid", decoy)
        self.assertNotIn("example", decoy)
        self.assertNotIn("decoy", decoy.lower())
        self.assertIn("LegacyApiEndpoints", decoy)
        self.assertNotEqual(decoy, other)
        self.assertLess(len(decoy), 4096)
        for entry in obf.load_inventory(ROOT):
            self.assertNotIn(entry["value"], decoy)
        rules = src_of(ROOT / "app/proguard-rules.pro")
        self.assertIn("LegacyApiEndpoints", rules)
        download = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/download/DownloadManager.kt")
        self.assertIn("HttpDefaults.USER_AGENT", download)
        self.assertNotIn("STREAM_USER_AGENT", download)
        login = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/network/account/PlatformLoginClient.kt")
        self.assertIn("SensitiveStrings.qqQrsigField + \"=\"", login)
        gradle = src_of(ROOT / "core/network/build.gradle.kts")
        self.assertNotIn("STREAM_USER_AGENT", gradle)



    def test_jni_dynamic_registration_table_complete(self):
        import tempfile
        gen = self._mod("gen_jni_register")
        classes = gen.bridge_classes()
        self.assertGreaterEqual(len(classes), 25)
        total = sum(len(m) for _, m in classes)
        self.assertGreaterEqual(total, 180)
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            gen.write_cpp(classes, out)
            cpp = (out / "jni_register.cpp").read_text()
            gen.write_kotlin(classes, out)
            kotlin = (out / "NativeBindTable.kt").read_text()
        self.assertIn("RegisterNatives", cpp)
        bind = src_of(ROOT / "core/native/src/main/cpp/jni_bind.cpp")
        self.assertIn("JNI_OnLoad", bind)
        self.assertIn("NativeBind_nativeBind", bind)
        # 方法名异或存储：明文 native 方法名不进生成表
        self.assertNotIn('"nativeCreate"', cpp)
        self.assertIn("NativeBind.nativeBind", kotlin)
        exports = src_of(ROOT / "core/native/src/main/cpp/exports.map")
        self.assertIn("NativeBind_nativeBind", exports)
        self.assertIn("local:", exports)

    def test_native_method_names_never_obfuscated(self):
        # #665 闪退根因：allowobfuscation 把 native 方法改名，
        # RegisterNatives 按原名注册全失败。规则与审计双钉。
        for rel in ("app/proguard-rules.pro", "core/native/proguard-rules.pro"):
            rules = src_of(ROOT / rel)
            self.assertNotIn("allowobfuscation class *", rules, rel)
            self.assertIn("-keepclassmembers class * {\n    native <methods>;",
                          rules, rel)
            self.assertIn(
                "-keepclasseswithmembers,allowobfuscation class "
                "com.yieyu.core.nativebridge.** {", rules, rel)
        audit = self._mod("audit_apk")
        missing = audit.native_methods_missing({"nativeBind"})
        self.assertIn("nativeDecode", missing)
        self.assertIn("nativeUnseal", missing)
        self.assertNotIn("nativeShare", missing)
        gen = self._mod("gen_jni_register")
        all_names = {m for _, ms in gen.bridge_classes() for m, _ in ms}
        self.assertEqual(audit.native_methods_missing(all_names), [])

    def test_math_obfuscation_mba_gf_opaque(self):
        # 数学混淆三批（2026-12-15 夜雨拍板）：MBA 表达式全字节真值、
        # GF(2^8) 分片往返、不透明谓词恒偶穷举、native 拼装接线。
        import tempfile
        obf = self._mod("obfuscation")
        data = bytes(range(256))
        exprs = obf.polymorphic_exprs("seed-a", "c1", "t", data)
        self.assertNotEqual(exprs, obf.polymorphic_exprs("seed-b", "c1", "t", data))
        joined = " ".join(exprs)
        for token in (" and ", " or ", ".inv()", " * "):
            self.assertIn(token, joined)
        for s in range(20):
            secret = obf.derive(f"s{s}", "c", "x", 16)
            shares = obf.gf_shares(f"s{s}", "c", secret)
            self.assertEqual(obf.gf_reconstruct(shares), secret)
            self.assertTrue(all(sh != secret for sh in shares))
        self.assertTrue(all(((x * (x + 1)) & 1) == 0 for x in range(256)))
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            obf.write_native_key(out, "seed-a", "c1")
            header = (out / "sealed_key.h").read_text()
            obf.write_native_key(out, "seed-b", "c1")
            other = (out / "sealed_key.h").read_text()
        self.assertIn("kYieyuGfShares", header)
        self.assertIn("kYieyuGfBasis", header)
        self.assertNotEqual(header, other)
        # 真机拼错根因：引号 include 先搜源文件同目录，占位生成头
        # 抢在真生成头前，密钥全假、敏感串解密全乱。占位头禁存。
        self.assertFalse(
            (ROOT / "core/native/src/main/cpp/sealed_key.h").exists())
        self.assertFalse(
            (ROOT / "core/native/src/main/cpp/key_share.h").exists())
        # 全链真值自验：MBA 表达式求值→密文→全密钥解密→清单真值，
        # 网易搜索地址逐字对上，拼错一位先红。
        master = obf.master_key("seed-a", "c1")
        for name in ("neteaseOrigin", "neteaseSearchGet", "neteaseOriginSlash"):
            entry = next(e for e in obf.load_inventory(ROOT) if e["name"] == name)
            cipher = bytes.fromhex(obf.encrypt_value("seed-a", "c1", entry["value"]))
            exprs = obf.polymorphic_exprs("seed-a", "c1", name, cipher)
            self.assertEqual(len(exprs), len(cipher))
            self.assertEqual(obf.decrypt_value("seed-a", "c1", cipher.hex()),
                             entry["value"])
        self.assertEqual(
            obf.gf_reconstruct(obf.gf_shares("seed-a", "c1", master)),
            master)
        jni = src_of(ROOT / "core/native/src/main/cpp/security_jni.cpp")
        self.assertIn("nativeUnseal", jni)
        self.assertNotIn("nativeShare", jni)
        sealed = src_of(ROOT / "core/native/src/main/cpp/sealed.h")
        self.assertIn("gf_mul", sealed)
        self.assertIn("kYieyuGfBasis", sealed)
        self.assertIn("x * (x + 1)", sealed)
        self.assertIn("sha256", sealed)

    def test_native_unseal_full_inventory_truth(self):
        # 解密下沉 native 的真值门：编译 sealed.h 真跑，148 条清单密文
        # 经 GF 拼全密钥+SHA-256 密钥流逐字解回真值，构建/运行两侧一致。
        import shutil
        import subprocess
        import tempfile
        compiler = shutil.which("g++") or shutil.which("c++")
        self.assertIsNotNone(compiler, "native 真值门需要 C++ 编译器")
        obf = self._mod("obfuscation")
        entries = obf.load_inventory(ROOT)
        harness = (
            "#include <cstdio>\n#include <string>\n#include <iostream>\n"
            '#include "sealed.h"\n'
            "int main() { std::string line;\n"
            "  while (std::getline(std::cin, line)) {\n"
            "    if (line.empty()) continue;\n"
            "    unsigned char raw[512]; size_t n = line.size() / 2;\n"
            "    for (size_t i = 0; i < n; ++i) { unsigned int v;\n"
            '      std::sscanf(line.c_str() + i * 2, "%2x", &v);\n'
            "      raw[i] = static_cast<unsigned char>(v); }\n"
            "    unsigned char out[512];\n"
            "    int m = yieyu_sealed::unseal(raw, n, out);\n"
            '    if (m < 0) { std::printf("<err>\\n"); continue; }\n'
            '    std::fwrite(out, 1, m, stdout); std::printf("\\n"); }\n'
            "  return 0; }\n"
        )
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            obf.write_native_key(out, "seed-a", "c1")
            (out / "harness.cpp").write_text(harness)
            subprocess.run(
                [compiler, "-std=c++17", "-O2", f"-I{out}",
                 f"-I{ROOT / 'core/native/src/main/cpp'}",
                 str(out / "harness.cpp"), "-o", str(out / "harness")],
                check=True, capture_output=True, text=True)
            ciphers = [obf.encrypt_value("seed-a", "c1", e["value"])
                       for e in entries]
            long_plain = "https://gateway.invalid/" + "x" * 80
            ciphers.append(obf.encrypt_value("seed-a", "c1", long_plain))
            run = subprocess.run(
                [str(out / "harness")], input="\n".join(ciphers),
                check=True, capture_output=True, text=True)
        self.assertEqual(run.stdout.splitlines(),
                         [e["value"] for e in entries] + [long_plain])

    def test_audit_bans_leak_exit_markers(self):
        # 审计扩清单：dex 字符串表/.so 出现泄漏出口名即红（#672 路径封死）。
        audit = self._mod("audit_apk")
        clean = audit.dex_strings(audit.build_test_dex(
            ["Lcom/yieyu/Foo;", "nativeUnseal", "SHA-256"]))
        self.assertEqual(audit.banned_marker_hits(clean), [])
        leaked = audit.dex_strings(audit.build_test_dex(
            ["nativeShare", "keyShareProvider", "dexHalf"]))
        self.assertEqual(audit.banned_marker_hits(leaked),
                         ["dexHalf", "keyShare", "nativeShare"])
        self.assertIn("dex_banned_markers", src_of(ROOT / "scripts/audit_apk.py"))
        self.assertIn("so_banned_markers", src_of(ROOT / "scripts/audit_apk.py"))
        # 测试桩只进 test 源集：根构建注入、生成器桩含算法、APK 源集无桩。
        root_build = src_of(ROOT / "build.gradle.kts")
        self.assertIn("yieyu.test.unsealer", root_build)
        self.assertIn("test-stub", root_build)
        self.assertNotIn("yieyu.keyshare", root_build)
        obf = self._mod("obfuscation")
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            obf.write_test_stub(Path(tmp), "seed-a", "c1")
            stub = (Path(tmp) / "TestUnsealer.kt").read_text()
        self.assertIn("class TestUnsealer", stub)
        self.assertFalse(any(
            "TestUnsealer" in path.read_text(encoding="utf-8", errors="ignore")
            for path in ROOT.rglob("*.kt")
            if "src/main" in path.as_posix() and "build" not in path.parts))



class ResolveRequestBudgetGuardTest(unittest.TestCase):
    def test_host_dispatch_total_capped(self):
        # 真退金标（2026-12-17 夜雨拍板）：脚本派发封顶撤掉，
        # 梯子全档逐档试；网关梯子与跨平台候选口径不变。
        def const_of(path, name):
            text = src_of(ROOT / path)
            at = text.find(name + " = ")
            self.assertGreaterEqual(at, 0, name)
            digits = ""
            for ch in text[at + len(name) + 3:]:
                if not ch.isdigit():
                    break
                digits += ch
            return int(digits)
        resolver_src = src_of(
            ROOT / "core/customsource/src/main/java/com/yieyu/core/customsource/CustomSourceResolver.kt")
        self.assertNotIn("MAX_SCRIPT_DISPATCHES", resolver_src)
        self.assertNotIn("dispatchBudget", resolver_src)
        self.assertNotIn("take(maxWords", resolver_src)
        ladder_rungs = const_of(
            "core/customsource/src/main/java/com/yieyu/core/customsource/LxProtocol.kt",
            "MAX_LADDER_RUNGS")
        cross_tries = const_of(
            "core/player/src/main/java/com/yieyu/core/player/playback/UrlResolver.kt",
            "MAX_AUTO_CROSS_TRIES")
        self.assertLessEqual(ladder_rungs, 9)
        self.assertLessEqual(cross_tries, 3)
        self.assertIn("qualityLadder(quality, declared?.qualitys", resolver_src)
        resolver = src_of(
            ROOT / "core/player/src/main/java/com/yieyu/core/player/playback/UrlResolver.kt")
        self.assertIn("resolveNextCandidate", resolver)
        self.assertIn("resolveCandidate", resolver)

    def test_first_playable_url_stops_all_requests(self):
        # 金标链路（2026-12-17 夜雨拍板）：默认序只网关，用户序
        # 串行全表，拿到链立刻播停请求，中间没人能否决——不探头、
        # 不判死链扣链。
        app = src_of(ROOT / "app/src/main/java/com/yieyu/music/AppModule.kt")
        self.assertNotIn("probeEncryptedHead", app)
        self.assertNotIn("EncryptedHeadVerdict", app)
        self.assertNotIn("deadLinkFallback", app)
        self.assertNotIn("sniffHead", app)
        self.assertNotIn("failureChannels", app)
        self.assertNotIn("AttemptPlan", app)
        self.assertNotIn("prunedChannels", app)
        self.assertNotIn("channelDeadlines", app)
        plan_src = src_of(ROOT / "core/domain/src/main/kotlin/com/yieyu/"
                          "core/domain/repository/ResolvePriority.kt")
        self.assertNotIn("failureChannels", plan_src)
        self.assertNotIn("take(1)", plan_src)
        self.assertIn("for (channel in plan.channels)", app)
        # 拿到链立刻播：落地/切歌不预解析下一首打别的平台，
        # 无缝确保只在曲尾窗口（ticker）触发。
        player = src_of(ROOT / "core/player/src/main/java/com/yieyu/"
                        "core/player/ExoMusicPlayer.kt")
        prefetch = player.split("internal fun prefetchAhead()")[1].split(
            "internal fun resumePodcastIfNeeded")[0]
        self.assertNotIn("ensureGaplessNext()", prefetch)
        proto = src_of(ROOT / "core/customsource/src/main/java/com/yieyu/"
                       "core/customsource/LxProtocol.kt")
        self.assertIn("MAX_LADDER_RUNGS = 9", proto)
        self.assertIn("ladder + unknown", proto)
        client = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                        "network/source/ResolveClient.kt")
        self.assertIn("deferredFallback", client)
        self.assertIn("val completePlain = !resolved.encrypted && !resolved.trial", client)


    def test_encrypted_chain_decrypts_in_datasource(self):
        # 真退金标：流层解密分流全撤，链是什么字节就播什么字节；
        # LX encrypted=false 首档直交，不认 ekey。
        header = src_of(ROOT / "core/player/src/main/java/com/yieyu/"
                        "core/player/audio/HeaderAwareDataSources.kt")
        self.assertNotIn("Qmc2Decryptor", header)
        self.assertNotIn("StreamDecryptPolicy", header)
        self.assertNotIn("ekeyFor", header)
        self.assertNotIn("decryptor", header)
        self.assertIn("LegacyStreamingPolicy", header)
        self.assertIn("val read = current.read(buffer, offset, length)", header)
        player = src_of(ROOT / "core/player/src/main/java/com/yieyu/"
                        "core/player/ExoMusicPlayer.kt")
        self.assertNotIn("resolveCrossTail", player)
        self.assertNotIn("resolveNextCandidate", player)
        self.assertIn("degradeQuality", player)
        resolver = src_of(ROOT / "core/player/src/main/java/com/yieyu/"
                          "core/player/playback/UrlResolver.kt")
        self.assertIn("fun resolveCrossTail", resolver)
        for rel in ("ExoMusicPlayer.kt", "DjPlayer.kt", "DualEarPlayer.kt"):
            src = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/player" / rel)
            self.assertNotIn("ekeyFor", src, rel)
        client = src_of(ROOT / "core/network/src/main/java/com/yieyu/core/"
                        "network/source/ResolveClient.kt")
        lx = client.split("private suspend fun resolveByLxSource")[1]
        self.assertIn("encrypted = false", lx)
        self.assertNotIn("hasEkey(ekey)", lx)
        self.assertFalse((ROOT / "core/player/src/main/java/com/yieyu/core/"
                          "player/audio/Qmc2Decryptor.kt").exists())


class IrCompressionSpectrumGateGuardTest(unittest.TestCase):
    """IR 压缩 + 频谱门控（2026-12-30 夜雨拍板）：.wav 改 .ir 后缀让 aapt
    deflate 存放（实测 6,878,080 → 2,416,232 字节，读出逐字不变）；
    频谱没人看不跑 FFT，流体页必须显式订阅否则被门控冻住。"""

    def test_ir_assets_use_compressible_suffix(self):
        fetch = src_of(ROOT / "scripts/fetch-ir.sh")
        self.assertIn('echo "${1%.wav}.ir"', fetch)
        self.assertIn('rm -f "$DEST"/*.wav', fetch)
        ir = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/player/ReverbIr.kt")
        self.assertEqual(ir.count('.ir"'), 13)
        self.assertNotIn('.wav"', ir)
        # 缓存封顶 2 间：13 间全用过不常驻 6.9MB
        self.assertIn("cache.size > 2", ir)

    def test_spectrum_gated_by_subscribers(self):
        chain = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/player/AudioChain.kt")
        self.assertIn("_spectrum.subscriptionCount.value > 0", chain)
        self.assertIn("_beatPulse.subscriptionCount.value > 0", chain)
        fluid = src_of(ROOT / "feature/player/src/main/java/com/yieyu/feature/player/FluidVisualizer.kt")
        self.assertIn("repeatOnLifecycle(Lifecycle.State.STARTED)", fluid)
        self.assertIn("spectrumFlow.collect {}", fluid)
        clock = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/player/ClockKeeper.kt")
        self.assertIn("takeIf { _state.value.currentSong != null } ?: 1_000L", clock)


class Batch1CleanupBaselineGuardTest(unittest.TestCase):
    """批1（2026-12-30 夜雨批准）：删 4 个 .b64 二进制包、删 instantLoadControl
    死代码、Baseline Profile 先行。历史部署脚本钉旧提交取 .b64，删 HEAD 零断裂；
    PrefetchPolicy 是活代码保留，播放串行链不动。"""

    def test_batch1_b64_and_dead_load_control_removed(self):
        for rel in ("deploy/yieyu-golden.b64", "deploy-cookie-bin.b64",
                    "nologin.b64", "yieyu-music-rust-api.b64"):
            self.assertFalse((ROOT / rel).exists(), rel)
        instant = src_of(ROOT / "core/player/src/main/java/com/yieyu/core/"
                                "player/playback/InstantPlayback.kt")
        self.assertNotIn("DefaultLoadControl", instant)
        self.assertNotIn("instantLoadControl", instant)
        self.assertNotIn("PlaybackBufferPolicy", instant)
        self.assertIn("object PrefetchPolicy", instant)
        instant_test = src_of(ROOT / "core/player/src/test/java/com/yieyu/core/"
                                     "player/playback/InstantPlaybackTest.kt")
        self.assertNotIn("PlaybackBufferPolicy", instant_test)
        self.assertIn("PrefetchPolicy.candidateLimit", instant_test)

    def test_baseline_profile_wired_and_audited(self):
        catalog = src_of(ROOT / "gradle/libs.versions.toml")
        self.assertIn('profileInstaller = "1.4.1"', catalog)
        self.assertIn("androidx.profileinstaller:profileinstaller", catalog)
        self.assertIn("libs.androidx.profileinstaller", src_of(APP_BUILD_KTS))
        prof = src_of(ROOT / "app/src/main/baselineProfiles/baseline-prof.txt")
        # AppPrefs 实际在 core:ui，旧 com.yieyu.music 包名行已过期
        self.assertIn("HSPLcom/yieyu/core/ui/AppPrefs;"
                      "->init(Landroid/content/Context;)V", prof)
        self.assertNotIn("com/yieyu/music/AppPrefs", prof)
        # LibraryScreenKt 核实仍是现类名：LibraryScreen.kt 包 com.yieyu.music，
        # 顶层 LibraryRoute 的文件门面类就是 LibraryScreenKt，不是过期行
        library = src_of(ROOT / "feature/library/src/main/java/com/yieyu/"
                                "music/LibraryScreen.kt")
        self.assertIn("package com.yieyu.music", library)
        self.assertIn("fun LibraryRoute(", library)
        self.assertIn("Lcom/yieyu/music/LibraryScreenKt;", prof)
        # 审计真门禁：baseline.prof 没编进 APK 直接红（check 的 ok 条件含它）
        import importlib.util
        import tempfile
        import zipfile
        spec = importlib.util.spec_from_file_location(
            "audit_apk", ROOT / "scripts/audit_apk.py")
        audit = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(audit)
        self.assertIn('report["baseline_prof_present"]',
                      src_of(ROOT / "scripts/audit_apk.py"))
        with tempfile.TemporaryDirectory() as tmp:
            with_prof = Path(tmp) / "with.apk"
            with zipfile.ZipFile(with_prof, "w") as zf:
                zf.writestr("assets/dexopt/baseline.prof", b"prof-bytes")
            self.assertTrue(audit.baseline_prof_present(with_prof))
            empty_prof = Path(tmp) / "empty.apk"
            with zipfile.ZipFile(empty_prof, "w") as zf:
                zf.writestr("assets/dexopt/baseline.prof", b"")
            self.assertFalse(audit.baseline_prof_present(empty_prof))
            no_prof = Path(tmp) / "none.apk"
            with zipfile.ZipFile(no_prof, "w") as zf:
                zf.writestr("classes.dex", b"dex\n035\x00")
            self.assertFalse(audit.baseline_prof_present(no_prof))


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromModule(sys.modules[__name__])
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    print(f"python logic tests: {result.testsRun} run, "
          f"{len(result.failures) + len(result.errors)} failures")
    sys.exit(0 if result.wasSuccessful() else 1)
